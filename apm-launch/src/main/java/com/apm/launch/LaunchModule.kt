package com.apm.launch

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import com.apm.core.ApmClock
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.model.ApmEventKind
import com.apm.model.ApmEvent
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 启动监控模块。
 * 测量应用冷启动、热启动、温启动耗时，支持分阶段追踪。
 *
 * ## 启动类型定义（对标 Google最佳实践 + 微信Matrix）
 * - **冷启动**：进程创建 → 首帧渲染完成
 *   - Phase 1: processStart → attachBaseContext
 *   - Phase 2: attachBaseContext → ContentProvider.onCreate
 *   - Phase 3: ContentProvider.onCreate → Application.onCreate
 *   - Phase 3b: Application.onCreate 自身耗时（宿主同时上报 onAppOnCreateStart/End 时输出 `phaseAppOnCreateMs`）
 *   - Phase 4: Application.onCreate → firstActivity.onCreate
 *   - Phase 5: firstActivity.onCreate → firstActivity.onResume
 *   - Phase 6: firstActivity.onResume → firstFrameRendered
 *
 * - **热启动**：所有 Activity stop 后短时间恢复（Activity 仍在内存）
 * - **温启动**：所有 Activity stop 后长时间恢复（Activity 被回收，进程仍在）
 *
 * Uses Android elapsedRealtime throughout so the kernel process-start baseline and every phase
 * share one monotonic clock, including device deep sleep.
 */
class LaunchModule(private val config: LaunchConfig = LaunchConfig()) : ApmModule, Application.ActivityLifecycleCallbacks {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null

    /** 主线程 Handler，用于首帧渲染回调。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Serializes session invalidation with callback registration and final event handoff. */
    private val sessionLock = Any()

    /** Current module run; stopped runs remain permanently closed even if this instance restarts. */
    @Volatile
    private var currentSession: LaunchSession? = null

    // --- 冷启动时间戳 ---
    /**
     * 进程启动基线时间（elapsedRealtime 时基）。
     * 优先使用 [android.os.Process.getStartElapsedRealtime]（API 24+，
     * 内核记录的真实进程创建时刻），异常时回退为模块初始化时间近似值。
     */
    private var processStartMs: Long = 0L
    /** Application.onCreate 开始时间。 */
    private var appOnCreateStartMs: Long = 0L
    /** Application.onCreate 结束时间。 */
    private var appOnCreateEndMs: Long = 0L
    /** 是否已记录过冷启动（只记录一次）。 */
    private var firstActivityCreated: Boolean = false

    // --- 首帧渲染追踪 ---
    /** 第一个 Activity 的 onCreate 开始时间。 */
    private var firstActivityOnCreateMs: Long = 0L
    /** 第一个 Activity 的 onResume 开始时间。 */
    private var firstActivityOnResumeMs: Long = 0L
    /** 首帧渲染完成时间。 */
    private var firstFrameRenderedMs: Long = 0L
    /** 首帧是否已渲染。 */
    private var firstFrameRendered: Boolean = false

