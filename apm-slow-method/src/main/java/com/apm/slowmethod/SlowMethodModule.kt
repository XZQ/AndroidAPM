package com.apm.slowmethod

import android.os.Looper
import android.util.Printer
import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 慢方法检测模块。
 * 通过 hook 主线程 Looper 的 Message 日志检测慢方法，
 * 并在慢消息仍在执行时由后台采样线程合并抓取阻塞现场堆栈与触发热点采样。
 *
 * 双层检测：
 * 1. Looper.mLogging 包装 — 检测 Message 级别总耗时，并在超时瞬间捕获真实阻塞栈（而非 Finished 事后栈）
 * 2. StackSamplingProfiler 触发式采样 — 在阻塞执行期立即启动采样定位热点方法，空闲时零定时器唤醒
 */
class SlowMethodModule(private val config: SlowMethodConfig = SlowMethodConfig()) : ApmModule {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null
    /** 原始的 Printer，hook 前保存；跨主线程与 stop 线程访问，volatile 保证可见性。 */
    @Volatile
    private var originPrinter: Printer? = null
    /** 是否正在监控。 */
    @Volatile
    private var monitoring = false
    /** 主线程分发单调递增序号（仅在主线程递增）。 */
    private var dispatchSequence: Long = IDLE_DISPATCH_SEQ
    /** 当前活跃消息分发序号；0 表示主线程当前空闲（避免依赖可能为负的 nanoTime 起点作哨兵）。 */
    @Volatile
    private var activeDispatchSeq: Long = IDLE_DISPATCH_SEQ
    /** 当前活跃消息开始处理的单调时间戳（毫秒）。 */
    @Volatile
    private var dispatchStartTime: Long = 0L
    /**
     * 现场抓栈状态：seq 为看门狗已确认进入抓栈流程的分发序号（含抓栈进行中的占位），
     * stack 为抓栈完成后发布的阻塞堆栈快照（未完成或消息已切换时为 null）。
     * seq 与 stack 通过同一 AtomicReference 原子发布，Finished 侧一次读取获得一致视图。
     */
    private val inFlightCapture = AtomicReference(InFlightCapture(IDLE_DISPATCH_SEQ, null))
    /** 粗粒度合并看门狗是否已处于调度中，避免高频短消息逐条竞争 Handler 锁。 */
    private val watchdogArmed = AtomicBoolean(false)
    /** Finished 侧对进行中抓栈的有界等待剩余预算（纳秒）；仅在确认存在抓栈竞态时消耗。 */
    private val captureWaitBudgetNanos = AtomicLong(CAPTURE_WAIT_BUDGET_MS * NANOS_PER_MILLI)
    /** Restartable stack sampling profiler; volatile for visibility from main and sampler threads. */
    @Volatile
    private var samplingProfiler: StackSamplingProfiler? = null

    /** Looper 的 mLogging 字段（反射获取）。 */
    private val loggingField by lazy {
        Looper::class.java.getDeclaredField("mLogging").apply {
            isAccessible = true
        }
    }

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    /**
     * Hook 主线程 Looper 的 Printer。
     * 通过反射设置 mLogging 字段。
     */
    @Synchronized
    override fun onStart() {
        if (monitoring || !config.enableSlowMethod) {
            return
        }
        monitoring = true
        activeDispatchSeq = IDLE_DISPATCH_SEQ
        inFlightCapture.set(InFlightCapture(IDLE_DISPATCH_SEQ, null))
        captureWaitBudgetNanos.set(CAPTURE_WAIT_BUDGET_MS * NANOS_PER_MILLI)
        watchdogArmed.set(false)
        // Reflection is used only to preserve an existing logger; installation
        // itself uses the supported public API.
        originPrinter = runCatching {
            loggingField.get(Looper.getMainLooper()) as? Printer
        }.getOrNull()?.takeUnless { it === looperPrinter }
        samplingProfiler?.destroy()
        // 仅在启用现场堆栈或栈采样时创建后台采样线程，纯耗时模式保持零额外线程
        samplingProfiler = if (config.includeStackTrace || config.enableStackSampling) {
            StackSamplingProfiler(config).also { profiler ->
                profiler.onSamplingComplete = { topMethods, sampleCount ->
                    onSamplingResult(topMethods, sampleCount)
                }
            }
        } else {
            null
        }
        Looper.getMainLooper().setMessageLogging(looperPrinter)
        // 初始化 ASM 插桩 Tracer
        ApmSlowMethodTracer.init(config.thresholdMs)
        // ASM 路径此前硬编码 800ms，与 Looper 路径的 config.severeThresholdMs 不一致。
        ApmSlowMethodTracer.configureSevereThreshold(config.severeThresholdMs)
        apmContext?.logger?.d("SlowMethod module started, threshold=${config.thresholdMs}ms, sampling=${config.enableStackSampling}")
    }

