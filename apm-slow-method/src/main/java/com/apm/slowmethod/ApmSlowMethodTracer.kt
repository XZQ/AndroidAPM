package com.apm.slowmethod

import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ASM 插桩运行时 Tracer。
 * 由 Gradle 插件在编译期注入的 methodEnter/methodExit 调用。
 *
 * ## 工作原理
 * 1. 插桩后的代码在方法入口调用 methodEnter(methodSignature)
 * 2. 在方法出口调用 methodExit(methodSignature)
 * 3. Tracer 自动配对 enter/exit，计算方法耗时
 * 4. 超过阈值的方法自动上报
 * 5. 同时维护热点方法统计（调用次数 + 累计耗时）
 *
 * ## 线程安全
 * 使用 ConcurrentHashMap + ThreadLocal 确保多线程安全。
 */
object ApmSlowMethodTracer {

    // --- 常量 ---
    /** 默认阈值：300ms。 */
    private const val DEFAULT_THRESHOLD_MS = 300L
    /** 默认热点方法最大数。 */
    private const val DEFAULT_MAX_HOT_METHODS = 100
    /** 严重告警阈值默认值：800ms；运行期由 [configureSevereThreshold] 与模块配置同步。 */
    private const val DEFAULT_SEVERE_THRESHOLD_MS = 800L
    /** 纳秒转毫秒。 */
    private const val NANOS_PER_MILLIS = 1_000_000L
    /** ASM 插桩检测到的慢方法事件。 */
    private const val EVENT_SLOW_METHOD_INSTRUMENTED = "slow_method_instrumented"
    /** 字段：方法签名。 */
    private const val FIELD_METHOD = "method"
    /** 字段：耗时。 */
    private const val FIELD_DURATION_MS = "durationMs"
    /** 字段：阈值。 */
    private const val FIELD_THRESHOLD = "threshold"
    /** 字段：检测类型。 */
    private const val FIELD_DETECTION_TYPE = "detectionType"
    /** 检测类型值：ASM 插桩。 */
    private const val DETECTION_ASM = "asm"
    /** 每线程进入帧栈的初始深度。 */
    private const val INITIAL_FRAME_CAPACITY = 32
    /** 进入帧栈扩容倍数。 */
    private const val FRAME_GROWTH_FACTOR = 2

    /** 方法耗时阈值（毫秒），与 SlowMethodConfig 同步。 */
    private var thresholdMs: Long = DEFAULT_THRESHOLD_MS

    /** 严重告警阈值（毫秒），与 SlowMethodConfig.severeThresholdMs 同步。 */
    @Volatile
    private var severeThresholdMs: Long = DEFAULT_SEVERE_THRESHOLD_MS

    /** 是否已启用。 */
    @Volatile
    private var enabled: Boolean = false

    /** 每个线程的方法进入帧栈；并行数组实现避免每次方法入口分配 Pair 与装箱 Long。 */
    private val enterTimes = ThreadLocal<EnterFrames>()

    /** 热点方法统计：methodSignature → HotMethodInfo。 */
    private val hotMethods = ConcurrentHashMap<String, HotMethodInfo>()

    /** 热点方法最大记录数，防止内存泄漏。 */
    private var maxHotMethods: Int = DEFAULT_MAX_HOT_METHODS

    /**
     * 初始化 Tracer。
     * 由 SlowMethodModule.onStart() 调用。
     *
     * @param thresholdMs 方法耗时阈值。
     * @param maxHotMethods 热点方法最大记录数。
     */
    fun init(thresholdMs: Long, maxHotMethods: Int = DEFAULT_MAX_HOT_METHODS) {
        this.thresholdMs = thresholdMs
        this.maxHotMethods = maxHotMethods
        this.enabled = true
    }

    /** 禁用 Tracer。 */
    fun disable() {
        enabled = false
    }

    /**
     * 同步严重告警阈值，使 ASM 插桩路径与 Looper 路径使用同一份模块配置。
     *
     * 独立入口保持既有 [init] 的 JVM 签名不变（additive ABI）。
     *
     * @param severeThresholdMs 严重告警阈值（毫秒）
     */
    fun configureSevereThreshold(severeThresholdMs: Long) {
        this.severeThresholdMs = severeThresholdMs
    }

    /**
     * ASM 插桩注入：方法入口调用。
     * 记录当前方法的进入时间戳。
     *
     * @param methodSignature 方法签名（格式：className#methodName+descriptor，由 ASM 插件生成）。
     */
    @JvmStatic
    fun methodEnter(methodSignature: String) {
        if (!enabled) {
            return
        }
        getOrCreateFrames().push(methodSignature, ApmClock.monotonicTimeNanos())
    }

