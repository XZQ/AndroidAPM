package com.apm.threadmonitor

import com.apm.core.Apm
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.core.ApmExecutors
import com.apm.core.diagnostics.HostIntegrationPoint
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 线程监控模块。
 * 定期扫描所有线程，检测线程数量膨胀、同名线程泄漏、死锁等异常。
 *
 * 监控策略：
 * 1. 定期获取所有线程的数量/名称/状态快照（不抓取全线程堆栈）
 * 2. 统计线程总数，超过阈值告警
 * 3. 按 thread name 分组，同名线程过多告警（可能泄漏）
 * 4. 检测连续处于 BLOCKED 状态的线程（可能死锁），仅为这些线程抓取堆栈
 * 5. 监控宿主显式注册的 ThreadPoolExecutor 的队列积压/饱和（不自动 hook）
 */
class ThreadMonitorModule(private val config: ThreadMonitorConfig = ThreadMonitorConfig()) : ApmModule {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null

    /** Background scheduler used for thread snapshots. */
    private var scheduler: ScheduledExecutorService? = null

    /** 是否正在监控。 */
    @Volatile
    private var monitoring = false

    /** Host-registered executors that expose real queue backlog metrics. */
    private val threadPools = ThreadPoolRegistry()

    /**
     * Consecutive BLOCKED sample counts keyed by thread id（不持有 Thread 强引用）。
     * 瞬时锁竞争不是死锁：只有连续多个采样周期仍 BLOCKED 的线程才告警。
     * 采样线程写入、停止线程在 shutdownNow 之后 clear，因此必须是并发容器。
     */
    private val blockedStreaks = ConcurrentHashMap<Long, Int>()

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    @Synchronized
    override fun onStart() {
        if (monitoring || !config.enableThreadMonitor) {
            return
        }
        monitoring = true
        blockedStreaks.clear()
        // 间隔钳制：<=0 会使 scheduleWithFixedDelay 直接抛异常，模块无法启动。
        val intervalMs = config.checkIntervalMs.coerceAtLeast(MIN_CHECK_INTERVAL_MS)
        // 周期性线程快照采集非时间敏感，使用最低优先级后台执行。
        scheduler = ApmExecutors.newSingleThreadScheduledExecutor(THREAD_NAME).apply {
            scheduleWithFixedDelay(
                {
                    if (!monitoring) return@scheduleWithFixedDelay
                    // 可恢复边界：调度执行器在任务抛出异常后永久取消后续执行，
                    // 一次偶发 Exception 不得让整个线程监控静默死亡。
                    try {
                        checkThreads()
                    } catch (error: Exception) {
                        Apm.recordInternalError(ERROR_TAG_CHECK_LOOP, error)
                    }
                },
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS
            )
        }
        apmContext?.setHostIntegrationModuleActive(
            HostIntegrationPoint.THREAD_POOL,
            config.enableThreadPoolMonitor
        )
        apmContext?.setHostIntegrationActiveRegistrations(
            HostIntegrationPoint.THREAD_POOL,
            if (config.enableThreadPoolMonitor) threadPools.size() else 0
        )
        apmContext?.logger?.d("ThreadMonitor module started")
    }

    @Synchronized
    override fun onStop() {
        monitoring = false
        apmContext?.setHostIntegrationModuleActive(HostIntegrationPoint.THREAD_POOL, false)
        scheduler?.shutdownNow()
        scheduler = null
        // 宿主显式注册的线程池跨模块会话仍然有效，只清理运行期状态；
        // 清空注册表会让 stop/start 后宿主必须重新注册才能恢复 backlog 监控。
        blockedStreaks.clear()
    }

    /**
     * Registers one host-owned executor for queue and saturation monitoring.
     * Registration does not change executor behavior or ownership.
     *
     * @param name stable name included in telemetry
     * @param executor host-owned executor
     * @throws IllegalArgumentException 名称为空白时抛出
     */
    fun registerThreadPool(name: String, executor: ThreadPoolExecutor) {
        threadPools.register(name, executor)
        synchronized(this) {
            if (monitoring && config.enableThreadPoolMonitor) {
                apmContext?.setHostIntegrationActiveRegistrations(
                    HostIntegrationPoint.THREAD_POOL,
                    threadPools.size()
                )
            }
        }
    }

