package com.apm.otel

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmPriority
import com.apm.model.ApmSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OtelSpanExporter 单元测试。
 */
class OtelSpanExporterTest {

    /** 测试 ALERT 事件成功转换为 Span。 */
    @Test
    fun alertEvent_convertsToSpan() {
        val event = ApmEvent(
            module = "crash",
            name = "java_crash",
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.ERROR,
            priority = ApmPriority.CRITICAL,
            processName = "com.example",
            threadName = "main",
            scene = "MainActivity",
            fields = mapOf("exception" to "NullPointerException"),
            extras = mapOf("stack_hash" to "abc123")
        )

        val spanData = OtelSpanExporter.toSpanData(event)
        assertNotNull(spanData)

        // 验证基础字段
        assertEquals("crash", spanData!!["name"])
        assertEquals("java_crash", spanData["description"])
        assertEquals("INTERNAL", spanData["kind"])
        assertEquals("ERROR", spanData["status"])
        assertEquals(event.timestamp, spanData["startEpochMs"])

        // 验证属性
        @Suppress("UNCHECKED_CAST")
        val attrs = spanData["attributes"] as Map<String, Any>
        assertEquals("crash", attrs["apm.module"])
        assertEquals("java_crash", attrs["apm.name"])
        assertEquals("ERROR", attrs["apm.severity"])
        assertEquals("CRITICAL", attrs["apm.priority"])
        assertEquals("MainActivity", attrs["apm.scene"])
        assertEquals("NullPointerException", attrs["apm.field.exception"])
        assertEquals("abc123", attrs["extras.stack_hash"])

        // 验证 traceId 和 spanId 不为空
        assertTrue((spanData["traceId"] as String).isNotEmpty())
        assertTrue((spanData["spanId"] as String).isNotEmpty())
    }

    /** 测试 METRIC 事件不转换为 Span。 */
    @Test
    fun metricEvent_returnsNull() {
        val event = ApmEvent(
            module = "fps",
            name = "frame_stats",
            kind = ApmEventKind.METRIC,
            severity = ApmSeverity.INFO
        )
        assertNull(OtelSpanExporter.toSpanData(event))
    }

    /** 派生的 trace/span ID 由 eventId 决定：格式固定、重复导出稳定、同毫秒同模块的不同事件互不合并。 */
    @Test
    fun derivedIds_areStablePerEventAndDistinctAcrossEvents() {
        val timestamp = 1_700_000_000_000L
        val first = ApmEvent(
            module = "crash", name = "java_crash", kind = ApmEventKind.ALERT,
            severity = ApmSeverity.ERROR, timestamp = timestamp, eventId = "event-a"
        )
        val second = first.copy(eventId = "event-b")

        val firstSpan = OtelSpanExporter.toSpanData(first)!!
        val secondSpan = OtelSpanExporter.toSpanData(second)!!

        val traceId = firstSpan["traceId"] as String
        val spanId = firstSpan["spanId"] as String
        assertEquals(32, traceId.length)
        assertEquals(16, spanId.length)
        assertTrue(traceId.all { it in "0123456789abcdef" })
        assertTrue(spanId.all { it in "0123456789abcdef" })
        // 重复导出同一事件得到相同 ID
        assertEquals(traceId, OtelSpanExporter.toSpanData(first)!!["traceId"])
        assertEquals(spanId, OtelSpanExporter.toSpanData(first)!!["spanId"])
        // 同 module/同毫秒的不同事件不再被合并进同一条 trace
        assertNotEquals(traceId, secondSpan["traceId"])
        assertNotEquals(spanId, secondSpan["spanId"])
        // 同一事件的 traceId 与 spanId 互不派生
        assertNotEquals(traceId.substring(0, 16), spanId)
    }

    /** 测试 FILE 事件不转换为 Span。 */
    @Test
    fun fileEvent_returnsNull() {
        val event = ApmEvent(
            module = "memory",
            name = "hprof_dump",
            kind = ApmEventKind.FILE,
            severity = ApmSeverity.INFO
        )
        assertNull(OtelSpanExporter.toSpanData(event))
    }

    /** 测试不同 severity 的 Span 状态映射。 */
    @Test
    fun spanStatus_mapping() {
        // ERROR severity → ERROR status
        val errorEvent = ApmEvent(
            module = "crash", name = "test",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.ERROR
        )
        assertEquals("ERROR", OtelSpanExporter.toSpanData(errorEvent)!!["status"])

        // WARN severity → UNSET status
        val warnEvent = ApmEvent(
            module = "memory", name = "leak",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.WARN
        )
        assertEquals("UNSET", OtelSpanExporter.toSpanData(warnEvent)!!["status"])

        // INFO severity → OK status
        val infoEvent = ApmEvent(
            module = "test", name = "info",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.INFO
        )
        assertEquals("OK", OtelSpanExporter.toSpanData(infoEvent)!!["status"])
    }

    /** 非有限数值不是合法 OTel attribute，必须降级为字面字符串而不是丢弃或直传。 */
    @Test
    fun nonFiniteFieldAttributes_keepLexicalForm() {
        val event = ApmEvent(
            module = "memory", name = "leak",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.WARN,
            fields = mapOf(
                "finite" to 1.5,
                "nan" to Double.NaN,
                "infinity" to Double.POSITIVE_INFINITY,
                "negative_infinity_float" to Float.NEGATIVE_INFINITY
            )
        )

        @Suppress("UNCHECKED_CAST")
        val attrs = OtelSpanExporter.toSpanData(event)!!["attributes"] as Map<String, Any>

        assertEquals(1.5, attrs["apm.field.finite"])
        assertEquals("NaN", attrs["apm.field.nan"])
        assertEquals("Infinity", attrs["apm.field.infinity"])
        assertEquals("-Infinity", attrs["apm.field.negative_infinity_float"])
    }
}
