package com.apm.otel

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind

/**
 * APM event to OpenTelemetry-compatible mapping adapter.
 *
 * This module does not depend on the OpenTelemetry SDK and does not perform
 * network export. It maps events into structured data that a host-owned OTel
 * adapter can convert to SDK signal objects:
 * - ALERT → [OtelSpanExporter]（Span）
 * - METRIC → [OtelMetricExporter]（Metric）
 * - FILE → LogRecord（日志）
 *
 * 所有事件同时可选输出为 LogRecord（当 [OtelConfig.exportLogs] = true）。
 *
 * 使用方式：
 * ```kotlin
 * val bridge = OtelEventBridge(OtelConfig(endpoint = "http://collector:4317"))
 * bridge.export(event)
 * ```
 */
class OtelEventBridge(private val config: OtelConfig) {

    /** config 不可变，Resource 属性预计算一次，避免每个信号重复构建 map。 */
    private val commonResource: Map<String, String> =
        mapOf("service.name" to config.serviceName) + config.resourceAttributes

    /**
     * Maps one APM event into OTel-compatible structured data.
     *
     * 根据事件类型和配置，路由到对应的转换器。
     *
     * @param event APM 事件
     * @return mapping result containing Span/Metric/Log-compatible data
     */
    fun export(event: ApmEvent): ExportResult {
        if (!config.enabled) {
            return ExportResult(emptyList(), emptyList(), emptyList())
        }

        val spans = mutableListOf<Map<String, Any?>>()
        val metrics = mutableListOf<Map<String, Any?>>()
        val logs = mutableListOf<Map<String, Any?>>()

        // 按类型路由；FILE 事件没有独立信号映射，仅走下方统一的 LogRecord 路径
        when (event.kind) {
            ApmEventKind.ALERT -> {
                // ALERT 事件 → Span
                if (config.exportSpans) {
                    OtelSpanExporter.toSpanData(event)?.let { spans.add(withResource(it)) }
                }
            }
            ApmEventKind.METRIC -> {
                // METRIC 事件 → Metric 数据点
                if (config.exportMetrics) {
                    metrics.addAll(OtelMetricExporter.toMetricData(event).map(::withResource))
                }
            }
            ApmEventKind.FILE -> Unit
        }

        // 所有事件可选导出为 Log
        if (config.exportLogs) {
            logs += toLogData(event)
        }

        return ExportResult(spans, metrics, logs)
    }

    /**
     * Maps multiple events without dropping intermediate log records.
     *
     * @param events APM 事件列表
     * @return 合并的导出结果
     */
    fun exportBatch(events: List<ApmEvent>): ExportResult {
        val allSpans = mutableListOf<Map<String, Any?>>()
        val allMetrics = mutableListOf<Map<String, Any?>>()
        val allLogs = mutableListOf<Map<String, Any?>>()

        for (event in events) {
            val result = export(event)
            allSpans.addAll(result.spans)
            allMetrics.addAll(result.metrics)
            allLogs.addAll(result.logs)
        }

        return ExportResult(allSpans, allMetrics, allLogs)
    }

    /**
     * 将任意 APM 事件转换为 OTel LogRecord 兼容的 Map。
     */
    private fun toLogData(event: ApmEvent): Map<String, Any?> {
        val attributes = mutableMapOf<String, Any>()
        attributes["apm.module"] = event.module
        attributes["apm.name"] = event.name
        attributes["apm.kind"] = event.kind.name
        attributes["apm.severity"] = event.severity.name
        attributes["apm.priority"] = event.priority.name
        attributes["apm.process"] = event.processName
        attributes["apm.thread"] = event.threadName

        event.scene?.let { attributes["apm.scene"] = it }
        event.foreground?.let { attributes["app.foreground"] = it }

        for ((key, value) in event.fields) {
            if (value != null) {
                // Normalize non-finite Double/Float values to strings, matching OtelSpanExporter.
                attributes["field.$key"] = when (value) {
                    is Double -> if (value.isFinite()) value else value.toString()
                    is Float -> if (value.isFinite()) value else value.toString()
                    else -> value
                }
            }
        }
        for ((key, value) in event.globalContext) {
            // 与 OtelSpanExporter 保持一致，保留全局/业务上下文属性（含 FILE 事件）
            attributes["context.$key"] = value
        }
        for ((key, value) in event.extras) {
            attributes["extras.$key"] = value
        }

        return mapOf(
            "body" to event.toLogBody(),
            "severityText" to event.severity.name,
            "epochMs" to event.timestamp,
            "attributes" to attributes,
            "resource" to resourceData(),
            "collectorEndpoint" to config.endpoint
        )
    }

    /**
     * Adds resource metadata to a mapped signal.
     *
     * @param signal mapped signal data
     * @return decorated signal data
     */
    private fun withResource(signal: Map<String, Any?>): Map<String, Any?> {
        return buildMap(signal.size + 2) {
            putAll(signal)
            put("resource", resourceData())
            put("collectorEndpoint", config.endpoint)
        }
    }

    /**
     * Builds common OpenTelemetry Resource-compatible attributes.
     *
     * @return resource attribute map
     */
    private fun resourceData(): Map<String, String> = commonResource

    /**
     * 导出结果。
     */
    data class ExportResult(
        /** 导出的 Span 数据列表。 */
        val spans: List<Map<String, Any?>>,
        /** 导出的 Metric 数据点列表。 */
        val metrics: List<Map<String, Any?>>,
        /** All exported LogRecord-compatible maps. */
        val logs: List<Map<String, Any?>>
    ) {
        /** Last log retained for source compatibility with the original API. */
        val log: Map<String, Any?>?
            get() = logs.lastOrNull()
    }
}

/**
 * 将事件转换为日志文本。字段数、单值长度与总长度均有界，避免超大字段撑爆 LogRecord。
 */
private fun ApmEvent.toLogBody(): String {
    val sb = StringBuilder()
    sb.append("[$module] $name")
    sb.append(" severity=$severity kind=$kind priority=$priority")
    if (fields.isNotEmpty()) {
        sb.append(" fields={")
        fields.entries.sortedBy { it.key }.take(MAX_LOG_BODY_FIELDS).forEach { (k, v) ->
            sb.append("$k=${v.toString().take(MAX_LOG_BODY_VALUE_LENGTH)} ")
        }
        sb.append("}")
    }
    return sb.toString().take(MAX_LOG_BODY_LENGTH)
}

/** 日志体最多携带的字段数。 */
private const val MAX_LOG_BODY_FIELDS = 32

/** 日志体单个字段值的最大字符数。 */
private const val MAX_LOG_BODY_VALUE_LENGTH = 200

/** 日志体总最大字符数。 */
private const val MAX_LOG_BODY_LENGTH = 4000
