package com.apm.memory

import com.apm.memory.leak.LeakResult
import com.apm.memory.leak.LeakType
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.util.Locale

/**
 * 内存事件上报器。
 * 负责将内存快照、告警、泄漏检测结果通过 APM 管道上报。
 */
internal class MemoryReporter(
    /** Memory thresholds and reporting switches. */
    private val config: MemoryConfig,
    /** Destination for classified memory reports. */
    private val reportSink: MemoryReportSink = ApmMemoryReportSink
) {
    /**
     * 处理一次内存快照。
     * 执行流程：
     * 1. 如果配置了每条都上报，发送 METRIC 事件
     * 2. 检查是否触发告警（Java Heap 超阈值 / PSS 超阈值 / 系统低内存）
     * 3. 告警事件额外携带告警原因和 Heap 使用率
     */
    fun onSnapshot(snapshot: MemorySnapshot, reason: String) {
        // 计算 Java Heap 使用率
        val heapRatio = if (snapshot.javaHeapMaxMb <= 0L) 0f
        else snapshot.javaHeapUsedMb.toFloat() / snapshot.javaHeapMaxMb.toFloat()

        // 每条快照都上报
        if (config.reportEverySnapshot) {
            reportSink.emit(MemoryReport(
                name = SNAPSHOT_EVENT,
                kind = ApmEventKind.METRIC,
                severity = ApmSeverity.INFO, priority = ApmPriority.HIGH,
                scene = snapshot.scene,
                foreground = snapshot.foreground,
                fields = snapshot.toFields(reason)
            ))
        }

        // 收集告警原因
        val alertReasons = mutableListOf<String>()
        if (heapRatio >= config.javaHeapWarnRatio) {
            alertReasons += ALERT_REASON_JAVA_HEAP
        }
        if (snapshot.totalPssKb >= config.totalPssWarnKb) {
            alertReasons += ALERT_REASON_TOTAL_PSS
        }
        if (snapshot.isLowMemory) {
            alertReasons += ALERT_REASON_LOW_MEMORY
        }

        // 存在告警原因时发送 ALERT 事件
        if (alertReasons.isNotEmpty()) {
            reportSink.emit(MemoryReport(
                name = ALERT_EVENT,
                kind = ApmEventKind.ALERT,
                severity = ApmSeverity.WARN, priority = ApmPriority.HIGH,
                scene = snapshot.scene,
                foreground = snapshot.foreground,
                fields = snapshot.toFields(reason) + mapOf(
                    MemoryFields.ALERT_REASONS to alertReasons.joinToString(","),
                    // Locale.ROOT：wire 字段必须用点号小数，避免某些区域设置输出逗号。
                    MemoryFields.JAVA_HEAP_RATIO to String.format(Locale.ROOT, "%.2f", heapRatio)
                )
            ))
        }
    }

    /**
     * 上报泄漏检测结果。
     *
     * @param result 泄漏检测结果
     */
    fun onLeakFound(result: LeakResult) {
        reportSink.emit(MemoryReport(
            name = LEAK_EVENT,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.WARN, priority = ApmPriority.HIGH,
            scene = result.scene,
            fields = mapOf(
                MemoryFields.LEAK_CLASS to result.leakClass,
                MemoryFields.LEAK_TYPE to result.type.name,
                MemoryFields.RETAINED_COUNT to result.retainedCount,
                MemoryFields.SUSPECT_FIELDS to result.suspectFields.joinToString(",")
            )
        ))
    }

    companion object {
        /** 快照事件名。 */
        private const val SNAPSHOT_EVENT = "memory_snapshot"
        /** 告警事件名。 */
        private const val ALERT_EVENT = "memory_alert"
        /** 泄漏事件名。 */
        private const val LEAK_EVENT = "memory_leak"
        /** 告警原因：Java Heap 超阈值。 */
        private const val ALERT_REASON_JAVA_HEAP = "java_heap_ratio"
        /** 告警原因：PSS 总量超阈值。 */
        private const val ALERT_REASON_TOTAL_PSS = "total_pss"
        /** 告警原因：系统低内存。 */
        private const val ALERT_REASON_LOW_MEMORY = "system_low_memory"
    }
}
