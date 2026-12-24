package com.apm.core.aggregation

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [StackFingerprinter] 单元测试。
 *
 * 验证：
 * 1. 相同栈指纹在窗口内被去重
 * 2. 不同栈指纹不被去重
 * 3. 无栈信息的事件不做去重
 * 4. 窗口过期后重复指纹视为新事件
 */
// 本测试覆盖已弃用的 check/checkAt 入口本身，随 0.3.0 移除。
@Suppress("DEPRECATION")
class StackFingerprinterTest {

    /** No-frame text and Java hash collisions must not be mistaken for identical failures. */
    @Test
    fun `canonical fingerprint isolates unrecognized stacks and hash collisions`() {
        val fingerprinter = StackFingerprinter()
        for (stack in listOf("TypeA: failed", "TypeB: failed", "at Aa", "at BB")) {
            assertTrue(fingerprinter.check(createEvent(stack)) is StackFingerprinter.DedupResult.New)
        }
        assertTrue(fingerprinter.check(createEvent("at Aa").copy(module = "other")) is StackFingerprinter.DedupResult.New)
        assertTrue(fingerprinter.check(createEvent("TypeB: failed\nat Aa")) is StackFingerprinter.DedupResult.New)
    }

    @Test
    fun `first event with stack trace is not duplicate`() {
        val fingerprinter = StackFingerprinter()
        val event = createEvent("at com.app.Main.test(Main.java:10)")

        val result = fingerprinter.check(event)

        assertTrue("First event should be New", result is StackFingerprinter.DedupResult.New)
    }

    @Test
    fun `same stack trace within window is duplicate`() {
        val fingerprinter = StackFingerprinter(dedupWindowMs = Long.MAX_VALUE)
        val stackTrace = "at com.app.Main.test(Main.java:10)\nat com.app.Helper.run(Helper.java:20)"
        val event1 = createEvent(stackTrace)
        val event2 = createEvent(stackTrace)

        fingerprinter.check(event1)
        val result = fingerprinter.check(event2)

        assertTrue("Same stack within window should be Duplicate", result is StackFingerprinter.DedupResult.Duplicate)
        assertEquals(2, (result as StackFingerprinter.DedupResult.Duplicate).totalCount)
    }

    @Test
    fun `different stack traces are not deduplicated`() {
        val fingerprinter = StackFingerprinter()
        val event1 = createEvent("at com.app.Main.test1(Main.java:10)")
        val event2 = createEvent("at com.app.Main.test2(Main.java:20)")

        fingerprinter.check(event1)
        val result = fingerprinter.check(event2)

        assertTrue("Different stacks should both be New", result is StackFingerprinter.DedupResult.New)
    }

    @Test
    fun `event without stack trace is never deduplicated`() {
        val fingerprinter = StackFingerprinter()
        val event = ApmEvent(
            module = "crash",
            name = "java_crash",
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.ERROR,
            fields = mapOf("exception" to "OOM")
        )

        val result1 = fingerprinter.check(event)
        val result2 = fingerprinter.check(event)

        assertTrue("No stack trace → always New", result1 is StackFingerprinter.DedupResult.New)
        assertTrue("No stack trace → always New", result2 is StackFingerprinter.DedupResult.New)
    }

    /** 创建带栈信息的 ALERT 事件。 */
    /** Dedup expiry follows monotonic time rather than event wall timestamps. */
    @Test
    fun `dedup window expires on monotonic time`() {
        val fingerprinter = StackFingerprinter(dedupWindowMs = 100L)
        val event = createEvent("at com.app.Main.test(Main.java:10)")

        assertTrue(fingerprinter.checkAt(event, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.New)
        assertTrue(fingerprinter.checkAt(event, nowElapsedMs = 1_099L) is StackFingerprinter.DedupResult.Duplicate)
        assertTrue(fingerprinter.checkAt(event, nowElapsedMs = 1_201L) is StackFingerprinter.DedupResult.New)
    }

    /** 容量淘汰必须按最近访问顺序，命中过的指纹不得先于更久未访问的条目被逐出。 */
    @Test
    fun `capacity eviction follows least recently used order`() {
        val fingerprinter = StackFingerprinter(dedupWindowMs = Long.MAX_VALUE, maxEntries = 2)
        val first = createEvent("at com.app.Main.first(Main.java:10)")
        val second = createEvent("at com.app.Main.second(Main.java:20)")
        val third = createEvent("at com.app.Main.third(Main.java:30)")

        assertTrue(fingerprinter.checkAt(first, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.New)
        assertTrue(fingerprinter.checkAt(second, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.New)
        // 刷新 first，使其成为最近访问；随后插入 third 只能逐出 second。
        assertTrue(fingerprinter.checkAt(first, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.Duplicate)
        assertTrue(fingerprinter.checkAt(third, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.New)

        // 先断言存活的键：探测被逐出的键会再次插入并触发一轮新的淘汰。
        assertTrue(
            "Recently refreshed fingerprint must survive capacity eviction",
            fingerprinter.checkAt(first, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.Duplicate
        )
        assertTrue(
            "Evicted least recently used fingerprint must be treated as new",
            fingerprinter.checkAt(second, nowElapsedMs = 1_000L) is StackFingerprinter.DedupResult.New
        )
    }

    private fun createEvent(stackTrace: String): ApmEvent {
        return ApmEvent(
            module = "crash",
            name = "java_crash",
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.ERROR,
            fields = mapOf("stack_trace" to stackTrace)
        )
    }
}