    /**
     * ASM 插桩注入：方法出口调用。
     * 计算方法耗时，超阈值上报，同时更新热点统计。
     *
     * @param methodSignature 方法签名（格式：className#methodName+descriptor，由 ASM 插件生成）。
     */
    @JvmStatic
    fun methodExit(methodSignature: String) {
        if (!enabled) {
            return
        }
        val frames = getOrCreateFrames()

        // Unwind stale frames until the matching method is found.
        if (frames.size == 0) {
            return
        }
        var matched = false
        while (true) {
            val candidate = frames.popSignature() ?: break
            if (candidate == methodSignature) {
                matched = true
                break
            }
        }
        if (!matched) {
            enterTimes.remove()
            return
        }
        // 弹出后 size 已减一，该下标即刚弹出帧的进入时刻。
        val enterNanos = frames.lastPoppedEnterNanos()
        if (frames.size == 0) {
            enterTimes.remove()
        }

        // 计算方法耗时
        val durationNs = (ApmClock.monotonicTimeNanos() - enterNanos).coerceAtLeast(0L)
        val durationMs = durationNs / NANOS_PER_MILLIS

        // 更新热点方法统计
        updateHotMethod(methodSignature, durationMs)

        // 超阈值上报
        if (durationMs >= thresholdMs) {
            reportSlowMethod(methodSignature, durationMs)
        }
    }

    /**
     * 获取热点方法列表（按调用次数降序）。
     */
    fun getHotMethods(): List<HotMethodInfo> {
        return hotMethods.values.sortedByDescending { it.hitCount.get() }
    }

    /** 清除热点方法统计。 */
    fun clearHotMethods() {
        hotMethods.clear()
    }

    /** 上报慢方法事件。 */
    private fun reportSlowMethod(methodSignature: String, durationMs: Long) {
        val severity = if (durationMs >= severeThresholdMs) {
            ApmSeverity.ERROR
        } else {
            ApmSeverity.WARN
        }

        Apm.emit(
            module = SlowMethodModule.MODULE_NAME_REF,
            name = EVENT_SLOW_METHOD_INSTRUMENTED,
            kind = ApmEventKind.ALERT,
            severity = severity, priority = ApmPriority.NORMAL,
            fields = mapOf(
                FIELD_METHOD to methodSignature,
                FIELD_DURATION_MS to durationMs,
                FIELD_THRESHOLD to thresholdMs,
                FIELD_DETECTION_TYPE to DETECTION_ASM
            )
        )
    }

    /** 更新热点方法统计。 */
    private fun updateHotMethod(methodSignature: String, durationMs: Long) {
        // 防止热点方法表过大
        if (hotMethods.size >= maxHotMethods && !hotMethods.containsKey(methodSignature)) {
            return
        }
        val info = hotMethods.getOrPut(methodSignature) {
            HotMethodInfo(methodSignature)
        }
        info.hitCount.incrementAndGet()
        info.totalDurationMs.addAndGet(durationMs)
    }

    /** 获取或创建当前线程的进入帧栈。 */
    private fun getOrCreateFrames(): EnterFrames {
        var frames = enterTimes.get()
        if (frames == null) {
            frames = EnterFrames()
            enterTimes.set(frames)
        }
        return frames
    }

    /**
     * 单线程方法进入帧栈。
     *
     * 签名与进入时刻使用并行数组保存：每次方法入口不分配 Pair、不装箱 Long，
     * 且不使用带同步开销的 java.util.Stack，因为帧栈始终只被所属线程访问。
     */
    private class EnterFrames {
        /** 方法签名栈；已弹出的槽位置空以避免持有过期签名引用。 */
        private var signatures: Array<String?> = arrayOfNulls(INITIAL_FRAME_CAPACITY)
        /** 与 [signatures] 下标一一对应的单调进入时刻（纳秒）。 */
        private var enterNanos: LongArray = LongArray(INITIAL_FRAME_CAPACITY)
        /** 当前帧数。 */
        var size: Int = 0
            private set

        /**
         * 压入一帧。
         *
         * @param signature 方法签名
         * @param nanos 单调进入时刻（纳秒）
         */
        fun push(signature: String, nanos: Long) {
            if (size == signatures.size) {
                // 深度超过初始容量时整体扩容，摊销后仍是零分配热路径。
                signatures = signatures.copyOf(size * FRAME_GROWTH_FACTOR)
                enterNanos = enterNanos.copyOf(size * FRAME_GROWTH_FACTOR)
            }
            signatures[size] = signature
            enterNanos[size] = nanos
            size++
        }

        /**
         * 弹出栈顶签名；栈空时返回 null。
         *
         * @return 栈顶方法签名
         */
        fun popSignature(): String? {
            if (size == 0) {
                return null
            }
            size--
            val signature = signatures[size]
            signatures[size] = null
            return signature
        }

        /**
         * 读取最近一次 [popSignature] 弹出帧的进入时刻。
         *
         * @return 弹出帧的单调进入时刻（纳秒）
         */
        fun lastPoppedEnterNanos(): Long = enterNanos[size]
    }

    /**
     * 热点方法信息。
     *
     * @property methodSignature 方法签名。
     * @property hitCount 命中次数。
     * @property totalDurationMs 累计耗时（毫秒）。
     */
    class HotMethodInfo(val methodSignature: String, val hitCount: AtomicInteger = AtomicInteger(0), val totalDurationMs: AtomicLong = AtomicLong(0L))
}
