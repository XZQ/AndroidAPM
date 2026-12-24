package com.apm.otel

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind

/**
 * APM 事件 → OpenTelemetry Metric 转换器。
 *
 * 将 METRIC 类型的 APM 事件转换为 OTel MetricData 兼容的 Map 结构（GAUGE 单值数据点）。
 *
 * 映射规则：
 * - module.name → Metric name（如 "apm.memory.snapshot"）
 * - fields 中的数值 → Gauge 数据点
 * - severity → Metric severity label
 * - timestamp → Metric timestamp
 *
 * 说明：本模块不依赖任何 OpenTelemetry SDK，也不负责网络发送；宿主可自行将 Map 适配到目标上报器。
 */
object OtelMetricExporter {

    /**
     * 将 APM 事件转换为 OTel Metric 数据点列表。
     *
     * fields 中的每个数值字段（Number，或可解析为数值的字符串）生成一个独立的 Gauge 数据点。
     * 非有限数值（NaN/Infinity，含溢出的大数与 `"NaN"` 之类字面量）不是合法 OTel 数值，直接跳过。
     *
     * @param event APM 事件
     * @return Metric 数据点列表，或空列表（非 METRIC 类型或无可用数值字段）
     */
    fun toMetricData(event: ApmEvent): List<Map<String, Any?>> {
        // 只有 METRIC 类型事件映射为 Metric
        if (event.kind != ApmEventKind.METRIC) {
            return emptyList()
        }

        val metricName = "apm.${event.module}.${event.name}"
        val baseAttributes = mutableMapOf<String, String>()
        baseAttributes["apm.severity"] = event.severity.name
        baseAttributes["apm.priority"] = event.priority.name
        event.scene?.let { baseAttributes["apm.scene"] = it }
        event.foreground?.let { baseAttributes["app.foreground"] = it.toString() }

        val dataPoints = mutableListOf<Map<String, Any?>>()

        // 遍历 fields 中的数值，每个数值生成一个 Gauge 数据点
        for ((key, value) in event.fields) {
            val numericValue = when (value) {
                is Number -> value.toDouble()
                is String -> value.toDoubleOrNull()
                else -> null
            }
            // OTel Gauge 只接受有限数值；宿主 NaN/Infinity 与溢出大数不得进入数据点。
            if (numericValue != null && numericValue.isFinite()) {
                val attrs = baseAttributes.toMutableMap()
                attrs["apm.field"] = key
                dataPoints.add(mapOf(
                    "metricName" to "$metricName.$key",
                    "type" to "GAUGE",
                    "value" to numericValue,
                    "epochMs" to event.timestamp,
                    "attributes" to attrs
                ))
            }
        }

        return dataPoints
    }

    /**
     * 批量转换多个事件为 Metric 数据点。
     *
     * @param events APM 事件列表
     * @return 所有 Metric 数据点的扁平列表
     */
    fun toMetricDataBatch(events: List<ApmEvent>): List<Map<String, Any?>> {
        return events.flatMap { toMetricData(it) }
    }
}
