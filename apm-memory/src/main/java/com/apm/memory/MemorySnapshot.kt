package com.apm.memory

import com.apm.core.ApmClock

/**
 * 内存快照数据模型。
 * 一次采样产生的全部内存指标，包括 Java Heap、PSS、Native、系统、GC 等。
 */
data class MemorySnapshot(
    /** 采样时间戳（毫秒）。 */
    val timestamp: Long = ApmClock.wallTimeMillis(),
    /** 产生快照的进程名。 */
    val processName: String = "",

    // --- Java Heap (MB) ---
    /** Java Heap 已使用量（MB）。 */
    val javaHeapUsedMb: Long = 0L,
    /** Java Heap 最大容量（MB）。 */
    val javaHeapMaxMb: Long = 0L,
    /** Java Heap 空闲量（MB）。 */
    val javaHeapFreeMb: Long = 0L,

    // --- PSS (KB) ---
    /** 总 PSS（KB），最准确的进程内存占用指标。 */
    val totalPssKb: Int = 0,
    /** Dalvik PSS（KB）。 */
    val dalvikPssKb: Int = 0,
    /** Native PSS（KB）。 */
    val nativePssKb: Int = 0,
    /** 其他 PSS（KB）。 */
    val otherPssKb: Int = 0,
    /** GPU 图形内存 PSS（KB）。 */
    val graphicsPssKb: Int = 0,

    // --- Native Heap (KB) ---
    /** Native Heap 总大小（KB）。 */
    val nativeHeapSizeKb: Long = 0L,
    /** Native Heap 已分配量（KB）。 */
    val nativeHeapAllocatedKb: Long = 0L,
    /** Native Heap 空闲量（KB）。 */
    val nativeHeapFreeKb: Long = 0L,

    // --- 系统内存 (KB) ---
    /** 系统可用内存（KB）。 */
    val systemAvailMemKb: Long = 0L,
    /** 系统总内存（KB）。 */
    val systemTotalMemKb: Long = 0L,
    /** 系统是否处于低内存状态。 */
    val isLowMemory: Boolean = false,
    /** 低内存阈值（KB）。 */
    val lowMemThresholdKb: Long = 0L,

    // --- /proc/self/status (KB) ---
    /** 进程实际物理内存占用 VmRSS（KB）。 */
    val vmRssKb: Long = 0L,
    /** 进程历史峰值 VmPeak（KB）。 */
    val vmPeakKb: Long = 0L,

    // --- GC ---
    /** GC 总次数（API 23+）。 */
    val gcCount: Long = 0L,
    /** GC 总耗时（毫秒，API 23+）。 */
    val gcTimeMs: Long = 0L,

    // --- 场景 ---
    /** 当前场景（如 Activity 类名）。 */
    val scene: String = "unknown",
    /** 是否前台。 */
    val foreground: Boolean = true
)

/**
 * 将快照转换为事件字段 Map。用于 [com.apm.core.Apm.emit] 的 fields 参数。
 */
internal fun MemorySnapshot.toFields(reason: String): Map<String, Any?> {
    return linkedMapOf(
        MemoryFields.REASON to reason,
        MemoryFields.JAVA_HEAP_USED_MB to javaHeapUsedMb,
        MemoryFields.JAVA_HEAP_MAX_MB to javaHeapMaxMb,
        MemoryFields.JAVA_HEAP_FREE_MB to javaHeapFreeMb,
        MemoryFields.TOTAL_PSS_KB to totalPssKb,
        MemoryFields.DALVIK_PSS_KB to dalvikPssKb,
        MemoryFields.NATIVE_PSS_KB to nativePssKb,
        MemoryFields.OTHER_PSS_KB to otherPssKb,
        MemoryFields.GRAPHICS_PSS_KB to graphicsPssKb,
        MemoryFields.NATIVE_HEAP_SIZE_KB to nativeHeapSizeKb,
        MemoryFields.NATIVE_HEAP_ALLOCATED_KB to nativeHeapAllocatedKb,
        MemoryFields.NATIVE_HEAP_FREE_KB to nativeHeapFreeKb,
        MemoryFields.SYSTEM_AVAIL_MEM_KB to systemAvailMemKb,
        MemoryFields.SYSTEM_TOTAL_MEM_KB to systemTotalMemKb,
        MemoryFields.IS_LOW_MEMORY to isLowMemory,
        MemoryFields.LOW_MEM_THRESHOLD_KB to lowMemThresholdKb,
        MemoryFields.VM_RSS_KB to vmRssKb,
        MemoryFields.VM_PEAK_KB to vmPeakKb,
        MemoryFields.GC_COUNT to gcCount,
        MemoryFields.GC_TIME_MS to gcTimeMs
    )
}