    /** 恢复原始 Printer，释放采样器与合并看门狗。 */
    @Synchronized
    override fun onStop() {
        if (!monitoring) {
            return
        }
        monitoring = false
        activeDispatchSeq = IDLE_DISPATCH_SEQ
        // 先发布空闲抓栈状态，唤醒可能正在有界等待抓栈完成的 Finished 路径
        inFlightCapture.set(InFlightCapture(IDLE_DISPATCH_SEQ, null))
        // 禁用 ASM Tracer
        ApmSlowMethodTracer.disable()
        // 仅当当前 Looper mLogging 仍是本模块 looperPrinter 时才恢复 originPrinter，
        // 避免误擦除 onStart 后第三方/宿主安装的 Printer；若已被他人包装则保留 originPrinter 透明透传。
        val currentPrinter = runCatching { loggingField.get(Looper.getMainLooper()) as? Printer }.getOrNull()
        if (currentPrinter == null || currentPrinter === looperPrinter) {
            Looper.getMainLooper().setMessageLogging(originPrinter)
            originPrinter = null
        }
        samplingProfiler?.removeWatchdog(watchdogRunnable)
        watchdogArmed.set(false)
        samplingProfiler?.destroy()
        samplingProfiler = null
    }

    /** 计算看门狗单次等待延迟，至少 1ms 避免零延迟自旋。 */
    private fun watchdogDelayMs(): Long = config.thresholdMs.coerceAtLeast(MIN_WATCHDOG_DELAY_MS)

    /**
     * 运行在采样线程上的粗粒度合并看门狗：
     * - 主线程空闲时自动解除武装，静态屏幕保持零唤醒；
     * - 主线程单次消息阻塞达到阈值时，在阻塞现场抓取主线程真实调用栈并立即启动热点采样。
     */
    private val watchdogRunnable: Runnable = object : Runnable {
        override fun run() {
            try {
                runWatchdogTick()
            } catch (error: Exception) {
                watchdogArmed.set(false)
                Apm.recordInternalError(ERROR_TAG_WATCHDOG, error)
            }
        }

        /** Performs one coalesced watchdog check on the sampler thread. */
        private fun runWatchdogTick() {
            val profiler = samplingProfiler
            val seq = activeDispatchSeq
            val startedAtMs = dispatchStartTime
            val confirmSeq = activeDispatchSeq
            // 模块停止或主线程已空闲时解除武装，避免空闲轮询唤醒 CPU
            if (!monitoring || profiler == null || seq == IDLE_DISPATCH_SEQ || confirmSeq == IDLE_DISPATCH_SEQ) {
                watchdogArmed.set(false)
                // 二次校验消除解除武装瞬间恰好进入新消息的竞态
                if (monitoring && activeDispatchSeq != IDLE_DISPATCH_SEQ && watchdogArmed.compareAndSet(false, true)) {
                    if (!profilerOrNullPostWatchdog(watchdogDelayMs(), this)) {
                        watchdogArmed.set(false)
                    }
                }
                return
            }
            // 读取期间切换到了更新的消息，按完整阈值窗口延后复检
            if (confirmSeq != seq) {
                if (!profiler.postWatchdog(watchdogDelayMs(), this)) {
                    watchdogArmed.set(false)
                }
                return
            }

            val elapsed = ApmClock.elapsedMillisSince(startedAtMs)
            if (elapsed >= config.thresholdMs) {
                // 同一条慢消息只抓取一次阻塞现场栈并立即启动栈采样。
                // 看门狗在采样线程上串行执行，先读后 CAS 足以防止覆盖其他序号的状态
                val previous = inFlightCapture.get()
                val claimed = InFlightCapture(seq, null)
                if (previous.seq != seq && inFlightCapture.compareAndSet(previous, claimed)) {
                    // 先抓原始 StackTraceElement[] 并立即校验 activeDispatchSeq == seq，
                    // 再格式化字符串：这样即使主线程在格式化期间进入 Finished 并清零 activeDispatchSeq，
                    // 阻塞期间抓到的真实现场栈仍能成功发布给 awaitInFlightCapture，不会误丢。
                    val rawTrace = if (config.includeStackTrace) {
                        Looper.getMainLooper().thread.stackTrace
                    } else {
                        null
                    }
                    val capturedWhileActive = activeDispatchSeq == seq
                    val published = if (capturedWhileActive) {
                        val stack = rawTrace?.let(::formatMainThreadStack)
                        inFlightCapture.compareAndSet(claimed, InFlightCapture(seq, stack))
                    } else {
                        // 消息在 stackTrace 返回前已切换：撤销占位，绝不把事后 Looper.loop 栈归因给该消息
                        inFlightCapture.compareAndSet(claimed, InFlightCapture(IDLE_DISPATCH_SEQ, null))
                        false
                    }
                    if (published && config.enableStackSampling) {
                        profiler.startSampling()
                    }
                }
                if (!profiler.postWatchdog(watchdogDelayMs(), this)) {
                    watchdogArmed.set(false)
                }
            } else {
                // 当前消息尚未超时，精确等待剩余阈值时间后再检查
                val remainingMs = (config.thresholdMs - elapsed).coerceAtLeast(MIN_WATCHDOG_DELAY_MS)
                if (!profiler.postWatchdog(remainingMs, this)) {
                    watchdogArmed.set(false)
                }
            }
        }
    }

