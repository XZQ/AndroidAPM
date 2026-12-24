package com.apm.otel

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import java.security.MessageDigest

/**
 * APM 事件 → OpenTelemetry Span 转换器。
 *
 * 将 ALERT 类型的 APM 事件（崩溃、ANR、泄漏等）转换为 OTel SpanData。
 * METRIC 事件不适合映射为 Span，由 [OtelMetricExporter] 处理。
 *
 * 映射规则：
 * - module → Span name
 * - name → Span description
 * - timestamp → Span start/end time
 * - severity ≥ ERROR → Span Status ERROR
 * - fields → Span attributes
 * - extras → Span attributes（前缀 extras.）
 *
 * 说明：本模块不依赖任何 OpenTelemetry SDK，也不负责网络发送；
 * 仅输出标准化 Map 结构供宿主自定义 OTel 适配层消费。
 */
object OtelSpanExporter {

    /**
     * 将 APM 事件转换为 OTel 兼容的 Span 数据 Map。
     *
     * 本模块零外部 SDK 依赖，直接输出标准化的 Map 结构，
     * 宿主 App 的 OTel 集成层可据此构建 SpanData。
     *
     * @param event APM 事件
     * @return OTel Span 兼容的 Map 数据，或 null（非 ALERT 类型）
     */
    fun toSpanData(event: ApmEvent): Map<String, Any?>? {
        // 只有 ALERT 类型事件映射为 Span
        if (event.kind != ApmEventKind.ALERT) {
            return null
        }

        val attributes = mutableMapOf<String, Any>()
        // 事件基础信息作为属性
        attributes["apm.module"] = event.module
        attributes["apm.name"] = event.name
        attributes["apm.severity"] = event.severity.name
        attributes["apm.priority"] = event.priority.name
        attributes["apm.process"] = event.processName
        attributes["apm.thread"] = event.threadName

        // 可选字段
        event.scene?.let { attributes["apm.scene"] = it }
        event.foreground?.let { attributes["app.foreground"] = it }

        // 业务指标字段
        for ((key, value) in event.fields) {
            if (value != null) {
                attributes["apm.field.$key"] = attributeValue(value)
            }
        }

        // 附加键值对
        for ((key, value) in event.extras) {
            attributes["extras.$key"] = value
        }

        // 全局上下文
        for ((key, value) in event.globalContext) {
            attributes["context.$key"] = value
        }

        // Span 状态
        val status = when {
            event.severity >= ApmSeverity.ERROR -> "ERROR"
            event.severity == ApmSeverity.WARN -> "UNSET"
            else -> "OK"
        }

        return mapOf(
            "traceId" to generateTraceId(event),
            "spanId" to generateSpanId(event),
            "name" to event.module,
            "description" to event.name,
            "kind" to "INTERNAL",
            "startEpochMs" to event.timestamp,
            "endEpochMs" to event.timestamp,
            "status" to status,
            "attributes" to attributes
        )
    }

    /**
     * 根据事件生成稳定的 traceId。
     * 由事件稳定 `eventId` 的 SHA-256 前 16 字节派生：重复导出同一事件得到相同 ID，
     * 不同事件即使来自同一 module/同一毫秒也不会被合并进同一条 trace。
     */
    private fun generateTraceId(event: ApmEvent): String =
        hexDigest(event.eventId, TRACE_ID_BYTES)

    /**
     * 根据事件生成稳定的 spanId。
     * 与 traceId 使用不同的域前缀，同一事件的 spanId 与 traceId 互不派生，且重复导出保持不变。
     */
    private fun generateSpanId(event: ApmEvent): String =
        hexDigest(SPAN_ID_DOMAIN + event.eventId, SPAN_ID_BYTES)

    /**
     * OTel attribute 值只接受有限数值；宿主 NaN/Infinity 保留其字面形式而不是被静默丢弃。
     */
    private fun attributeValue(value: Any): Any =
        if ((value is Double && !value.isFinite()) || (value is Float && !value.isFinite())) {
            value.toString()
        } else {
            value
        }

    /** Returns the lowercase hex prefix of one SHA-256 digest with the requested byte width. */
    private fun hexDigest(input: String, bytes: Int): String {
        val digest = MessageDigest.getInstance(SHA_256).digest(input.toByteArray(Charsets.UTF_8))
        val hex = CharArray(bytes * HEX_CHARS_PER_BYTE)
        for (index in 0 until bytes) {
            val value = digest[index].toInt() and BYTE_MASK
            hex[index * HEX_CHARS_PER_BYTE] = HEX_DIGITS[value ushr HEX_BITS_PER_CHAR]
            hex[index * HEX_CHARS_PER_BYTE + 1] = HEX_DIGITS[value and HEX_NIBBLE_MASK]
        }
        return String(hex)
    }

    /** OTel trace identity width in bytes (128 bit). */
    private const val TRACE_ID_BYTES = 16

    /** OTel span identity width in bytes (64 bit). */
    private const val SPAN_ID_BYTES = 8

    /** Domain separator keeping span ids distinct from trace ids of the same event. */
    private const val SPAN_ID_DOMAIN = "span:"

    /** SHA-256 algorithm name. */
    private const val SHA_256 = "SHA-256"

    /** Lowercase hexadecimal lookup table. */
    private const val HEX_DIGITS = "0123456789abcdef"

    /** Hexadecimal characters emitted per digest byte. */
    private const val HEX_CHARS_PER_BYTE = 2

    /** Bits per hexadecimal nibble. */
    private const val HEX_BITS_PER_CHAR = 4

    /** Mask isolating one unsigned byte. */
    private const val BYTE_MASK = 0xFF

    /** Mask isolating one hexadecimal nibble. */
    private const val HEX_NIBBLE_MASK = 0x0F
}
