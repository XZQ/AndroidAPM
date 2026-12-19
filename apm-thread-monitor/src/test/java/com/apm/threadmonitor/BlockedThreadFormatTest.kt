package com.apm.threadmonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BLOCKED 线程信息格式化的纯 JVM 回归：总字段有界，且每个线程都能分到堆栈预算，
 * 不再出现"先拼接全部堆栈再截断，只剩第一个线程"的丢信息行为。
 */
class BlockedThreadFormatTest {

    /** 三个深栈线程在有限预算内都被描述，且总长度不超过预算。 */
    @Test
    fun `every blocked thread gets a share of the field budget`() {
        val release = CountDownLatch(1)
        val threads = (1..THREAD_COUNT).map { index ->
            Thread({ awaitDeeply(STACK_DEPTH, release) }, "blocked-$index").apply { isDaemon = true; start() }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS)
            // 等待所有线程进入深栈等待，确保 stackTrace 远超单线程预算
            while (threads.any { it.stackTrace.size < STACK_DEPTH / 2 }) {
                if (System.nanoTime() > deadline) {
                    break
                }
                Thread.sleep(POLL_MS)
            }

            val text = formatBlockedThreads(threads, MAX_CHARS)

            assertTrue("field must stay within the configured budget: ${text.length}", text.length <= MAX_CHARS)
            assertTrue(text.startsWith("blocked-1(WAITING): "))
            // 每个线程都出现，而不是只有第一个线程占满整个字段
            (1..THREAD_COUNT).forEach { index -> assertTrue(text.contains("blocked-$index(WAITING): ")) }
            // 单线程预算生效：首个线程的堆栈被截到预算附近，而不是独占全部字段
            val firstSection = text.substringBefore("blocked-2(")
            assertTrue(firstSection.length <= MAX_CHARS / THREAD_COUNT + HEADER_SLACK_CHARS)
        } finally {
            release.countDown()
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS)) }
        }
    }

    /** 空列表直接返回空串，不分配。 */
    @Test
    fun `empty input produces empty text`() {
        assertEquals("", formatBlockedThreads(emptyList(), MAX_CHARS))
    }

    /** 非正预算被钳制到最小值，至少保留一个线程头。 */
    @Test
    fun `non positive budget is clamped`() {
        val thread = Thread({}, "only")
        val text = formatBlockedThreads(listOf(thread), 0)
        assertTrue(text.startsWith("only("))
    }

    /** 非尾递归地压深栈后阻塞，保证 getStackTrace 返回足够多的帧。 */
    private fun awaitDeeply(depth: Int, release: CountDownLatch) {
        if (depth == 0) {
            release.await()
            return
        }
        awaitDeeply(depth - 1, release)
    }

    companion object {
        /** 参与格式化的线程数。 */
        private const val THREAD_COUNT = 3
        /** 递归压栈深度。 */
        private const val STACK_DEPTH = 400
        /** 字段总预算。 */
        private const val MAX_CHARS = 1_200
        /** 等待线程就绪的上限（秒）。 */
        private const val AWAIT_SECONDS = 5L
        /** 就绪轮询间隔（毫秒）。 */
        private const val POLL_MS = 10L
        /** 线程头与分隔符带来的少量非堆栈字符。 */
        private const val HEADER_SLACK_CHARS = 64
    }
}