    /** 安全向当前存活的采样器投递看门狗任务。 */
    private fun profilerOrNullPostWatchdog(delayMs: Long, task: Runnable): Boolean {
        return samplingProfiler?.postWatchdog(delayMs, task) == true
    }

    /**
     * Finished 侧读取本次分发的现场抓栈结果。
     *
     * 看门狗抓栈期间主线程恰好完成消息时（seq 已占位而 stack 尚未发布），
     * 在模块级共享的有界预算内短自旋等待发布完成，避免最常见的
     * "慢消息刚过阈值即结束"场景丢失 mainThreadStack；等待绝不无限阻塞主线程。
     *
     * @param seq 本次完成消息的分发序号
     * @return 抓栈结果：未抓到或等待超预算时 published=false 且 stack 为 null，
     *         残留占位由看门狗稍后撤销，绝不把事后栈误归因给本条消息
     */
    private fun awaitInFlightCapture(seq: Long): CaptureOutcome {
        var capture = inFlightCapture.get()
        // 未启用现场抓栈时看门狗只会发布空占位，占位不代表"抓栈进行中"，不得消耗主线程等待预算
        val awaitingStack = config.includeStackTrace
        // 仅当看门狗已为本条消息占位且尚未发布堆栈、模块仍在运行时才进入等待
        while (awaitingStack && capture.seq == seq && capture.stack == null && monitoring &&
            captureWaitBudgetNanos.get() > 0L
        ) {
            val sliceStartNanos = System.nanoTime()
            Thread.sleep(CAPTURE_WAIT_SLICE_MS)
            // 按实际耗时扣减共享预算，保证主线程累计等待有硬上限
            captureWaitBudgetNanos.addAndGet(-(System.nanoTime() - sliceStartNanos))
            capture = inFlightCapture.get()
        }
        if (capture.seq != seq) {
            // 看门狗尚未占位（调度延迟）或已归属其他消息：不消费任何状态
            return CaptureOutcome(published = false, stack = null)
        }
        if (capture.stack != null) {
            // 已发布：消费本次结果并复位，让下一条消息可正常抓栈
            inFlightCapture.compareAndSet(capture, InFlightCapture(IDLE_DISPATCH_SEQ, null))
            return CaptureOutcome(published = true, stack = capture.stack)
        }
        // 抓栈仍在进行且预算耗尽：保留占位由看门狗撤销（activeDispatchSeq 已空闲），
        // 本条消息按无堆栈上报，采样兜底仍会触发
        return CaptureOutcome(published = false, stack = null)
    }