    /**
     * Stops monitoring one previously registered executor.
     *
     * @param name registration name
     * @return true when a registration was removed
     */
    fun unregisterThreadPool(name: String): Boolean {
        val removed = threadPools.unregister(name)
        if (removed) {
            synchronized(this) {
                if (monitoring && config.enableThreadPoolMonitor) {
                    apmContext?.setHostIntegrationActiveRegistrations(
                        HostIntegrationPoint.THREAD_POOL,
                        threadPools.size()
                    )
                }
            }
        }
        return removed
    }

    /**
     * 执行线程快照检测。
     * 扫描所有线程，统计数量和分组信息。
     */
    private fun checkThreads() {
        val threads = enumerateLiveThreads()
        if (!monitoring) {
            return
        }
        val activeCount = threads.size

        // 线程数量告警
        if (activeCount >= config.threadCountThreshold) {
            reportThreadCountSpike(activeCount)
        }

        // 按 thread name 分组统计
        val nameGroups = threads.groupingBy { it.name.orEmpty() }.eachCount()

        // 检测同名线程泄漏
        for ((name, count) in nameGroups) {
            if (!monitoring) {
                return
            }
            if (count >= config.duplicateThreadThreshold) {
                reportDuplicateThread(name, count)
            }
        }

        // 检测 BLOCKED 线程（可能死锁）：要求连续多个采样周期仍 BLOCKED，
        // 过滤正常锁竞争造成的瞬时 BLOCKED，避免每个周期都误报"可能死锁"。
        val blockedThreads = threads.filter { it.state == Thread.State.BLOCKED }
        if (!monitoring) {
            return
        }
        val currentBlockedIds = blockedThreads.mapTo(HashSet()) { it.id }
        // 解除阻塞的线程立即清零计数；线程死亡后其 id 自然被剪枝，不累积。
        blockedStreaks.keys.retainAll(currentBlockedIds)
        val persistentBlocked = blockedThreads.filter { thread ->
            val streak = (blockedStreaks[thread.id] ?: 0) + 1
            blockedStreaks[thread.id] = streak
            // 恰在达到阈值的那次采样上报一次，持续阻塞不逐周期重复告警。
            streak == BLOCKED_CONSECUTIVE_SAMPLES
        }
        if (persistentBlocked.isNotEmpty() && monitoring) {
            reportBlockedThreads(persistentBlocked)
        }

        if (config.enableThreadPoolMonitor && monitoring) {
            inspectRegisteredThreadPools()
        }
    }