    // --- 热启动状态 ---
    /** 当前处于 started 状态的 Activity 弱引用身份集合，避免配置变更或晚初始化导致假热启动。 */
    private val startedActivities: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap())

    /** 热启动/温启动恢复过程跟踪器。 */
    private val relaunchTracker = RelaunchTracker(
        warmStartThresholdMs = config.warmStartThresholdMs,
        launchTimeoutMs = config.launchTimeoutMs
    )

    // --- ContentProvider 追踪 ---
    /** 实例级 ContentProvider 开始时间记录（ConcurrentHashMap 保证跨线程安全，不跨实例互相清空）。 */
    private val providerStartTimes = ConcurrentHashMap<String, Long>()
    /** ContentProvider.onCreate 累计耗时（原子更新，支持跨线程 ContentProvider 回调）。 */
    private val contentProviderTotalMs = AtomicLong(0L)
    /** ContentProvider 数量（原子更新）。 */
    private val contentProviderCount = AtomicInteger(0)

    /**
     * 记录冷启动基准时间。
     * 优先取内核记录的真实进程启动时刻（Process.getStartElapsedRealtime，
     * API 24 = minSdk，涵盖 fork 到模块初始化之间的全部耗时）；
     * 个别 ROM 异常时回退为模块初始化时间近似值。
     */
    override fun onInitialize(context: ApmContext) {
        apmContext = context
        processStartMs = try {
            // 真实进程启动时刻：比模块初始化近似值更早、更准确
            android.os.Process.getStartElapsedRealtime()
        } catch (e: Exception) {
            // 防御性回退：以模块初始化时间近似 attachBaseContext
            SystemClock.elapsedRealtime()
        }
    }

    /**
     * 注册 Activity 生命周期回调，启动监控。
     */
    override fun onStart() {
        synchronized(sessionLock) {
            // 幂等保护：重复 onStart 不得重复注册 ActivityLifecycleCallbacks 或泄漏旧 Choreographer 回调。
            if (currentSession?.active == true) {
                return
            }
            // A fresh token cannot reactivate first-frame work captured by an earlier run.
            currentSession?.active = false
            currentSession = LaunchSession(apmContext)
            // 热/温启动状态属于会话：旧会话停止后不再观察 Activity stop 事件，
            // 重启时清空 startedActivities 与 relaunchTracker 以建立干净会话基线。
            // 冷启动状态（firstActivityCreated 等）是进程级语义，刻意不重置。
            startedActivities.clear()
            relaunchTracker.reset()
            apmContext?.application?.registerActivityLifecycleCallbacks(this)
        }
        apmContext?.logger?.d("Launch module started, processStartMs=$processStartMs")
    }

    /**
     * 注销回调，清理资源。
     */
    override fun onStop() {
        val stoppedSession = synchronized(sessionLock) {
            val session = currentSession
            session?.active = false
            currentSession = null
            startedActivities.clear()
            session
        }
        val callback = stoppedSession?.frameCallback
        if (callback != null) {
            // Choreographer callbacks are independent of mainHandler's message queue.
            stoppedSession.choreographer?.removeFrameCallback(callback)
            stoppedSession.frameCallback = null
        }
        stoppedSession?.context?.application?.unregisterActivityLifecycleCallbacks(this)
        mainHandler.removeCallbacksAndMessages(null)
        // 停止时清理未配对的 provider 开始时间，避免带入下一会话。
        providerStartTimes.clear()
    }

    // --- ContentProvider 追踪 API ---

    /**
     * 记录 ContentProvider.onCreate 开始。
     * 需要在 BaseContentProvider.onCreate 入口手动调用。
     *
     * @param providerName ContentProvider 类名。
     */
    fun onContentProviderCreateStart(providerName: String) {
        if (!config.enablePhaseTracking || !config.enableContentProviderTracking) {
            return
        }
        // 宿主可能只调 start 而从不配对 end，表有界：达到上限时直接丢弃未入表的新标记，保留已有进行中记录。
        if (providerStartTimes.size >= MAX_PENDING_PROVIDER_STARTS && !providerStartTimes.containsKey(providerName)) {
            return
        }
        providerStartTimes[providerName] = SystemClock.elapsedRealtime()
    }

    /**
     * 记录 ContentProvider.onCreate 结束。
     *
     * @param providerName ContentProvider 类名。
     */
    fun onContentProviderCreateEnd(providerName: String) {
        if (!config.enablePhaseTracking || !config.enableContentProviderTracking) {
            return
        }
        val startTime = providerStartTimes.remove(providerName) ?: return
        val duration = (SystemClock.elapsedRealtime() - startTime).coerceAtLeast(0L)
        contentProviderTotalMs.addAndGet(duration)
        contentProviderCount.incrementAndGet()
    }

    /**
     * 记录 Application.onCreate 开始。
     * 在 Application.onCreate() 入口调用；与 [onAppOnCreateEnd] 配对后作为
     * `phaseAppOnCreateMs`（Application.onCreate 自身耗时）进入冷启动与首帧事件。
     */
    fun onAppOnCreateStart() {
        if (!config.enablePhaseTracking) {
            return
        }
        appOnCreateStartMs = SystemClock.elapsedRealtime()
    }

    /**
     * 记录 Application.onCreate 结束。
     * 在 Application.onCreate() 出口调用。
     */
    fun onAppOnCreateEnd() {
        if (!config.enablePhaseTracking) {
            return
        }
        appOnCreateEndMs = SystemClock.elapsedRealtime()
    }

    // --- ActivityLifecycleCallbacks ---

    /**
     * 第一个 Activity 创建时计算冷启动耗时。
     * 冷启动事件与首帧追踪都是进程级"首个 Activity"语义，只执行一次；首帧监听独立于
     * [LaunchConfig.enableColdStart]，关闭冷启动事件时仍可通过首帧事件观察启动耗时。
     */
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        val session = activeSession() ?: return
        if (firstActivityCreated) {
            return
        }
        firstActivityCreated = true

        val now = SystemClock.elapsedRealtime()
        if (config.enablePhaseTracking) {
            // 记录 Phase 4: firstActivity.onCreate 开始
            firstActivityOnCreateMs = now
        }

        // 超时阈值内的启动才算有效基线：超时的进程既不发冷启动事件，也不作为首帧基线，
        // 与是否启用冷启动事件无关（见 [LaunchConfig.enableFirstFrameTracking] 的契约）
        val coldStartMs = now - processStartMs
        if (coldStartMs > config.launchTimeoutMs) {
            return
        }

        if (config.enableColdStart) {
            // 判断告警级别
            val severity = when {
                coldStartMs >= config.coldStartSevereThresholdMs -> ApmSeverity.ERROR
                coldStartMs >= config.coldStartWarnThresholdMs -> ApmSeverity.WARN
                else -> ApmSeverity.INFO
            }

            // 基础冷启动事件
            val fields = mutableMapOf<String, Any>(
                FIELD_LAUNCH_DURATION_MS to coldStartMs,
                FIELD_FIRST_ACTIVITY to activity.javaClass.simpleName,
                FIELD_IS_COLD_START to true,
                FIELD_LAUNCH_TYPE to LAUNCH_TYPE_COLD,
                FIELD_PROCESS_NAME to (apmContext?.processName.orEmpty())
            )

            // 分阶段耗时：与 reportFirstFrame 保持一致，仅在记录到真实边界时输出拆分阶段，
            // 避免未调用 onAppOnCreateEnd 时把同一段总冷启耗时重复记入 appCreate 与 activityCreate。
            if (config.enablePhaseTracking) {
                if (appOnCreateEndMs > 0L) {
                    fields[FIELD_PHASE_APP_CREATE_MS] = (appOnCreateEndMs - processStartMs).coerceAtLeast(0L)
                    fields[FIELD_PHASE_ACTIVITY_CREATE_MS] = (now - appOnCreateEndMs).coerceAtLeast(0L)
                }
                putAppOnCreatePhase(fields)
                fields[FIELD_PHASE_CONTENT_PROVIDER_MS] = contentProviderTotalMs.get()
                fields[FIELD_PHASE_CONTENT_PROVIDER_COUNT] = contentProviderCount.get()
            }

            emitForSession(
                session = session,
                name = EVENT_COLD_START,
                kind = ApmEventKind.METRIC,
                severity = severity, priority = ApmPriority.HIGH,
                fields = fields
            )
        }

        // 注册首帧渲染监听
        if (config.enableFirstFrameTracking) {
            registerFirstFrameListener(session)
        }
    }

    /**
     * Adds the host-reported Application.onCreate duration when both boundaries were recorded.
     *
     * @param fields target event fields
     */
    private fun putAppOnCreatePhase(fields: MutableMap<String, Any>) {
        if (appOnCreateStartMs > 0L && appOnCreateEndMs >= appOnCreateStartMs) {
            fields[FIELD_PHASE_APP_ON_CREATE_MS] = appOnCreateEndMs - appOnCreateStartMs
        }
    }

    /**
     * Activity onResume 时记录 Phase 5。
     * 对首帧渲染追踪至关重要。
     */
    override fun onActivityResumed(activity: Activity) {
        val session = activeSession() ?: return
        if (firstActivityCreated && firstActivityOnResumeMs <= 0L && config.enablePhaseTracking) {
            // 记录 Phase 5: firstActivity.onResume
            firstActivityOnResumeMs = SystemClock.elapsedRealtime()
        }

        // 热/温启动的恢复耗时以 resumed 结束，避免把后台停留时间当成启动耗时。
        reportRelaunchIfNeeded(activity, session)
    }

    /**
     * Activity 启动时检查是否为热启动/温启动。
     * 热启动条件：之前所有 Activity 都已 stop，且这是第一个重新启动的。
     */
    override fun onActivityStarted(activity: Activity) {
        if (activeSession() == null) {
            return
        }
        synchronized(sessionLock) {
            startedActivities.add(activity)
        }
        // 热启动/温启动的判定与计时由 tracker 在恢复路径的第一个 start 启动。
        relaunchTracker.onActivityStarted(SystemClock.elapsedRealtime())
    }

    /**
     * Activity 停止时更新计数。
     * 所有 Activity 都 stop 后记录时间点，为热启动计算做准备；忽略配置变更重建避免误报热启动。
     */
    override fun onActivityStopped(activity: Activity) {
        if (activeSession() == null || activity.isChangingConfigurations) {
            return
        }
        val allStopped = synchronized(sessionLock) {
            startedActivities.remove(activity) && startedActivities.isEmpty()
        }
        if (allStopped) {
            relaunchTracker.onAllActivitiesStopped(SystemClock.elapsedRealtime())
        }
    }

    /**
     * 上报待完成的热启动/温启动恢复事件。
     *
     * @param activity 当前恢复到前台的 Activity
     */
    private fun reportRelaunchIfNeeded(activity: Activity, session: LaunchSession) {
        val measurement = relaunchTracker.onActivityResumed(SystemClock.elapsedRealtime()) ?: return
        val eventName = when (measurement.launchType) {
            RelaunchTracker.LAUNCH_TYPE_HOT -> {
                if (!config.enableHotStart) {
                    return
                }
                EVENT_HOT_START
            }

            RelaunchTracker.LAUNCH_TYPE_WARM -> {
                if (!config.enableWarmStart) {
                    return
                }
                EVENT_WARM_START
            }

            else -> return
        }

        emitForSession(
            session = session,
            name = eventName,
            kind = ApmEventKind.METRIC,
            severity = ApmSeverity.INFO, priority = ApmPriority.HIGH,
            fields = mapOf(
                FIELD_LAUNCH_DURATION_MS to measurement.launchDurationMs,
                FIELD_BACKGROUND_DURATION_MS to measurement.backgroundDurationMs,
                FIELD_FIRST_ACTIVITY to activity.javaClass.simpleName,
                FIELD_IS_COLD_START to false,
                FIELD_LAUNCH_TYPE to measurement.launchType,
                FIELD_PROCESS_NAME to (apmContext?.processName.orEmpty())
            )
        )
    }

    // --- 首帧渲染追踪 ---

    /**
     * 注册首帧渲染监听。
     * 使用 Choreographer.FrameCallback 近似记录下一次 VSync 回调；它发生在 draw 之前，
     * 不能证明首帧已经提交或呈现。
     * 兼容所有 API 级别（API 16+）。
     */
    private fun registerFirstFrameListener(session: LaunchSession) {
        synchronized(sessionLock) {
            if (!session.active || currentSession !== session) {
                return
            }
            try {
                // Keep the actual Choreographer and callback so stop can remove this scheduled work.
                val choreographer = Choreographer.getInstance()
                val callback = Choreographer.FrameCallback { completeFirstFrame(session) }
                session.choreographer = choreographer
                session.frameCallback = callback
                choreographer.postFrameCallback(callback)
            } catch (e: Exception) {
                // Choreographer unavailable: the same captured token protects Handler fallback work.
                session.frameCallback = null
                session.choreographer = null
                fallbackFirstFrameDetection(session)
            }
        }
    }

    /**
     * 降级首帧检测方案。
     * 通过 Handler.post 近似记录下一次主线程调度；它同样不能证明首帧呈现。
     */
    private fun fallbackFirstFrameDetection(session: LaunchSession) {
        mainHandler.post { completeFirstFrame(session) }
    }

    /** Accepts first-frame work only for the still-active run that originally scheduled it. */
    private fun completeFirstFrame(session: LaunchSession) {
        synchronized(sessionLock) {
            if (!session.active || currentSession !== session || firstFrameRendered) {
                return
            }
            session.frameCallback = null
            firstFrameRendered = true
            firstFrameRenderedMs = SystemClock.elapsedRealtime()
        }
        reportFirstFrame(session)
    }

    /**
     * 上报首帧渲染事件。
     * 包含完整的冷启动分阶段耗时。
     */
    private fun reportFirstFrame(session: LaunchSession) {
        val totalColdStartMs = firstFrameRenderedMs - processStartMs
        val fields = mutableMapOf<String, Any>(
            FIELD_LAUNCH_DURATION_MS to totalColdStartMs,
            FIELD_IS_COLD_START to true,
            FIELD_LAUNCH_TYPE to LAUNCH_TYPE_COLD,
            FIELD_PHASE_NAME to PHASE_FIRST_FRAME
        )

        // 分阶段耗时详情
        if (config.enablePhaseTracking) {
            // Phase 1+2+3: processStart → appOnCreateEnd
            if (appOnCreateEndMs > 0L) {
                fields[FIELD_PHASE_APP_CREATE_MS] = appOnCreateEndMs - processStartMs
            }
            // Application.onCreate 自身耗时（宿主同时上报 start/end 时才有）
            putAppOnCreatePhase(fields)
            // Phase 2: ContentProvider 耗时
            val cpTotalMs = contentProviderTotalMs.get()
            if (cpTotalMs > 0L) {
                fields[FIELD_PHASE_CONTENT_PROVIDER_MS] = cpTotalMs
                fields[FIELD_PHASE_CONTENT_PROVIDER_COUNT] = contentProviderCount.get()
            }
            // Phase 4: appOnCreateEnd → firstActivity.onCreate
            if (appOnCreateEndMs > 0L && firstActivityOnCreateMs > 0L) {
                fields[FIELD_PHASE_BEFORE_ACTIVITY_MS] =
                    (firstActivityOnCreateMs - appOnCreateEndMs).coerceAtLeast(0L)
            }
            // Phase 5: firstActivity.onCreate → onResume
            if (firstActivityOnCreateMs > 0L && firstActivityOnResumeMs > 0L) {
                fields[FIELD_PHASE_ACTIVITY_LIFECYCLE_MS] =
                    (firstActivityOnResumeMs - firstActivityOnCreateMs).coerceAtLeast(0L)
            }
            // Phase 6: onResume → firstFrameRendered
            // 首帧回调可能在 onCreate 阶段投递并早于 onResume 执行，阶段耗时不得为负
            if (firstActivityOnResumeMs > 0L) {
                fields[FIELD_PHASE_FIRST_FRAME_MS] =
                    (firstFrameRenderedMs - firstActivityOnResumeMs).coerceAtLeast(0L)
            }
        }

        // 判断首帧渲染是否超时
        val severity = when {
            totalColdStartMs >= config.coldStartSevereThresholdMs -> ApmSeverity.ERROR
            totalColdStartMs >= config.coldStartWarnThresholdMs -> ApmSeverity.WARN
            else -> ApmSeverity.INFO
        }

        emitForSession(
            session = session,
            name = EVENT_FIRST_FRAME,
            kind = ApmEventKind.METRIC,
            severity = severity, priority = ApmPriority.HIGH,
            fields = fields
        )

        // 上报启动瓶颈分析
        if (config.enablePhaseTracking) {
            reportLaunchBottleneck(fields, session)
        }
    }

    /**
     * 分析启动瓶颈阶段。
     * 找出耗时最长的阶段并上报。
     */
    private fun reportLaunchBottleneck(fields: Map<String, Any>, session: LaunchSession) {
        // 收集各非重叠阶段耗时：phaseAppCreateMs 覆盖 processStart → appOnCreateEnd（包含 ContentProvider），
        // 计算瓶颈占比时先扣除已单独计量的 ContentProvider 时长，避免 content_provider 永远无法胜出。
        val phases = mutableMapOf<String, Long>()
        val contentProviderMs = (fields[FIELD_PHASE_CONTENT_PROVIDER_MS] as? Number)?.toLong()?.coerceAtLeast(0L)
        if (contentProviderMs != null && contentProviderMs > 0L) {
            phases[PHASE_CONTENT_PROVIDER] = contentProviderMs
        }
        (fields[FIELD_PHASE_APP_CREATE_MS] as? Number)?.toLong()?.let { appCreateMs ->
            val exclusiveAppInitMs = (appCreateMs - (contentProviderMs ?: 0L)).coerceAtLeast(0L)
            phases[PHASE_APP_INIT] = exclusiveAppInitMs
        }
        (fields[FIELD_PHASE_BEFORE_ACTIVITY_MS] as? Number)?.toLong()?.let {
            phases[PHASE_BEFORE_ACTIVITY] = it
        }
        (fields[FIELD_PHASE_ACTIVITY_LIFECYCLE_MS] as? Number)?.toLong()?.let {
            phases[PHASE_ACTIVITY_LIFECYCLE] = it
        }
        (fields[FIELD_PHASE_FIRST_FRAME_MS] as? Number)?.toLong()?.let {
            phases[PHASE_FIRST_FRAME] = it
        }

        // 找出瓶颈阶段
        val bottleneck = phases.maxByOrNull { it.value } ?: return
        val totalDuration = (fields[FIELD_LAUNCH_DURATION_MS] as? Number)?.toLong() ?: return
        if (totalDuration <= 0L) {
            return
        }

        // 瓶颈阶段占比超过 40% 才上报
        val ratio = bottleneck.value.toDouble() / totalDuration.toDouble()
        if (ratio >= BOTTLENECK_REPORT_RATIO) {
            emitForSession(
                session = session,
                name = EVENT_LAUNCH_BOTTLENECK,
                kind = ApmEventKind.ALERT,
                severity = ApmSeverity.WARN, priority = ApmPriority.HIGH,
                fields = mapOf(
                    FIELD_BOTTLENECK_PHASE to bottleneck.key,
                    FIELD_BOTTLENECK_DURATION_MS to bottleneck.value,
                    FIELD_BOTTLENECK_RATIO to (ratio * PERCENT_FACTOR).toInt(),
                    FIELD_LAUNCH_DURATION_MS to totalDuration
                )
            )
        }
    }

    /** Returns the live run without exposing tokens to host callers. */
    private fun activeSession(): LaunchSession? = synchronized(sessionLock) {
        currentSession?.takeIf { it.active }
    }

    /** Preserves default/business context while binding delayed reports to their original runtime. */
    private fun emitForSession(
        session: LaunchSession,
        name: String,
        kind: ApmEventKind,
        severity: ApmSeverity,
        priority: ApmPriority,
        fields: Map<String, Any?>
    ) {
        if (!session.active) {
            return
        }
        val context = session.context ?: return
        val event = ApmEvent(
            module = MODULE_NAME,
            name = name,
            kind = kind,
            severity = severity,
            priority = priority,
            timestamp = ApmClock.wallTimeMillis(),
            processName = context.processName,
            fields = fields
        )
        // Host business-context callbacks run before acquiring the module gate for final handoff.
        context.emitInSession(event, critical = false) { handoff ->
            synchronized(sessionLock) {
                if (session.active && currentSession === session) handoff() else false
            }
        }
    }

    /** One module run, with callback handles retained independently of any later initialization. */
    private class LaunchSession(
        /** Runtime captured at start, never replaced by a later onInitialize. */
        val context: ApmContext?
    ) {
        /** Permanently false after stop or replacement. */
        @Volatile
        var active = true

        /** Choreographer that owns the scheduled first-frame callback. */
        var choreographer: Choreographer? = null

        /** Actual first-frame callback cancelled during stop. */
        @Volatile
        var frameCallback: Choreographer.FrameCallback? = null
    }

    // --- 空实现的回调 ---

    /** Activity 暂停回调（不使用）。 */
    override fun onActivityPaused(activity: Activity) = Unit
    /** Activity 销毁回调（不使用）。 */
    override fun onActivityDestroyed(activity: Activity) = Unit
    /** Activity 保存状态回调（不使用）。 */
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "launch"
        /** 冷启动事件名。 */
        private const val EVENT_COLD_START = "cold_start"
        /** 热启动事件名。 */
        private const val EVENT_HOT_START = "hot_start"
        /** 温启动事件名。 */
        private const val EVENT_WARM_START = "warm_start"
        /** 首帧渲染事件名。 */
        private const val EVENT_FIRST_FRAME = "first_frame_rendered"
        /** 启动瓶颈事件名。 */
        private const val EVENT_LAUNCH_BOTTLENECK = "launch_bottleneck"

        // --- 字段常量 ---
        /** 字段：启动耗时。 */
        private const val FIELD_LAUNCH_DURATION_MS = "launchDurationMs"
        /** 字段：首个 Activity 类名。 */
        private const val FIELD_FIRST_ACTIVITY = "firstActivityClass"
        /** 字段：是否冷启动。 */
        private const val FIELD_IS_COLD_START = "isColdStart"
        /** 字段：进程名。 */
        private const val FIELD_PROCESS_NAME = "processName"
        /** 字段：启动类型。 */
        private const val FIELD_LAUNCH_TYPE = "launchType"
        /** 字段：后台停留时长。 */
        private const val FIELD_BACKGROUND_DURATION_MS = "backgroundDurationMs"
        /** 字段：Application 创建阶段耗时。 */
        private const val FIELD_PHASE_APP_CREATE_MS = "phaseAppCreateMs"
        /** 字段：Application.onCreate 自身耗时（宿主同时上报 start/end 时才有）。 */
        private const val FIELD_PHASE_APP_ON_CREATE_MS = "phaseAppOnCreateMs"
        /** 字段：ContentProvider 阶段耗时。 */
        private const val FIELD_PHASE_CONTENT_PROVIDER_MS = "phaseContentProviderMs"
        /** 字段：ContentProvider 数量。 */
        private const val FIELD_PHASE_CONTENT_PROVIDER_COUNT = "phaseContentProviderCount"
        /** 字段：Activity 创建阶段耗时。 */
        private const val FIELD_PHASE_ACTIVITY_CREATE_MS = "phaseActivityCreateMs"
        /** 字段：Application 创建到 Activity 之间的耗时。 */
        private const val FIELD_PHASE_BEFORE_ACTIVITY_MS = "phaseBeforeActivityMs"
        /** 字段：Activity 生命周期耗时（onCreate→onResume）。 */
        private const val FIELD_PHASE_ACTIVITY_LIFECYCLE_MS = "phaseActivityLifecycleMs"
        /** 字段：首帧渲染耗时（onResume→firstFrame）。 */
        private const val FIELD_PHASE_FIRST_FRAME_MS = "phaseFirstFrameMs"
        /** 字段：阶段名。 */
        private const val FIELD_PHASE_NAME = "phaseName"
        /** 字段：瓶颈阶段名。 */
        private const val FIELD_BOTTLENECK_PHASE = "bottleneckPhase"
        /** 字段：瓶颈阶段耗时。 */
        private const val FIELD_BOTTLENECK_DURATION_MS = "bottleneckDurationMs"
        /** 字段：瓶颈占比百分比。 */
        private const val FIELD_BOTTLENECK_RATIO = "bottleneckRatioPercent"

        // --- 启动类型值 ---
        /** 启动类型值：冷启动。 */
        private const val LAUNCH_TYPE_COLD = "cold"

        // --- 阶段名 ---
        /** 阶段名：Application 初始化。 */
        private const val PHASE_APP_INIT = "app_init"
        /** 阶段名：ContentProvider 初始化。 */
        private const val PHASE_CONTENT_PROVIDER = "content_provider"
        /** 阶段名：Application→Activity 间隔。 */
        private const val PHASE_BEFORE_ACTIVITY = "before_activity"
        /** 阶段名：Activity 生命周期。 */
        private const val PHASE_ACTIVITY_LIFECYCLE = "activity_lifecycle"
        /** 阶段名：首帧渲染。 */
        private const val PHASE_FIRST_FRAME = "first_frame"

        // --- 阈值常量 ---
        /** 瓶颈上报最低占比：40%。 */
        private const val BOTTLENECK_REPORT_RATIO = 0.4
        /** 百分比转换因子。 */
        private const val PERCENT_FACTOR = 100.0

        /** 未配对 end 的 provider 开始时间上限，超出即丢弃新标记而不是无界增长。 */
        private const val MAX_PENDING_PROVIDER_STARTS = 256
    }
}
