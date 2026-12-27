package com.apm.anr

import android.os.Handler
import android.os.Looper
import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.core.ApmExecutors
import com.apm.model.ApmEventKind
import com.apm.model.ApmEvent
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/**
 * Executes one synchronous ANR hand-off and surfaces a false result exactly once.
 *
 * @param criticalHandoff synchronous local persistence or IPC publication
 * @param onFailure failure observer invoked only for a false result
 * @return the unchanged local hand-off result
 */
internal inline fun executeCriticalAnrHandoff(
    criticalHandoff: () -> Boolean,
    onFailure: () -> Unit
): Boolean {
    val handedOff = criticalHandoff()
    if (!handedOff) {
        onFailure()
    }
    return handedOff
}

/**
 * ANR 监控模块。
 * 双重检测机制（对标微信 Matrix + Google 最佳实践）：
 *
 * 1. **SIGQUIT 信号检测**（主方案）：
 *    - 通过 JNI 注册 SIGQUIT 信号处理器
 *    - 系统 ANR 发生前会发送 SIGQUIT（Signal 3）
 *    - 直接消费系统 ANR 信号，不依赖 tick 超时推断；检测延迟受轮询间隔（checkIntervalMs）
 *      与最多 1 秒的主线程无响应确认约束
 *    - JNI 不可用时自动降级为 Watchdog
 *
 * 2. **Watchdog 线程检测**（兜底方案）：
 *    - 定期向主线程投递 tick 标记
 *    - 等待 checkIntervalMs 后检查是否被消费
 *    - 未被消费则判定主线程阻塞
 *
 * 3. **ANR 原因分类**：
 *    - LOCK / DEADLOCK：主线程处于锁等待或 BLOCKED 状态；多次主线程采样堆栈完全一致时记为 DEADLOCK（不构建 wait-for 环）
 *    - IO：主线程阻塞在 IO 操作
 *    - BINDER：主线程阻塞在 Binder transact
 *    - CPU：主线程大量计算
 *
 * 4. **traces.txt 读取**：
 *    - ANR 后尝试读取 /data/anr/traces.txt
 *    - 获取系统视角的完整线程堆栈
 */
class AnrModule(private val config: AnrConfig = AnrConfig()) : ApmModule {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null
    /** 主线程 Handler，用于投递 tick。 */
    private val mainHandler = Handler(Looper.getMainLooper())
    /** Captured by every analysis/watch task; stopped generations are permanently closed. */
    @Volatile private var detectionSession: AnrDetectionSession? = null
    /** Watchdog 线程引用。 */
    private var watchdogThread: Thread? = null

    /** SIGQUIT 分析线程池。 */
    private var sigquitAnalysisExecutor: ExecutorService? = null

    /** SIGQUIT 调度器。 */
    private val sigquitAnalysisDispatcher = SigquitAnalysisDispatcher(::scheduleSigquitAnalysis)

    /**
     * Native SIGQUIT 标志源。
     * 信号处理器只写时间戳，Java 侧经此轮询消费（避免信号上下文 JNI 回调）。
     */
    private val nativeSigquitSource = SigquitFlagSource { nativeConsumeSigquitTimestamp() }

    /** SIGQUIT 标志轮询器，由 watchdog 循环每轮驱动；null 表示 SIGQUIT 检测不可用。 */
    @Volatile
    private var sigquitPoller: SigquitFlagPoller? = null

    /** 当前实例是否已成功向 native 层注册 SIGQUIT 引用计数。 */
    private var sigquitRegistered = false