    /**
     * 一次 Finished 侧抓栈读取的结果。
     *
     * @property published 看门狗是否已在本条消息执行期内完成抓栈发布
     * @property stack 已发布的阻塞堆栈快照；未发布时为 null
     */
    private data class CaptureOutcome(val published: Boolean, val stack: String?)

    /**
     * 自定义 Printer，拦截主线程 Looper 消息分发日志。
     * 高频短消息仅更新单调时间戳与序号；每个阈值窗口最多投递一次后台看门狗。
     */
    private val looperPrinter: Printer = object : Printer {
        /**
         * Forwards the log to the previous printer before collecting timing.
         */
        override fun println(log: String) {
            originPrinter?.takeUnless { it === this }?.println(log)
            if (!monitoring) {
                return
            }

            if (log.startsWith(DISPATCH_PREFIX)) {
                // 先写开始时间再发布递增序号，保证后台线程读到序号时已能看见对应时间戳
                val seq = ++dispatchSequence
                dispatchStartTime = ApmClock.monotonicTimeMillis()
                activeDispatchSeq = seq
                // 仅在看门狗未武装时投递一次，避免逐消息加锁操作 Handler 队列
                if (samplingProfiler != null && !watchdogArmed.get() && watchdogArmed.compareAndSet(false, true)) {
                    if (!profilerOrNullPostWatchdog(watchdogDelayMs(), watchdogRunnable)) {
                        watchdogArmed.set(false)
                    }
                }
            } else if (log.startsWith(FINISH_PREFIX)) {
                val seq = activeDispatchSeq
                if (seq == IDLE_DISPATCH_SEQ) {
                    return
                }
                val startedAtMs = dispatchStartTime
                // 立即标记空闲，防止后台线程在消息已结束后抓取无效堆栈
                activeDispatchSeq = IDLE_DISPATCH_SEQ
                val duration = ApmClock.elapsedMillisSince(startedAtMs)

                // 超过阈值则上报，并附带后台看门狗在阻塞期间捕获到的真实堆栈
                if (duration >= config.thresholdMs) {
                    val outcome = awaitInFlightCapture(seq)
                    reportSlowMethod(duration, log, outcome.stack)
                    // 兜底：若系统线程调度延迟导致看门狗尚未在执行期触发采样，仍在慢分发确认时触发窗口采样
                    if (config.enableStackSampling && !outcome.published) {
                        samplingProfiler?.startSampling()
                    }
                }
            }
        }
    }