/** Event field names shared by every memory-module event; one source so dashboards cannot drift per emitter. */
internal object MemoryFields {
    /** 字段：采样原因。 */
    const val REASON = "reason"
    /** 字段：Java Heap 已用量（MB）。 */
    const val JAVA_HEAP_USED_MB = "javaHeapUsedMb"
    /** 字段：Java Heap 最大容量（MB）。 */
    const val JAVA_HEAP_MAX_MB = "javaHeapMaxMb"
    /** 字段：Java Heap 空闲量（MB）。 */
    const val JAVA_HEAP_FREE_MB = "javaHeapFreeMb"
    /** 字段：Java Heap 使用率（两位小数文本）。 */
    const val JAVA_HEAP_RATIO = "javaHeapRatio"
    /** 字段：总 PSS（KB）。 */
    const val TOTAL_PSS_KB = "totalPssKb"
    /** 字段：Dalvik PSS（KB）。 */
    const val DALVIK_PSS_KB = "dalvikPssKb"
    /** 字段：Native PSS（KB）。 */
    const val NATIVE_PSS_KB = "nativePssKb"
    /** 字段：其他 PSS（KB）。 */
    const val OTHER_PSS_KB = "otherPssKb"
    /** 字段：GPU 图形内存 PSS（KB）。 */
    const val GRAPHICS_PSS_KB = "graphicsPssKb"
    /** 字段：Native Heap 总大小（KB）。 */
    const val NATIVE_HEAP_SIZE_KB = "nativeHeapSizeKb"
    /** 字段：Native Heap 已分配量（KB）。 */
    const val NATIVE_HEAP_ALLOCATED_KB = "nativeHeapAllocatedKb"
    /** 字段：Native Heap 空闲量（KB）。 */
    const val NATIVE_HEAP_FREE_KB = "nativeHeapFreeKb"
    /** 字段：Native Heap 告警阈值（KB）。 */
    const val NATIVE_HEAP_WARN_KB = "nativeHeapWarnKb"
    /** 字段：系统可用内存（KB）。 */
    const val SYSTEM_AVAIL_MEM_KB = "systemAvailMemKb"
    /** 字段：系统总内存（KB）。 */
    const val SYSTEM_TOTAL_MEM_KB = "systemTotalMemKb"
    /** 字段：系统是否处于低内存状态。 */
    const val IS_LOW_MEMORY = "isLowMemory"
    /** 字段：低内存阈值（KB）。 */
    const val LOW_MEM_THRESHOLD_KB = "lowMemThresholdKb"
    /** 字段：进程实际物理内存占用 VmRSS（KB）。 */
    const val VM_RSS_KB = "vmRssKb"
    /** 字段：进程历史峰值 VmPeak（KB）。 */
    const val VM_PEAK_KB = "vmPeakKb"
    /** 字段：GC 总次数。 */
    const val GC_COUNT = "gcCount"
    /** 字段：GC 总耗时（毫秒）。 */
    const val GC_TIME_MS = "gcTimeMs"
    /** 字段：告警原因列表（逗号分隔）。 */
    const val ALERT_REASONS = "alertReasons"
    /** 字段：泄漏对象类名。 */
    const val LEAK_CLASS = "leakClass"
    /** 字段：泄漏类型。 */
    const val LEAK_TYPE = "leakType"
    /** 字段：泄漏对象存活数量。 */
    const val RETAINED_COUNT = "retainedCount"
    /** 字段：疑似导致泄漏的字段列表。 */
    const val SUSPECT_FIELDS = "suspectFields"
    /** 字段：dump 文件绝对路径。 */
    const val DUMP_FILE_PATH = "filePath"
    /** 字段：dump 文件大小（KB）。 */
    const val DUMP_FILE_SIZE_KB = "fileSizeKb"
    /** 字段：当前存活 Native 分配字节数（规范键）。 */
    const val NATIVE_CURRENT_BYTES = "nativeCurrentBytes"
    /** 字段：当前 Native 已分配字节数（规范键，与 nativeCurrentBytes 同值）。 */
    const val NATIVE_ALLOCATED_BYTES = "nativeAllocatedBytes"
    /** 字段：当前 Native 空闲字节数（规范键）。 */
    const val NATIVE_FREE_BYTES = "nativeFreeBytes"
    /** 字段：已弃用的 nativeTotalAllocBytes 别名（Debug API 下并非累计量）。 */
    const val NATIVE_TOTAL_ALLOC_BYTES_LEGACY = "nativeTotalAllocBytes"
    /** 字段：已弃用的 nativeTotalFreeBytes 别名（Debug API 下并非累计量）。 */
    const val NATIVE_TOTAL_FREE_BYTES_LEGACY = "nativeTotalFreeBytes"
}
