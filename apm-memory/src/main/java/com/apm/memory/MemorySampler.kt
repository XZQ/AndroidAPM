package com.apm.memory

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import com.apm.core.Apm
import com.apm.core.currentProcessNameCompat
import java.io.File

/**
 * 内存指标采集器。
 * 通过 Android API 和 /proc 文件系统采集多维度内存数据。
 *
 * 注意：PSS 采集耗时 5~20ms，必须在子线程调用。
 */
internal class MemorySampler(private val context: Context) {
    /** ActivityManager 实例，用于查询系统内存状态。 */
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    /** Java Runtime 实例，用于查询 Java Heap。 */
    private val runtime = Runtime.getRuntime()

    /**
     * 构建一次完整的内存快照。采集 Java Heap + PSS + Native + 系统 + /proc + GC。
     *
     * @param scene 当前场景标签
     * @param foreground 是否前台
     * @return 完整的内存快照
     */
    fun buildSnapshot(scene: String, foreground: Boolean): MemorySnapshot {
        // PSS 采集：耗时 5~20ms
        val pssInfo = Debug.MemoryInfo().apply { Debug.getMemoryInfo(this) }
        // 系统内存状态
        val activityManagerInfo = ActivityManager.MemoryInfo().apply {
            activityManager.getMemoryInfo(this)
        }
        // /proc/self/status 中的 VmRSS/VmPeak
        val procStatus = collectProcStatus()
        // GC 统计（API 23+）
        val (gcCount, gcTime) = collectGcStats()

        // Java Heap 指标（转换为 MB）
        val maxMb = runtime.maxMemory().toMb()
        val totalMb = runtime.totalMemory().toMb()
        val freeMb = runtime.freeMemory().toMb()

        return MemorySnapshot(
            processName = context.currentProcessNameCompat(),
            javaHeapUsedMb = totalMb - freeMb,
            javaHeapMaxMb = maxMb,
            javaHeapFreeMb = freeMb,
            totalPssKb = pssInfo.totalPss,
            dalvikPssKb = pssInfo.dalvikPss,
            nativePssKb = pssInfo.nativePss,
            otherPssKb = pssInfo.otherPss,
            // summary.graphics 统计项自 API 23 起可用，minSdk 24 下无需版本守卫
            graphicsPssKb = pssInfo.getMemoryStat(GRAPHICS_MEMORY_STAT)?.toIntOrNull() ?: 0,
            nativeHeapSizeKb = Debug.getNativeHeapSize() / BYTES_PER_KB,
            nativeHeapAllocatedKb = Debug.getNativeHeapAllocatedSize() / BYTES_PER_KB,
            nativeHeapFreeKb = Debug.getNativeHeapFreeSize() / BYTES_PER_KB,
            systemAvailMemKb = activityManagerInfo.availMem / BYTES_PER_KB,
            systemTotalMemKb = activityManagerInfo.totalMem / BYTES_PER_KB,
            isLowMemory = activityManagerInfo.lowMemory,
            lowMemThresholdKb = activityManagerInfo.threshold / BYTES_PER_KB,
            vmRssKb = procStatus.vmRssKb,
            vmPeakKb = procStatus.vmPeakKb,
            gcCount = gcCount,
            gcTimeMs = gcTime,
            scene = scene,
            foreground = foreground
        )
    }

    /**
     * 采集 GC 统计信息。
     * `Debug.getRuntimeStat` 自 API 23 起为公开 API，minSdk 24 下无需版本守卫。
     * @return (gcCount, gcTimeMs)
     */
    private fun collectGcStats(): Pair<Long, Long> {
        val count = Debug.getRuntimeStat(STAT_GC_COUNT)?.toLongOrNull() ?: 0L
        val time = Debug.getRuntimeStat(STAT_GC_TIME)?.toLongOrNull() ?: 0L
        return count to time
    }

    /**
     * 解析 /proc/self/status 获取 VmRSS 和 VmPeak。
     * 文件格式示例：VmRSS:    123456 kB
     */
    private fun collectProcStatus(): ProcStatus {
        return try {
            var vmRss = 0L
            var vmPeak = 0L
            File(PROC_STATUS_PATH).forEachLine { line ->
                when {
                    line.startsWith(VMRSS_PREFIX) -> vmRss = line.kbValue()
                    line.startsWith(VMPEAK_PREFIX) -> vmPeak = line.kbValue()
                }
            }
            ProcStatus(vmRss, vmPeak)
        } catch (error: Exception) {
            // /proc/self/status 不可读时降级为 0，但必须可观测，否则 RSS 维度静默失效。
            Apm.recordInternalError(ERROR_TAG_PROC_STATUS, error)
            ProcStatus(0L, 0L)
        }
    }

    /** 从 /proc 行中提取 KB 数值。格式："VmRSS:    123456 kB" */
    private fun String.kbValue(): Long {
        return trim().split(WHITESPACE_REGEX).getOrNull(KB_VALUE_INDEX)?.toLongOrNull() ?: 0L
    }

    /** 字节转 MB。 */
    private fun Long.toMb(): Long = this / BYTES_PER_MB

    /** /proc/self/status 的解析结果。 */
    private data class ProcStatus(
        /** 常驻物理内存（KB）。 */
        val vmRssKb: Long,
        /** 虚拟内存峰值（KB）。 */
        val vmPeakKb: Long
    )

    companion object {
        /** 字节/KB。 */
        private const val BYTES_PER_KB = 1024L
        /** 字节/MB。 */
        private const val BYTES_PER_MB = 1024L * 1024L
        /** /proc/self/status 文件路径。 */
        private const val PROC_STATUS_PATH = "/proc/self/status"
        /** Debug.MemoryInfo 中 GPU 图形内存的统计项键。 */
        private const val GRAPHICS_MEMORY_STAT = "summary.graphics"
        /** ART 累计 GC 次数的 runtime-stat 键。 */
        private const val STAT_GC_COUNT = "art.gc.gc-count"
        /** ART 累计 GC 耗时（毫秒）的 runtime-stat 键。 */
        private const val STAT_GC_TIME = "art.gc.gc-time"

        /** 自监控 tag：解析 /proc/self/status 失败。 */
        private const val ERROR_TAG_PROC_STATUS = "memory_proc_status"
        /** VmRSS 行前缀。 */
        private const val VMRSS_PREFIX = "VmRSS:"
        /** VmPeak 行前缀。 */
        private const val VMPEAK_PREFIX = "VmPeak:"
        /** KB 值在 split 结果中的索引。 */
        private const val KB_VALUE_INDEX = 1
        /** 预编译空白分隔正则，避免每次采样重复编译。 */
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