    // --- 堆栈采样 ---
    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    /** 启动 ANR 监控。优先 SIGQUIT，降级 Watchdog。 */
    @Synchronized
    override fun onStart() {
        if (!config.enableAnrMonitor || detectionSession != null) {
            return
        }
        val session = AnrDetectionSession()
        detectionSession = session
        // SIGQUIT 分析属于时间敏感型信号处置，使用普通优先级避免被宿主负载饿死而延误 ANR 判定。
        sigquitAnalysisExecutor = ApmExecutors.newSingleThreadExecutor(
            SIGQUIT_ANALYSIS_THREAD_NAME,
            ApmExecutors.PRIORITY_MEASUREMENT
        )

        // 尝试注册 SIGQUIT 信号处理器
        val sigquitReady = if (config.enableSigquitDetection) {
            registerSigquitHandler()
        } else {
            false
        }
        sigquitRegistered = sigquitReady

        // 组装 SIGQUIT 标志轮询器：仅在 native 注册成功时启用
        val flagSource = if (sigquitReady) nativeSigquitSource else null
        sigquitPoller = flagSource?.let { SigquitFlagPoller(it) { onSigquitReceived(session) } }

        // Watchdog remains active as the public, portable detection channel.
        startWatchdog(session)

        apmContext?.logger?.d("ANR module started, sigquit=$sigquitReady")
    }

    /** 停止监控。 */
    override fun onStop() {
        val shouldUnregisterSigquit = synchronized(this) {
            detectionSession?.close()
            detectionSession = null
            sigquitPoller = null
            watchdogThread?.interrupt()
            watchdogThread = null
            sigquitAnalysisExecutor?.shutdownNow()
            sigquitAnalysisExecutor = null
            // 仅在本实例曾成功注册 SIGQUIT 时递减 native 引用计数，避免误释放其他实例的处理器。
            val registered = sigquitRegistered
            sigquitRegistered = false
            registered
        }
        // native 注销会 pthread_join 接收线程（最长一个轮询周期），不能持模块锁阻塞宿主调用线程。
        if (shouldUnregisterSigquit) {
            unregisterSigquitHandler()
        }
    }

    // ========================================================================
    // SIGQUIT 信号检测
    // ========================================================================

    /**
     * 注册 SIGQUIT 信号处理器。
     * 通过 JNI 注册 native 层信号回调。
     * JNI 不可用时返回 false，降级为 Watchdog。
     *
     * @return true 表示注册成功。
     */
    private fun registerSigquitHandler(): Boolean {
        return try {
            // 尝试加载 JNI 库
            System.loadLibrary("apm-anr")
            // native 侧 fail-closed：找不到 Signal Catcher 或安装失败时返回 false，
            // 绝不吞掉系统 ANR 信号；此处据此降级为 Watchdog-only。
            nativeRegisterSigquitHandler()
        } catch (e: UnsatisfiedLinkError) {
            // JNI 库不存在，降级为 Watchdog
            apmContext?.logger?.d("SIGQUIT JNI not available, falling back to Watchdog")
            false
        } catch (e: Exception) {
            apmContext?.logger?.d("SIGQUIT registration failed: ${e.message}")
            // 非预期失败（区别于库缺失的正常降级）必须进入自监控，否则 SIGQUIT 通道静默失效。
            Apm.recordInternalError(ERROR_TAG_SIGQUIT_REGISTER, e)
            false
        }
    }

    /**
     * 注销 SIGQUIT 信号处理器。
     */
    private fun unregisterSigquitHandler() {
        try {
            nativeUnregisterSigquitHandler()
        } catch (_: UnsatisfiedLinkError) {
            // JNI 不存在，无需注销
        } catch (error: Exception) {
            // 注销失败意味着 native 处理器可能滞留，必须可观测而不是静默忽略。
            Apm.recordInternalError(ERROR_TAG_SIGQUIT_UNREGISTER, error)
        }
    }

