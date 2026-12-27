package com.apm.slowmethod

import android.os.Handler
import android.os.Looper
import com.apm.core.Apm
import com.apm.core.ApmExecutors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 栈采样分析器。
 * 当 Looper hook 检测到慢方法时，触发式启动栈采样。
 * 定期抓取主线程堆栈，统计方法出现在栈中的频率，
 * 从而精确定位热点方法（无需 ASM 字节码插桩）。
 *
 * 采样模式是 Matrix 全量插桩和 Looper hook 之间的折中方案：
 * - 开销远低于全量插桩（只在触发时采样）
 * - 精度高于纯 Looper hook（能定位到具体方法）
 *
 * @param config 慢方法配置（含采样开关、采样间隔与窗口、Top N 数量）
 */
class StackSamplingProfiler(private val config: SlowMethodConfig) {

    /**
     * 采样线程，避免在主线程上做采样操作。
     * 显式设为普通优先级：栈采样是时间敏感型测量，若被宿主负载饿死会导致采样间隔漂移、
     * 热点统计失真。HandlerThread 默认即为普通优先级，此处显式声明以固化该契约。
     */
    private val samplingThread = ApmExecutors.newHandlerThread(THREAD_NAME).apply {
        // 复用 SDK 两级优先级常量：栈采样是时间敏感型测量，用普通优先级避免被宿主负载饿死而采样失真。
        priority = ApmExecutors.PRIORITY_MEASUREMENT
    }
    /** 采样线程 Handler。 */
    private val samplingHandler = Handler(samplingThread.looper)
    /** 方法热点计数器：方法签名 → 出现次数。 */
    private val hotMethods = ConcurrentHashMap<String, AtomicInteger>()
    /** 总采样次数（跨主线程与采样线程原子访问）。 */
    private val sampleCount = AtomicInteger(0)
    /** 是否正在采样。 */
    @Volatile
    private var sampling = false
    /** 当前活跃的周期采样任务引用，便于独立取消而不误删同线程看门狗任务。 */
    private var activeSamplingRunnable: Runnable? = null
    /** 当前活跃的采样窗口截止任务引用。 */
    private var activeWindowStopRunnable: Runnable? = null
    /** 供模块内部测试与看门狗协作读取采样线程 Looper。 */
    internal val samplingLooper: Looper
        get() = samplingThread.looper
    /** 供模块内部查询当前是否处于活跃采样窗口。 */
    internal val isSampling: Boolean
        get() = sampling
    /** 钳制后的采样间隔（毫秒），防止 <=0 造成 0ms 紧循环持续挂起主线程。 */
    private val effectiveSamplingIntervalMs = config.samplingIntervalMs.coerceAtLeast(MIN_SAMPLING_INTERVAL_MS)
    /** 钳制后的采样窗口（毫秒）。 */
    private val effectiveSamplingWindowMs = config.samplingWindowMs.coerceAtLeast(MIN_SAMPLING_WINDOW_MS)
    /** 钳制后的 Top N 上限，防止负值触发 List.take IllegalArgumentException。 */
    private val effectiveTopMethodCount = config.topMethodCount.coerceAtLeast(0)
    /** 单次抓栈方法去重集合（仅在同步采样线程复用，避免递归调用重复累加导致 hitCount > sampleCount）。 */
    private val seenInSample = HashSet<String>()
    /** 采样结果回调。 */
    var onSamplingComplete: ((topMethods: List<MethodSample>, sampleCount: Int) -> Unit)? = null

    /**
     * 在采样工作线程上延迟调度慢分发看门狗任务。
     *
     * @param delayMs 延迟毫秒数
     * @param task 看门狗回调
     * @return 若线程仍存活并成功入队则返回 true
     */
    internal fun postWatchdog(delayMs: Long, task: Runnable): Boolean {
        return samplingHandler.postDelayed(task, delayMs)
    }

    /**
     * 从采样工作线程移除指定的看门狗任务。
     *
     * @param task 待移除的看门狗回调
     */
    internal fun removeWatchdog(task: Runnable) {
        samplingHandler.removeCallbacks(task)
    }

    /**
     * 启动栈采样。
     * 在独立线程上定期抓取主线程堆栈，持续 samplingWindowMs 毫秒。
     */
    @Synchronized
    fun startSampling() {
        if (sampling) {
            return
        }
        if (!config.enableStackSampling) {
            return
        }
        sampling = true
        sampleCount.set(0)
        hotMethods.clear()

        // 定期采样任务
        val samplingRunnable = object : Runnable {
            override fun run() {
                if (!sampling) {
                    return
                }
                try {
                    // 抓取主线程堆栈
                    captureMainThreadStack()
                    // 继续下一次采样
                    if (sampling) {
                        samplingHandler.postDelayed(this, effectiveSamplingIntervalMs)
                    }
                } catch (error: Exception) {
                    Apm.recordInternalError(ERROR_TAG_SAMPLING, error)
                }
            }
        }
        val windowStopRunnable = Runnable {
            try {
                if (sampling) {
                    stopSampling()
                }
            } catch (error: Exception) {
                Apm.recordInternalError(ERROR_TAG_SAMPLING, error)
            }
        }
        activeSamplingRunnable = samplingRunnable
        activeWindowStopRunnable = windowStopRunnable
        samplingHandler.post(samplingRunnable)

        // 设置窗口结束回调（仅在仍处于本次活跃采样时自动停止并汇报）
        samplingHandler.postDelayed(windowStopRunnable, effectiveSamplingWindowMs)
    }