    /** Reports real queue backlog for explicitly registered executors. */
    private fun inspectRegisteredThreadPools() {
        val snapshots = threadPools.snapshots()
        if (snapshots.isNotEmpty()) {
            apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.THREAD_POOL)
        }
        for (snapshot in snapshots) {
            if (snapshot.queuedTasks >= config.queueBacklogThreshold) {
                Apm.emit(
                    module = MODULE_NAME,
                    name = EVENT_THREAD_POOL_BACKLOG,
                    kind = ApmEventKind.ALERT,
                    severity = ApmSeverity.WARN,
                    priority = ApmPriority.LOW,
                    fields = mapOf(
                        FIELD_POOL_NAME to snapshot.name,
                        FIELD_QUEUE_SIZE to snapshot.queuedTasks,
                        FIELD_POOL_SIZE to snapshot.poolSize,
                        FIELD_ACTIVE_COUNT to snapshot.activeCount,
                        FIELD_MAX_POOL_SIZE to snapshot.maxPoolSize,
                        FIELD_COMPLETED_TASKS to snapshot.completedTaskCount,
                        FIELD_THRESHOLD to config.queueBacklogThreshold
                    )
                )
            }
        }
    }

    /** 上报线程数量膨胀。 */
    private fun reportThreadCountSpike(count: Int) {
        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_THREAD_COUNT_SPIKE,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_THREAD_COUNT to count,
                FIELD_THRESHOLD to config.threadCountThreshold
            )
        )
    }

    /** 上报同名线程泄漏。 */
    private fun reportDuplicateThread(name: String, count: Int) {
        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_DUPLICATE_THREAD,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_THREAD_NAME to name,
                FIELD_THREAD_COUNT to count,
                FIELD_THRESHOLD to config.duplicateThreadThreshold
            )
        )
    }

    /** 上报 BLOCKED 线程。 */
    private fun reportBlockedThreads(blockedThreads: List<Thread>) {
        val threadInfos = formatBlockedThreads(blockedThreads, config.maxStackTraceLength)

        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_BLOCKED_THREAD,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.ERROR, priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_BLOCKED_COUNT to blockedThreads.size,
                FIELD_THREAD_INFO to threadInfos
            )
        )
    }

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "thread_monitor"

        /** 线程数量膨胀事件。 */
        private const val EVENT_THREAD_COUNT_SPIKE = "thread_count_spike"

        /** 同名线程泄漏事件。 */
        private const val EVENT_DUPLICATE_THREAD = "duplicate_thread"

        /** BLOCKED 线程事件。 */
        private const val EVENT_BLOCKED_THREAD = "blocked_thread"
        /** Registered executor queue backlog event. */
        private const val EVENT_THREAD_POOL_BACKLOG = "thread_pool_backlog"

        /** 字段：线程数。 */
        private const val FIELD_THREAD_COUNT = "threadCount"

        /** 字段：阈值。 */
        private const val FIELD_THRESHOLD = "threshold"

        /** 字段：线程名。 */
        private const val FIELD_THREAD_NAME = "threadName"

        /** 字段：BLOCKED 数量。 */
        private const val FIELD_BLOCKED_COUNT = "blockedCount"

        /** 字段：线程信息。 */
        private const val FIELD_THREAD_INFO = "threadInfo"
        /** Field: registered pool name. */
        private const val FIELD_POOL_NAME = "poolName"
        /** Field: queued task count. */
        private const val FIELD_QUEUE_SIZE = "queueSize"
        /** Field: current worker count. */
        private const val FIELD_POOL_SIZE = "poolSize"
        /** Field: active worker count. */
        private const val FIELD_ACTIVE_COUNT = "activeCount"
        /** Field: configured maximum worker count. */
        private const val FIELD_MAX_POOL_SIZE = "maxPoolSize"
        /** Field: completed task count. */
        private const val FIELD_COMPLETED_TASKS = "completedTaskCount"

        /** Background scanner thread name. */
        private const val THREAD_NAME = "apm-thread-monitor"

        /** 采样间隔下限（毫秒），与 GC 监控一致，防止非正间隔使调度器抛异常。 */
        private const val MIN_CHECK_INTERVAL_MS = 1_000L

        /** 判定持久 BLOCKED 所需的连续采样周期数，过滤瞬时锁竞争。 */
        private const val BLOCKED_CONSECUTIVE_SAMPLES = 3

        /** 自监控 tag：线程快照周期任务的可恢复异常。 */
        private const val ERROR_TAG_CHECK_LOOP = "thread_monitor_check_loop"
    }
}

/** 线程组枚举数组的冗余容量，吸收 activeCount 估计误差。 */
private const val THREAD_ENUM_SLACK = 16

/** 每个线程至少分得的堆栈字符预算，保证 top 帧可见；总字段仍受 maxChars 约束。 */
private const val MIN_PER_THREAD_STACK_CHARS = 160

/** BLOCKED 线程信息内的行分隔符。 */
private const val BLOCKED_INFO_LINE_SEPARATOR = "\n"

/** 线程名/状态前缀与堆栈之间的分隔符。 */
private const val BLOCKED_INFO_HEADER_SUFFIX = "): "

/**
 * Formats blocked threads so every thread gets a share of the field budget.
 *
 * 原实现先把全部线程的完整堆栈拼接后再截断到 maxStackTraceLength，结果只有第一个线程的堆栈被保留。
 * 这里按线程数均分预算、边构建边截断，并整体不超过 maxChars。
 *
 * @param threads blocked threads to describe
 * @param maxChars total character budget of the threadInfo field
 * @return bounded multi-line description; at least one thread header is always present
 */
