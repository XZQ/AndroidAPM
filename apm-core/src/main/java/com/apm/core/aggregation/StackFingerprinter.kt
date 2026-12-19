package com.apm.core.aggregation

import com.apm.core.ApmClock
import com.apm.model.ApmEvent

/**
 * 栈指纹去重器。
 *
 * 对 crash/ANR 类事件按栈指纹去重，相同调用栈只上报一次 + 计数。
 * 避免同一类崩溃被重复上报数千次。
 *
 * 栈指纹 = 栈哈希的前 N 行（默认取前 3 行，可配置）。
 * 在时间窗口内（默认 5 分钟）相同指纹只保留一条，其余合并计数。
 */
class StackFingerprinter(
    /** 栈指纹取前几行参与哈希。 */
    private val fingerprintLines: Int = DEFAULT_FINGERPRINT_LINES,
    /** 去重时间窗口（毫秒）。 */
    private val dedupWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS
    ,
    /** Maximum number of retained fingerprints. */
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    /**
     * 已见过的栈指纹 → (最后出现时间戳, 出现次数)。
     * 使用 LinkedHashMap 保持插入顺序，方便淘汰过期条目。
     */
    private val seenFingerprints = LinkedHashMap<String, FingerprintEntry>()

    /**
     * 检查事件是否为重复事件。
     *
     * @param event 要检查的事件
     * @return 去重结果：[DedupResult.New] 表示首次出现，[DedupResult.Duplicate] 表示重复
     */
    @Deprecated(
        message = "运行时重复 ALERT 由 EventAggregator 的 duplicate_delta 增量摘要处理，本入口没有生产调用方；计划于 0.3.0 移除。"
    )
    @Suppress("DEPRECATION")
    fun check(event: ApmEvent): DedupResult {
        return checkAt(event, ApmClock.monotonicTimeMillis())
    }

    /** Performs one deterministic check at the supplied monotonic time. */
    @Synchronized
    @Suppress("DEPRECATION")
    internal fun checkAt(event: ApmEvent, nowElapsedMs: Long): DedupResult {
        val fingerprint = fingerprintOf(event) ?: return DedupResult.New
        val now = nowElapsedMs

        // 清理过期的指纹条目
        evictExpired(now)

        val existing = seenFingerprints[fingerprint]
        if (existing != null && (now - existing.lastSeenElapsedMs) < dedupWindowMs) {
            // 在窗口内重复出现，增加计数
            existing.increment(now)
            return DedupResult.Duplicate(existing.count)
        }

        // 新指纹或窗口外重复，记录
        seenFingerprints[fingerprint] = FingerprintEntry(now)
        trimToCapacity()
        return DedupResult.New
    }

    /**
     * Returns a bounded canonical key, not a lossy hashCode. Missing/unrecognized stacks bypass
     * deduplication; module, event and exception identity prevent unrelated failures from merging.
     */
    internal fun fingerprintOf(event: ApmEvent): String? {
        val stack = STACK_FIELDS.firstNotNullOfOrNull { event.fields[it] as? String } ?: return null
        if (stack.isBlank() || stack.length > MAX_STACK_CHARS) return null
        val frames = stack.lineSequence().map(String::trim).filter { it.startsWith(FRAME_PREFIX) }
            .take(fingerprintLines.coerceIn(1, MAX_FINGERPRINT_LINES)).toList()
        if (frames.isEmpty()) return null
        val exceptionHeader = stack.lineSequence().map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith(FRAME_PREFIX) }.orEmpty()
        val parts = listOf(event.module, event.name, exceptionHeader) +
            EXCEPTION_FIELDS.map { event.fields[it] as? String ?: "" } + frames
        if (parts.any { it.length > MAX_STACK_CHARS }) return null
        // Length prefixes make even hostile delimiter-containing names unambiguous.
        return buildString { parts.forEach { append(it.length).append(':').append(it) } }
    }

    /** 淘汰过期的指纹条目。 */
    private fun evictExpired(now: Long) {
        val iterator = seenFingerprints.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.lastSeenElapsedMs > dedupWindowMs) {
                iterator.remove()
            }
        }
    }

    /** Removes oldest entries until the hard capacity is respected. */
    private fun trimToCapacity() {
        while (seenFingerprints.size > maxEntries.coerceAtLeast(1)) {
            val eldestKey = seenFingerprints.keys.firstOrNull() ?: return
            seenFingerprints.remove(eldestKey)
        }
    }

    /** 指纹条目。 */
    private class FingerprintEntry(
        /** 最后出现时间戳。 */
        var lastSeenElapsedMs: Long,
        /** 出现次数。 */
        var count: Int = 1
    ) {
        /** 增加计数。 */
        fun increment(now: Long) {
            if (count < Int.MAX_VALUE) count++
            lastSeenElapsedMs = now
        }
    }

    /** 去重结果。 */
    @Deprecated(
        message = "仅服务于已弃用的 check/checkAt 去重入口；计划于 0.3.0 随之移除。"
    )
    @Suppress("DEPRECATION")
    sealed class DedupResult {
        /** 首次出现（或窗口外再次出现），应正常上报。 */
        object New : DedupResult()

        /** 重复事件。totalCount 为包含首次在内的总出现次数。 */
        data class Duplicate(val totalCount: Int) : DedupResult()
    }

    companion object {
        /** Supported ordinary-alert stack spellings; critical Crash/ANR bypass aggregation. */
        internal val STACK_FIELDS = listOf("stack_trace", "stacktrace", "stackTrace")
        /** Explicit exception identity spellings used by existing module integrations. */
        private val EXCEPTION_FIELDS = listOf("exception", "exception_class", "exceptionClass")
        /** Canonical JVM frame prefix. */
        private const val FRAME_PREFIX = "at "
        /** Bounds retained canonical keys for standalone public use. */
        private const val MAX_STACK_CHARS = 16 * 1024
        /** Prevents arbitrary constructor input from retaining an unbounded frame list. */
        private const val MAX_FINGERPRINT_LINES = 64

        /** 默认栈指纹行数。 */
        private const val DEFAULT_FINGERPRINT_LINES = 3

        /** 默认去重窗口：5 分钟。 */
        private const val DEFAULT_DEDUP_WINDOW_MS = 300_000L

        /** Default fingerprint cache capacity. */
        private const val DEFAULT_MAX_ENTRIES = 1024
    }
}