    /**
     * 停止栈采样并输出结果。
     * 按出现次数排序，取 Top N 热点方法；多次停止时后续仅返回空列表与 0 样本，不重复上报旧窗口热点。
     */
    fun stopSampling() {
        val (topMethods, samples) = finishSamplingLocked()
        // 结果回调在监视器之外执行：回调会进入 Apm.emit 并可能同步调用宿主业务上下文 provider，
        // 持锁回调会让主线程 Finished 路径的 startSampling() 被采样线程上的宿主代码阻塞。
        try {
            onSamplingComplete?.invoke(topMethods, samples)
        } catch (error: Exception) {
            Apm.recordInternalError(ERROR_TAG_SAMPLING_CALLBACK, error)
        }
    }

    /** 原子地停止采样、取出并清空 Top N 结果快照；调用方在监视器之外消费回调。 */
    @Synchronized
    private fun finishSamplingLocked(): Pair<List<MethodSample>, Int> {
        sampling = false
        // 仅移除采样自身任务，避免清除同 Handler 上正在运行的慢消息看门狗
        activeSamplingRunnable?.let { samplingHandler.removeCallbacks(it) }
        activeWindowStopRunnable?.let { samplingHandler.removeCallbacks(it) }
        activeSamplingRunnable = null
        activeWindowStopRunnable = null

        val count = sampleCount.getAndSet(0)
        // 排序并取 Top N，然后清空避免后续重复 stopSampling 再次上报同一窗口
        val topMethods = hotMethods.entries
            .sortedByDescending { it.value.get() }
            .take(effectiveTopMethodCount)
            .map { MethodSample(it.key, it.value.get()) }
        hotMethods.clear()
        return topMethods to count
    }

    /**
     * 抓取主线程堆栈并统计方法热点。
     * 先按类名过滤系统/框架帧避免无效字符串拼接，并在单次采样内按方法签名去重（防止递归帧放大计数）。
     */
    private fun captureMainThreadStack() {
        val mainThread = Looper.getMainLooper().thread
        val stackTrace = mainThread.stackTrace
        synchronized(this) {
            if (!sampling) {
                return
            }
            seenInSample.clear()
            for (element in stackTrace) {
                if (shouldSkipClass(element.className)) {
                    continue
                }
                val signature = "${element.className}.${element.methodName}"
                if (seenInSample.add(signature)) {
                    hotMethods.getOrPut(signature) { AtomicInteger(0) }.incrementAndGet()
                }
            }
            seenInSample.clear()
            sampleCount.incrementAndGet()
        }
    }

    /**
     * 判断类名是否应跳过。
     * 过滤掉系统类和框架类，只保留业务方法。
     */
    private fun shouldSkipClass(className: String): Boolean {
        // 跳过 Android 系统类、ART/Dalvik 帧、Java 标准库及 APM 慢方法模块自身包装帧
        return className.startsWith("android.")
                || className.startsWith("androidx.")
                || className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("kotlin.")
                || className.startsWith("com.android.")
                || className.startsWith("dalvik.")
                || className.startsWith("sun.")
                || className.startsWith(APM_SLOW_METHOD_PACKAGE_PREFIX)
    }

    /**
     * 释放采样线程资源。
     */
    fun destroy() {
        sampling = false
        activeSamplingRunnable = null
        activeWindowStopRunnable = null
        samplingHandler.removeCallbacksAndMessages(null)
        samplingThread.quitSafely()
    }

    /** 方法采样结果。 */
    data class MethodSample(
        /** 方法签名（ClassName.methodName）。 */
        val methodSignature: String,
        /** 出现在采样堆栈中的次数。 */
        val hitCount: Int
    )

    companion object {
        /** 采样线程名。 */
        private const val THREAD_NAME = "apm-stack-sampler"
        /** APM 慢方法模块包名前缀，避免把监控框架帧计入业务热点。 */
        private const val APM_SLOW_METHOD_PACKAGE_PREFIX = "com.apm.slowmethod."
        /** 最短采样间隔（毫秒），避免 0ms 紧循环。 */
        private const val MIN_SAMPLING_INTERVAL_MS = 1L
        /** 最短采样窗口（毫秒）。 */
        private const val MIN_SAMPLING_WINDOW_MS = 1L
        /** 自监控 tag：采样循环异常隔离。 */
        private const val ERROR_TAG_SAMPLING = "stack_sampling_loop"
        /** 自监控 tag：采样完成回调异常隔离。 */
        private const val ERROR_TAG_SAMPLING_CALLBACK = "stack_sampling_callback"
    }
}