internal fun formatBlockedThreads(threads: List<Thread>, maxChars: Int): String {
    if (threads.isEmpty()) {
        return ""
    }
    val budget = maxChars.coerceAtLeast(MIN_PER_THREAD_STACK_CHARS)
    return buildString(budget) {
        for ((index, thread) in threads.withIndex()) {
            val remainingTotal = budget - length
            if (remainingTotal <= 0) {
                break
            }
            if (index > 0) {
                if (remainingTotal <= BLOCKED_INFO_LINE_SEPARATOR.length) {
                    break
                }
                append(BLOCKED_INFO_LINE_SEPARATOR)
            }
            val remainingThreads = threads.size - index
            val threadShare = ((budget - length) / remainingThreads).coerceAtLeast(1)
            val headerStart = length
            append(thread.name).append('(').append(thread.state).append(BLOCKED_INFO_HEADER_SUFFIX)
            val headerChars = length - headerStart
            var remainingStack = (threadShare - headerChars).coerceAtMost(budget - length)
            if (remainingStack <= 0) {
                continue
            }
            // 每个线程只抓一次 stackTrace，避免双重 STW 抓栈与快照不一致；直接写入 StringBuilder 零中间列表分配。
            val trace = thread.stackTrace
            var wroteFrame = false
            for (element in trace) {
                val sepLen = if (wroteFrame) BLOCKED_INFO_LINE_SEPARATOR.length else 0
                if (remainingStack <= sepLen) {
                    break
                }
                val frame = element.toString()
                if (sepLen + frame.length > remainingStack) {
                    // 首帧超长时截断保留，避免 Kotlin/协程长栈帧整条丢失导致堆栈为空。
                    if (!wroteFrame) {
                        append(frame, 0, remainingStack)
                    }
                    break
                }
                if (wroteFrame) {
                    append(BLOCKED_INFO_LINE_SEPARATOR)
                }
                append(frame)
                remainingStack -= sepLen + frame.length
                wroteFrame = true
            }
        }
    }.take(budget)
}

/**
 * 枚举存活线程但不抓取堆栈。
 *
 * [Thread.getAllStackTraces] 会触发 VM 全局 safepoint 并为每个线程物化完整栈帧，
 * 而线程监控只需 name/state/id；周期性全栈快照是不必要的停顿与分配来源。
 * 改为沿根 [ThreadGroup] 层级枚举，堆栈仅在确有需要时（BLOCKED 上报）按线程抓取。
 *
 * 顶层 internal 函数，便于纯 JUnit 确定性测试（模块本体构造依赖主 Looper）。
 *
 * @return 当前存活的线程快照（近似值，枚举期间线程可能创建/退出）
 */
internal fun enumerateLiveThreads(): List<Thread> {
    // 向上走到根线程组，覆盖 main 组与系统组下的全部线程。
    var root = Thread.currentThread().threadGroup ?: return emptyList()
    while (root.parent != null) {
        root = root.parent ?: break
    }
    val result = ArrayList<Thread>()
    collectThreads(root, result)
    return result
}

/** 递归收集一个线程组及其子组中的存活线程；activeCount 为估计值，容量不足时扩容重试。 */
private fun collectThreads(group: ThreadGroup, out: ArrayList<Thread>) {
    var threads = arrayOfNulls<Thread>(group.activeCount() + THREAD_ENUM_SLACK)
    var count = group.enumerate(threads, false)
    while (count >= threads.size) {
        threads = arrayOfNulls(threads.size * 2)
        count = group.enumerate(threads, false)
    }
    for (index in 0 until count) {
        threads[index]?.let(out::add)
    }
    var groups = arrayOfNulls<ThreadGroup>(group.activeGroupCount() + THREAD_ENUM_SLACK)
    var groupCount = group.enumerate(groups, false)
    while (groupCount >= groups.size) {
        groups = arrayOfNulls(groups.size * 2)
        groupCount = group.enumerate(groups, false)
    }
    for (index in 0 until groupCount) {
        groups[index]?.let { collectThreads(it, out) }
    }
}