    /**
     * 上报慢方法事件。
     * 仅附加在消息执行期抓取到的真实主线程阻塞堆栈，不把消息结束后的 Looper.loop 空栈混入字段。
     */
    private fun reportSlowMethod(durationMs: Long, logMsg: String, inFlightStack: String?) {
        val fields = mutableMapOf<String, Any?>(
            FIELD_DURATION_MS to durationMs,
            FIELD_IS_SEVERE to (durationMs >= config.severeThresholdMs),
            FIELD_LOOPER_MSG to logMsg.take(FIELD_MSG_MAX_LENGTH)
        )

        // 附加阻塞执行期捕获到的真实主线程堆栈
        if (config.includeStackTrace && !inFlightStack.isNullOrEmpty()) {
            fields[FIELD_STACK_TRACE] = inFlightStack
        }

        val severity = if (durationMs >= config.severeThresholdMs) {
            ApmSeverity.ERROR
        } else {
            ApmSeverity.WARN
        }

        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_SLOW_METHOD,
            kind = ApmEventKind.ALERT,
            severity = severity, priority = ApmPriority.NORMAL,
            fields = fields
        )
        apmContext?.logger?.d("Slow method detected: ${durationMs}ms")
    }

    /**
     * 栈采样完成回调。
     * 将热点方法附加到 APM 事件中上报。
     */
    private fun onSamplingResult(topMethods: List<StackSamplingProfiler.MethodSample>, sampleCount: Int) {
        if (!monitoring || topMethods.isEmpty()) {
            return
        }

        // 构造热点方法摘要
        val methodsSummary = topMethods.joinToString(LINE_SEPARATOR) { sample ->
            "${sample.methodSignature} (hit: ${sample.hitCount}/${sampleCount})"
        }

        val fields = mutableMapOf<String, Any?>(
            FIELD_TOP_METHODS to methodsSummary,
            FIELD_SAMPLE_COUNT to sampleCount,
            FIELD_METHOD_COUNT to topMethods.size
        )

        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_HOT_METHODS,
            kind = ApmEventKind.METRIC,
            severity = ApmSeverity.INFO, priority = ApmPriority.NORMAL,
            fields = fields
        )
        apmContext?.logger?.d("Stack sampling complete: ${topMethods.size} hot methods in ${sampleCount} samples")
    }

    /** 格式化主线程堆栈并截断到非负最大长度。 */
    private fun formatMainThreadStack(trace: Array<StackTraceElement>): String {
        val maxLen = config.maxStackTraceLength.coerceAtLeast(0)
        return trace.joinToString(LINE_SEPARATOR).take(maxLen)
    }

    /**
     * 一次现场抓栈的原子状态。
     *
     * @property seq 看门狗已确认进入抓栈流程的分发序号；抓栈进行中即占位（此时 stack 为 null）
     * @property stack 抓栈完成且确认消息未切换后发布的阻塞堆栈快照
     */
    private data class InFlightCapture(val seq: Long, val stack: String?)

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "slow_method"
        /** 模块名引用（供 ApmSlowMethodTracer 使用），与 [MODULE_NAME] 共享同一常量以避免字面量漂移。 */
        const val MODULE_NAME_REF = MODULE_NAME
        /** 慢方法检测事件名。 */
        private const val EVENT_SLOW_METHOD = "slow_method_detected"
        /** 热点方法事件名。 */
        private const val EVENT_HOT_METHODS = "hot_methods_detected"
        /** 字段：耗时。 */
        private const val FIELD_DURATION_MS = "durationMs"
        /** 字段：是否严重。 */
        private const val FIELD_IS_SEVERE = "isSevere"
        /** 字段：Looper 消息摘要。 */
        private const val FIELD_LOOPER_MSG = "looperMsg"
        /** 字段：主线程堆栈。 */
        private const val FIELD_STACK_TRACE = "mainThreadStack"
        /** 字段：热点方法列表。 */
        private const val FIELD_TOP_METHODS = "topMethods"
        /** 字段：采样次数。 */
        private const val FIELD_SAMPLE_COUNT = "sampleCount"
        /** 字段：热点方法数量。 */
        private const val FIELD_METHOD_COUNT = "methodCount"
        /** Looper 分发开始日志前缀。 */
        private const val DISPATCH_PREFIX = ">>>>> Dispatching to"
        /** Looper 分发结束日志前缀。 */
        private const val FINISH_PREFIX = "<<<<< Finished to"
        /** 行分隔符。 */
        private const val LINE_SEPARATOR = "\n"
        /** 消息字段最大长度。 */
        private const val FIELD_MSG_MAX_LENGTH = 200
        /** 空闲状态下的消息分发序号哨兵。 */
        private const val IDLE_DISPATCH_SEQ = 0L
        /** 看门狗最短调度间隔（毫秒）。 */
        private const val MIN_WATCHDOG_DELAY_MS = 1L
        /** Finished 侧等待进行中抓栈发布的模块级累计预算（毫秒），有硬上限绝不无限阻塞主线程。 */
        private const val CAPTURE_WAIT_BUDGET_MS = 20L
        /** 单次等待抓栈发布的自旋片（毫秒）。 */
        private const val CAPTURE_WAIT_SLICE_MS = 1L
        /** 每毫秒纳秒数，用于等待预算换算。 */
        private const val NANOS_PER_MILLI = 1_000_000L
        /** 自监控 tag：看门狗抓栈异常隔离。 */
        private const val ERROR_TAG_WATCHDOG = "slow_method_watchdog"
    }
}