    /**
     * SIGQUIT 信号消费入口。
     * 由 watchdog 线程在轮询到 native 标志（[SigquitFlagPoller]）时调用；
     * 信号处理器本身只写原子标志，绝不直接回调 Java。
     */
    private fun onSigquitReceived(session: AnrDetectionSession) {
        // 将重分析工作切到独立线程，避免依赖已阻塞的主线程。
        sigquitAnalysisDispatcher.dispatch(
            running = session.isActive(),
            anrDetected = session.anrDetected,
            analysis = {
                // SIGQUIT 也可能来自 profiler 或 kill -3 的线程转储；先确认主线程确实无响应，
                // 否则一次正常转储会被误报为 CRITICAL ANR。
                if (confirmMainThreadUnresponsive(session)) {
                    // 优先采用 watchdog 观测到的真实阻塞时长，使严重 ANR 可达到 anrSevereThresholdMs 判定。
                    val blockedSince = session.blockedSinceMs.get()
                    val durationMs = if (blockedSince > 0L) {
                        maxOf(config.anrTimeoutMs, ApmClock.elapsedMillisSince(blockedSince))
                    } else {
                        config.anrTimeoutMs
                    }
                    handleAnrDetection(session, DETECTION_SIGQUIT, durationMs)
                } else {
                    // 主线程仍在响应：撤销调度器为本次分析设置的占位。否则在下一次 watchdog tick
                    // 被消费前（最长一个 checkInterval）若主线程真的阻塞，watchdog 的 getAndSet 会把
                    // 它误判为"已报告"，后续真实 SIGQUIT 也会被当作重复信号丢弃。
                    session.anrDetected.set(false)
                }
            }
        )
    }

