package com.apm.otel

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OtelEventBridge 单元测试。
 */
class OtelEventBridgeTest {

    /** 测试 ALERT 事件导出为 Span + Log。 */
    @Test
    fun alertEvent_exportsSpanAndLog() {
        val bridge = OtelEventBridge(OtelConfig(enabled = true, exportSpans = true, exportLogs = true))
        val event = ApmEvent(
            module = "crash", name = "java_crash",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.ERROR,
            fields = mapOf("exception" to "NullPointerException")
        )

        val result = bridge.export(event)
        assertEquals(1, result.spans.size)
        assertEquals(0, result.metrics.size)
        assertNotNull(result.log)
    }

    /** 测试 METRIC 事件导出为 Metric + Log。 */
    @Test
    fun metricEvent_exportsMetricsAndLog() {
        val bridge = OtelEventBridge(OtelConfig(enabled = true, exportMetrics = true, exportLogs = true))
        val event = ApmEvent(
            module = "fps", name = "frame_stats",
            kind = ApmEventKind.METRIC, severity = ApmSeverity.INFO,
            fields = mapOf("fps" to 60.0, "dropped" to 2)
        )

        val result = bridge.export(event)
        assertEquals(0, result.spans.size)
        assertEquals(2, result.metrics.size)
        assertNotNull(result.log)
    }

    /** 测试禁用时不导出。 */
    @Test
    fun disabledConfig_returnsEmpty() {
        val bridge = OtelEventBridge(OtelConfig(enabled = false))
        val event = ApmEvent(
            module = "crash", name = "test",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.ERROR
        )

        val result = bridge.export(event)
        assertTrue(result.spans.isEmpty())
        assertTrue(result.metrics.isEmpty())
        assertNull(result.log)
    }

    /** 测试批量导出。 */
    @Test
    fun batchExport() {
        val bridge = OtelEventBridge(OtelConfig(enabled = true, exportSpans = true, exportMetrics = true, exportLogs = false))
        val events = listOf(
            ApmEvent(module = "crash", name = "crash1", kind = ApmEventKind.ALERT, severity = ApmSeverity.ERROR),
            ApmEvent(module = "fps", name = "fps1", kind = ApmEventKind.METRIC, fields = mapOf("fps" to 60.0)),
            ApmEvent(module = "crash", name = "crash2", kind = ApmEventKind.ALERT, severity = ApmSeverity.WARN)
        )

        val result = bridge.exportBatch(events)
        assertEquals(2, result.spans.size)
        assertEquals(1, result.metrics.size)
        assertNull(result.log)
    }

    /** 测试 Log body 包含关键信息。 */
    @Test
    fun logBody_containsKeyInfo() {
        val bridge = OtelEventBridge(OtelConfig(enabled = true, exportLogs = true))
        val event = ApmEvent(
            module = "memory", name = "heap_warning",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.WARN,
            fields = mapOf("pss_mb" to 512)
        )

        val result = bridge.export(event)
        assertNotNull(result.log)
        val body = result.log!!["body"] as String
        assertTrue(body.contains("memory"))
        assertTrue(body.contains("heap_warning"))
        assertTrue(body.contains("WARN"))
    }

    /** 超大字段值与总长度必须有界，避免撑爆 LogRecord。 */
    @Test
    fun logBody_boundsFieldValueAndTotalLength() {
        val bridge = OtelEventBridge(OtelConfig(enabled = true, exportSpans = false, exportLogs = true))
        val hugeValue = "x".repeat(10_000)
        val event = ApmEvent(
            module = "io", name = "io_issue",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.WARN,
            fields = mapOf("big" to hugeValue)
        )

        val result = bridge.export(event)
        val body = result.log!!["body"] as String
        assertTrue(body.length <= 4000)
        assertTrue(!body.contains(hugeValue))
    }

    /** 字段数量有界：超过上限的字段不再进入日志体。 */
    @Test
    fun logBody_boundsFieldCount() {
        val bridge = OtelEventBridge(OtelConfig(enabled = true, exportSpans = false, exportLogs = true))
        val fields = (1..100).associate { "key$it" to it }
        val event = ApmEvent(
            module = "io", name = "io_issue",
            kind = ApmEventKind.ALERT, severity = ApmSeverity.WARN,
            fields = fields
        )

        val result = bridge.export(event)
        val body = result.log!!["body"] as String
        // 排序后仅前 32 个字段进入日志体；key40 超出上限不应出现。
        assertTrue(!body.contains("key40="))
    }

    /** LogRecord 必须与 Span/Metric 一致包含 collectorEndpoint 与 globalContext 属性。 */
    @Test
    fun logData_includesCollectorEndpointAndGlobalContext() {
        val endpoint = "https://otel.example.test:4318"
        val bridge = OtelEventBridge(OtelConfig(enabled = true, endpoint = endpoint, exportLogs = true))
        val event = ApmEvent(
            module = "memory",
            name = "hprof_dump",
            kind = ApmEventKind.FILE,
            severity = ApmSeverity.INFO,
            globalContext = mapOf("tenant" to "prod", "region" to "us")
        )

        val result = bridge.export(event)
        val log = result.log!!
        assertEquals(endpoint, log["collectorEndpoint"])
        @Suppress("UNCHECKED_CAST")
        val attributes = log["attributes"] as Map<String, Any>
        assertEquals("prod", attributes["context.tenant"])
        assertEquals("us", attributes["context.region"])
    }
}
