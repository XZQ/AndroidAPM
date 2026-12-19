package com.apm.memory.nativeheap

/**
 * Native Heap 统计数据。
 *
 * Debug API 只提供瞬时值：`totalAllocBytes`/`totalFreeBytes` 在当前实现中分别等于当前已分配/空闲字节数，
 * 不是进程生命期内的累计量；`peakBytes`/`allocCount` 仅 PLT Hook 方案可提供，Debug API 下恒为 0。
 */
data class NativeHeapStats(
    /** 当前存活分配字节数。 */
    val currentBytes: Long = 0L,
    /** 历史峰值字节数（PLT Hook 方式可获取，Debug API 不可用）。 */
    val peakBytes: Long = 0L,
    /** 累计分配次数（PLT Hook 方式可获取，Debug API 不可用）。 */
    val allocCount: Long = 0L,
    /** 累计分配字节数；Debug API 下与 [currentBytes] 相同。 */
    val totalAllocBytes: Long = 0L,
    /** 累计释放字节数；Debug API 下为当前空闲字节数。 */
    val totalFreeBytes: Long = 0L
)