    /**
     * 在独立分析线程上有界等待主线程消费一个确认 tick，以区分真实 ANR 与外部线程转储。
     *
     * @param session 当前检测会话
     * @return true 表示主线程在期限内未响应（或 watchdog 已观测到阻塞），可以按 ANR 上报
     */
    private fun confirmMainThreadUnresponsive(session: AnrDetectionSession): Boolean {
        if (!session.isActive()) {
            return false
        }
        // watchdog 已记录到未消费的 tick 时直接采信，不再额外等待。
        if (session.blockedSinceMs.get() > 0L) {
            return true
        }
        session.sigquitConfirmTick.set(false)
        if (!mainHandler.post { if (session.isActive()) session.sigquitConfirmTick.set(true) }) {
            // 主 Looper 正在退出：无法证明阻塞，不误报。
            return false
        }
        val deadline = ApmClock.monotonicTimeMillis() + SIGQUIT_CONFIRM_TIMEOUT_MS
        while (ApmClock.monotonicTimeMillis() < deadline) {
            if (!session.isActive() || session.sigquitConfirmTick.get()) {
                return false
            }
            try {
                Thread.sleep(SIGQUIT_CONFIRM_POLL_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return !session.sigquitConfirmTick.get()
    }

    /**
     * 将 SIGQUIT 分析任务提交到独立线程。
     *
     * @param analysis 实际分析任务
     * @return true 表示任务已被线程池接管
     */
    private fun scheduleSigquitAnalysis(analysis: () -> Unit): Boolean {
        val executor = sigquitAnalysisExecutor ?: return false
        return try {
            executor.execute(analysis)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    // ========================================================================
    // Watchdog 检测（兜底）
    // ========================================================================

    /**
     * 启动 Watchdog 线程。
     * 当 SIGQUIT 不可用时作为降级方案。
     */
    private fun startWatchdog(session: AnrDetectionSession) {
        val poller = sigquitPoller
        // 统一经 ApmExecutors 创建：daemon + 最低优先级，与原裸 Thread 语义完全一致。
        watchdogThread = ApmExecutors.startThread(THREAD_NAME) { watchdogLoop(session, poller) }
    }

    /**
     * Watchdog 主循环。
     * 每轮：投递 tick → 等待 → 检查 tick 是否被消费。
     */
    private fun watchdogLoop(session: AnrDetectionSession, poller: SigquitFlagPoller?) {
        while (session.isActive()) {
            // 先消费 native SIGQUIT 标志：系统投递的信号优先于 watchdog 推断
            poller?.pollOnce()

            session.tick.set(false)
            // post 失败（主 Looper 正在退出）时 tick 永远不会被消费，继续循环会误报 ANR。
            if (!mainHandler.post { if (session.isActive()) session.tick.set(true) }) {
                break
            }

            try {
                Thread.sleep(config.checkIntervalMs)
            } catch (_: InterruptedException) {
                break
            }

            if (!session.isActive()) {
                break
            }

            // 休眠期间若系统已投递 SIGQUIT，优先消费信号，避免 watchdog 抢占 anrDetected 标记导致信号被丢弃。
            poller?.pollOnce()

            // tick 未被消费且尚未报告过 ANR
            if (!session.tick.get()) {
                val now = ApmClock.monotonicTimeMillis()
                val blockedSince = session.blockedSinceMs.updateAndGet { previous ->
                    if (previous == 0L) now - config.checkIntervalMs else previous
                }
                val blockedDurationMs = now - blockedSince
                if (blockedDurationMs >= config.anrTimeoutMs && !session.anrDetected.getAndSet(true)) {
                    handleAnrDetection(session, DETECTION_WATCHDOG, blockedDurationMs)
                }
            }

            // tick 已被消费，重置 ANR 状态
            if (session.tick.get()) {
                session.anrDetected.set(false)
                session.blockedSinceMs.set(0L)
            }
        }
    }

    // ========================================================================
    // ANR 处理核心逻辑
    // ========================================================================

    /**
     * 处理 ANR 检测事件。
     * 统一处理 SIGQUIT 和 Watchdog 两种来源的 ANR。
     *
     * @param source 检测来源（"sigquit" 或 "watchdog"）。
     */
    private fun handleAnrDetection(session: AnrDetectionSession, source: String, blockedDurationMs: Long = config.anrTimeoutMs) {
        if (!session.isActive()) return
        val context = apmContext
        val now = ApmClock.monotonicTimeMillis()
        val mainStack = captureMainThreadStack()

        // ANR 去重：相同堆栈在窗口内不重复上报
        val fingerprint = computeStackFingerprint(mainStack)
        if (isDuplicateAnr(session, now, fingerprint)) {
            context?.logger?.d("ANR deduplicated, skipping report")
            return
        }

        // 记录本次 ANR 信息
        session.lastReportTimeMs.set(now)
        session.lastStackFingerprint = fingerprint

        // 收集多次堆栈采样（用于原因分类）
        val samples = collectStackSamples(session)
        if (!session.isActive()) return

        // ANR 原因分类
        val cause = if (config.enableAnrClassification) {
            classifyAnrCause(mainStack, samples)
        } else {
            ANR_CAUSE_UNKNOWN
        }

        // 读取 traces.txt（如果可访问）
        val tracesContent = if (config.enableTracesFileReading) {
            readTracesFile()
        } else {
            ""
        }
        if (!session.isActive()) return

        // 判断严重级别
        val severity = if (blockedDurationMs >= config.anrSevereThresholdMs) {
            ApmSeverity.ERROR
        } else {
            ApmSeverity.WARN
        }

        // 构建上报字段
        val fields = mutableMapOf<String, Any>(
            FIELD_MAIN_THREAD_STACK to mainStack,
            FIELD_ANR_SOURCE to source,
            FIELD_ANR_CAUSE to cause,
            FIELD_PROCESS_NAME to (context?.processName.orEmpty()),
            FIELD_DURATION_MS to blockedDurationMs
        )

        // 附加 traces.txt 内容（如果有）
        if (tracesContent.isNotEmpty()) {
            fields[FIELD_TRACES_CONTENT] = tracesContent.take(config.maxStackTraceLength)
        }

        // 附加堆栈采样（如果有）
        if (samples.isNotEmpty()) {
            fields[FIELD_STACK_SAMPLES] = samples.joinToString(SEPARATOR_SAMPLE)
        }

        // ANR is a process-liveness signal: bypass the shared queue, sampling, aggregation, and
        // rate limiting, then synchronously hand the complete event to SQLite or critical IPC.
        executeCriticalAnrHandoff(
            criticalHandoff = {
                context?.emitInSession(ApmEvent(
                    module = MODULE_NAME,
                    name = EVENT_ANR_DETECTED,
                    kind = ApmEventKind.ALERT,
                    severity = severity,
                    priority = ApmPriority.CRITICAL,
                    fields = fields
                ), critical = true, handoffGuard = session::handoff) ?: false
            },
            onFailure = {
                if (session.isActive()) {
                    val error = IllegalStateException("ANR event did not reach the local critical hand-off")
                    context?.logger?.e("ANR local hand-off failed", error)
                    Apm.recordInternalError(ERROR_ANR_HANDOFF, error)
                }
            }
        )

        if (session.isActive()) context?.logger?.w("ANR detected: source=$source, cause=$cause")
    }

    // ========================================================================
    // 堆栈采样
    // ========================================================================

    /**
     * 收集多次主线程堆栈采样。
     * 用于分析 ANR 原因：多次采样堆栈相同=锁等待，不同=CPU/IO。
     *
     * @return 堆栈采样列表。
     */
    private fun collectStackSamples(session: AnrDetectionSession): List<String> {
        if (config.stackSampleCount <= 1) {
            return emptyList()
        }

        val samples = mutableListOf<String>()
        // 注意：此处已在 ANR 回调中，主线程可能仍在阻塞
        // 直接采集当前主线程堆栈（不会阻塞）
        for (i in 0 until config.stackSampleCount) {
            if (!session.isActive()) break
            val stack = captureMainThreadStack()
            // 取堆栈的前 5 行作为指纹
            val shortStack = stack.lines().take(STACK_FINGERPRINT_LINES).joinToString(LINE_SEPARATOR)
            samples.add(shortStack)
            if (i < config.stackSampleCount - 1) {
                try {
                    Thread.sleep(config.stackSampleIntervalMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return samples
    }

    // ========================================================================
    // ANR 原因分类
    // ========================================================================

    /**
     * 分类 ANR 原因（委托顶层 internal 纯函数，便于纯 JVM 直测）。
     *
     * @param mainStack 主线程堆栈。
     * @param samples 多次堆栈采样。
     * @return ANR 原因分类字符串。
     */
    private fun classifyAnrCause(mainStack: String, samples: List<String>): String {
        val mainThreadBlocked = runCatching {
            Looper.getMainLooper().thread.state == Thread.State.BLOCKED
        }.getOrDefault(false)
        return classifyAnrCauseInternal(mainStack, samples, mainThreadBlocked)
    }

    // ========================================================================
    // traces.txt 读取
    // ========================================================================

    /**
     * 读取 /data/anr/traces.txt 文件。
     * 需要 root 权限或 system 用户才能访问。
     *
     * @return traces 文件内容（截断到最大长度），或空字符串。
     */
    private fun readTracesFile(): String {
        // 尝试多个可能的 traces 文件路径
        for (path in TRACES_FILE_PATHS) {
            try {
                val file = File(path)
                if (file.exists() && file.canRead()) {
                    // 有界流式读取：traces.txt 可达数 MB，readText 会先整体加载再截断，
                    // 在 ANR 期间的检测线程上造成大分配与 IO。直接读满上报上限即止。
                    val content = file.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                        val buffer = CharArray(config.maxStackTraceLength)
                        var total = 0
                        while (total < buffer.size) {
                            val read = reader.read(buffer, total, buffer.size - total)
                            if (read <= 0) break
                            total += read
                        }
                        String(buffer, 0, total)
                    }
                    if (content.isNotBlank()) {
                        return content
                    }
                }
            } catch (e: Exception) {
                // 读取失败，尝试下一个路径；记入自监控（现代系统通常不可读）
                Apm.recordInternalError(ERROR_TAG_TRACE_READ, e)
            }
        }
        return ""
    }

    // ========================================================================
    // ANR 去重
    // ========================================================================

    /**
     * 计算堆栈指纹（前 N 行的有界完整文本）。
     * 用于 ANR 去重判断。刻意不使用 hashCode：哈希碰撞会把去重窗口内
     * 不同的 ANR 误判为重复而漏报，与 core 聚合采用有界全文键的决策一致。
     */
    private fun computeStackFingerprint(stack: String): String {
        return stack.lines()
            .take(STACK_FINGERPRINT_LINES)
            .joinToString(LINE_SEPARATOR)
    }

    /**
     * 判断是否为重复 ANR。
     * 相同堆栈指纹在去重窗口内视为重复。
     */
    private fun isDuplicateAnr(session: AnrDetectionSession, now: Long, fingerprint: String): Boolean {
        val lastTime = session.lastReportTimeMs.get()
        // 超出窗口，不算重复
        if (now - lastTime > config.anrDeduplicationWindowMs) {
            return false
        }
        // 窗口内相同指纹，视为重复
        return fingerprint == session.lastStackFingerprint
    }

    // ========================================================================
    // 工具方法
    // ========================================================================

    /** 抓取主线程堆栈，截断到最大长度。 */
    private fun captureMainThreadStack(): String {
        val mainThread = Looper.getMainLooper().thread
        val trace = mainThread.stackTrace
        return trace.joinToString(LINE_SEPARATOR).take(config.maxStackTraceLength)
    }

    // ========================================================================
    // Native 方法声明
    // ========================================================================

    /**
     * 注册 SIGQUIT 信号处理器（安装 sigaction + 专用接收线程）。
     *
     * @return true 表示处理器确实已安装；找不到 Signal Catcher 或安装失败返回 false
     */
    private external fun nativeRegisterSigquitHandler(): Boolean

    /** 注销 SIGQUIT 信号处理器（恢复原始处理并停止接收线程）。 */
    private external fun nativeUnregisterSigquitHandler()

    /**
     * 消费最近一次 SIGQUIT 的时间戳。
     *
     * @return 单调毫秒标记（CLOCK_MONOTONIC，非 epoch）；0 表示自上次消费以来没有新信号
     */
    private external fun nativeConsumeSigquitTimestamp(): Long

    companion object {
        /** 自监控 tag：系统 trace 文件读取失败。 */
        private const val ERROR_TAG_TRACE_READ = "anr_trace_read"

        /** 模块名。 */
        private const val MODULE_NAME = "anr"
        /** Watchdog 线程名。 */
        private const val THREAD_NAME = "apm-anr-watchdog"
        /** SIGQUIT 分析线程名（须区别于 native 接收线程 "apm-anr-sigquit"，便于 trace 归因）。 */
        private const val SIGQUIT_ANALYSIS_THREAD_NAME = "apm-anr-analysis"

        // --- 事件名 ---
        /** ANR 检测事件名。 */
        private const val EVENT_ANR_DETECTED = "anr_detected"
        /** Internal-error tag for a failed synchronous local ANR hand-off. */
        private const val ERROR_ANR_HANDOFF = "anr_local_handoff"

        // --- 字段名 ---
        /** 字段：主线程堆栈。 */
        private const val FIELD_MAIN_THREAD_STACK = "mainThreadStack"
        /** 字段：ANR 检测来源。 */
        private const val FIELD_ANR_SOURCE = "anrSource"
        /** 字段：ANR 原因分类。 */
        private const val FIELD_ANR_CAUSE = "anrCause"
        /** 字段：进程名。 */
        private const val FIELD_PROCESS_NAME = "processName"
        /** 字段：traces.txt 内容。 */
        private const val FIELD_TRACES_CONTENT = "tracesContent"
        /** 字段：堆栈采样。 */
        private const val FIELD_STACK_SAMPLES = "stackSamples"
        /** 字段：主线程阻塞时长。 */
        private const val FIELD_DURATION_MS = "durationMs"

        // --- 检测来源 ---
        /** SIGQUIT 信号检测。 */
        private const val DETECTION_SIGQUIT = "sigquit"

        /** SIGQUIT 后确认主线程无响应的有界等待上限；真实 ANR 的主线程不会消费确认 tick。 */
        private const val SIGQUIT_CONFIRM_TIMEOUT_MS = 1_000L

        /** 确认等待期间的轮询间隔，避免忙等占用分析线程。 */
        private const val SIGQUIT_CONFIRM_POLL_MS = 20L

        /** 自监控 tag：SIGQUIT 注册的非预期失败。 */
        private const val ERROR_TAG_SIGQUIT_REGISTER = "anr_sigquit_register"

        /** 自监控 tag：SIGQUIT 注销失败。 */
        private const val ERROR_TAG_SIGQUIT_UNREGISTER = "anr_sigquit_unregister"
        /** Watchdog 检测。 */
        private const val DETECTION_WATCHDOG = "watchdog"

        // --- 常量 ---
        /** 行分隔符。 */
        private const val LINE_SEPARATOR = "\n"
        /** 采样分隔符。 */
        private const val SEPARATOR_SAMPLE = "\n---\n"
        /** 堆栈采样指纹行数。 */
        private const val STACK_FINGERPRINT_LINES = 5

        // --- traces.txt 路径 ---
        /** traces.txt 可能的文件路径（真实固定路径；dropbox 目录按事件散列命名，无法静态枚举）。 */
        private val TRACES_FILE_PATHS = arrayOf(
            "/data/anr/traces.txt",
            "/data/anr/traces.txt.bugreport"
        )
    }
}

// ============================================================================
// ANR 原因分类（顶层 internal 纯函数，可纯 JVM 直测）
// ============================================================================

/** ANR 原因：CPU 密集。 */
internal const val ANR_CAUSE_CPU = "CPU"
/** ANR 原因：IO 阻塞。 */
internal const val ANR_CAUSE_IO = "IO"
/** ANR 原因：锁等待。 */
internal const val ANR_CAUSE_LOCK = "LOCK"
/** ANR 原因：死锁。 */
internal const val ANR_CAUSE_DEADLOCK = "DEADLOCK"
/** ANR 原因：Binder 调用阻塞。 */
internal const val ANR_CAUSE_BINDER = "BINDER"
/** ANR 原因：未知。 */
internal const val ANR_CAUSE_UNKNOWN = "UNKNOWN"

/** 死锁/采样判定最少采样数。 */
private const val MIN_SAMPLES_FOR_CLASSIFICATION = 2

/** 锁等待堆栈指示关键词。 */
private val LOCK_INDICATORS = arrayOf(
    "object.wait",
    "locksupport.park",
    "reentrantlock", "abstractqueuedsynchronizer",
    "wait("
)

/** IO 阻塞堆栈指示关键词。 */
private val IO_INDICATORS = arrayOf(
    "fileinputstream", "fileoutputstream",
    "randomaccessfile", "filechannel",
    "socketinputstream", "socketoutputstream",
    ".read(", ".write("
)

/** Binder 堆栈指示关键词（真实帧为 Binder.execTransact / BinderProxy.transact / AMS 代理）。 */
private val BINDER_INDICATORS = arrayOf(
    "binder.exectransact",
    "binderproxy.transact",
    "activitymanagerproxy", "activitymanagerservice"
)

/**
 * 分类 ANR 原因（启发式，非系统级根因）。
 * 判定顺序：LOCK/DEADLOCK → IO → BINDER → CPU → UNKNOWN。
 * BINDER 必须先于 CPU：Binder 阻塞时相邻采样常落在不同代理调用上，
 * 若先判「采样有变化=CPU」会把 Binder 等待误分类为 CPU 密集。
 *
 * @param mainStack 主线程堆栈。
 * @param samples 多次堆栈采样（相同=卡在同一调用点，不同=堆栈在推进）。
 * @return ANR 原因分类字符串。
 */
internal fun classifyAnrCauseInternal(
    mainStack: String,
    samples: List<String>,
    mainThreadBlocked: Boolean = false
): String {
    val lowerStack = mainStack.lowercase()

    // 检测锁等待（含 Java synchronized 监视器争用导致的 Thread.State.BLOCKED）；多次采样堆栈完全相同视为疑似死锁
    if (mainThreadBlocked || LOCK_INDICATORS.any { lowerStack.contains(it) }) {
        if (samples.size >= MIN_SAMPLES_FOR_CLASSIFICATION && samples.all { it == samples[0] }) {
            return ANR_CAUSE_DEADLOCK
        }
        return ANR_CAUSE_LOCK
    }

    // 检测 IO 阻塞
    if (IO_INDICATORS.any { lowerStack.contains(it) }) {
        return ANR_CAUSE_IO
    }

    // 检测 Binder 调用阻塞（先于 CPU：堆栈帧证据优先于采样变化推断）
    if (BINDER_INDICATORS.any { lowerStack.contains(it) }) {
        return ANR_CAUSE_BINDER
    }

    // 检测 CPU 密集：采样有变化说明堆栈在推进
    if (samples.size >= MIN_SAMPLES_FOR_CLASSIFICATION && samples.any { it != samples[0] }) {
        return ANR_CAUSE_CPU
    }

    return ANR_CAUSE_UNKNOWN
}
