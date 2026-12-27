package com.apm.fps

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.Display
import com.apm.core.Apm
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority

/**
 * FPS 监控模块。
 * 基于 [FpsMonitor] 双引擎采集（Choreographer + FrameMetrics），
 * 支持丢帧严重程度分级、设备刷新率自适应、渲染管线各阶段耗时拆分。
 *
 * 对标 Matrix TraceCanary：
 * - 丢帧严重程度分级（MINOR/MODERATE/SEVERE）
 * - Activity 场景感知
 * - API 24+ FrameMetrics 细粒度渲染分析
 */
class FpsModule(private val config: FpsConfig = FpsConfig()) : ApmModule, Application.ActivityLifecycleCallbacks {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null

    /** FPS 监控器，延迟到 Activity 主线程回调中创建，避免后台线程构造 Choreographer。 */
    private var fpsMonitor: FpsMonitor? = null

    /** 当前前台 Activity 类名，用于场景标注。 */
    private var currentScene: String = ""

    /** 是否已注册生命周期回调。 */
    @Volatile
    private var started = false

    /** 当前活跃的前台 Activity 弱引用，避免旧 Activity pause 停止新 Activity 的监控。 */
    private var resumedActivityRef: java.lang.ref.WeakReference<Activity>? = null

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    /** 注册 Activity 生命周期回调，用于场景感知。 */
    @Synchronized
    override fun onStart() {
        if (started || !config.enableFpsMonitor) {
            return
        }
        started = true
        apmContext?.application?.registerActivityLifecycleCallbacks(this)
        apmContext?.logger?.d("FPS module started, frameMetrics=${config.enableFrameMetrics}")
    }

    /** 注销回调并停止监控。 */
    @Synchronized
    override fun onStop() {
        if (!started) {
            return
        }
        started = false
        resumedActivityRef = null
        fpsMonitor?.stop()
        apmContext?.application?.unregisterActivityLifecycleCallbacks(this)
    }

    /**
     * Activity 恢复时开始 FPS 监控。
     * 记录当前场景名，获取设备刷新率，绑定 FrameMetrics。
     */
    @Synchronized
    override fun onActivityResumed(activity: Activity) {
        if (!started) {
            return
        }
        resumedActivityRef = java.lang.ref.WeakReference(activity)
        currentScene = activity.javaClass.simpleName
        val monitor = getOrCreateMonitor()
        // 获取设备刷新率并设置到 FpsMonitor
        updateRefreshRate(activity, monitor)
        // 绑定 Window 用于 FrameMetrics（API 24+）
        monitor.bindWindow(activity.window)
        monitor.start()
    }

    /**
     * Activity 暂停时停止 FPS 监控。
     * 仅在当前暂停的正是最新恢复的 Activity 时停止，防止页面切换交叠期间误停新页面的采集。
     */
    @Synchronized
    override fun onActivityPaused(activity: Activity) {
        val currentResumed = resumedActivityRef?.get()
        if (currentResumed == null || currentResumed === activity) {
            resumedActivityRef = null
            fpsMonitor?.stop()
        }
    }

    // 空实现的回调
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    /**
     * 获取设备刷新率并设置到 FpsMonitor。
     * 支持 60Hz/90Hz/120Hz/144Hz 等不同刷新率设备。
     */
    private fun updateRefreshRate(activity: Activity, monitor: FpsMonitor) {
        try {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay
            }
            display?.let { refreshRateFromDisplay(it, monitor) }
        } catch (e: Exception) {
            // 获取刷新率失败，使用默认 60Hz；记入自监控
            Apm.recordInternalError(ERROR_TAG_REFRESH_RATE, e)
        }
    }

    /**
     * 从 Display 对象提取刷新率。
     *
     * @param display 当前 Activity 绑定的 Display
     * @param monitor 当前 FPS 监控器
     */
    private fun refreshRateFromDisplay(display: Display, monitor: FpsMonitor) {
        val rate = display.refreshRate
        monitor.setRefreshRate(rate)
        apmContext?.logger?.d("Display refresh rate: ${rate}Hz")
    }

    /**
     * 获取或创建 FPS 监控器。
     *
     * @return 绑定帧统计回调后的监控器
     */
    private fun getOrCreateMonitor(): FpsMonitor {
        fpsMonitor?.let { return it }
        // Activity lifecycle callback is delivered on the main thread, where Choreographer is available.
        val created = FpsMonitor(config).apply {
            onFrameStats = { stats -> onFrameStats(stats) }
        }
        fpsMonitor = created
        return created
    }

    /**
     * 处理帧率统计数据。
     * 当 FPS 低于告警阈值、有卡顿或有丢帧严重程度时上报事件。
     */
    private fun onFrameStats(stats: FrameStats) {
        // 只在有异常时上报
        if (!shouldReportFrameStats(stats, config)) {
            return
        }

        val fields = mutableMapOf<String, Any?>(
            FIELD_FPS to stats.fps,
            FIELD_DROPPED_FRAMES to stats.droppedFrames,
            FIELD_JANK_COUNT to stats.jankCount,
            FIELD_FROZEN_COUNT to stats.frozenCount,
            FIELD_FRAME_COUNT to stats.frameCount,
            FIELD_WINDOW_DURATION_MS to stats.windowDurationMs,
            FIELD_REFRESH_RATE to stats.refreshRate,
            FIELD_DROP_SEVERITY to stats.dropSeverity
        )

        // 附加场景信息
        if (config.enableSceneDetect && currentScene.isNotEmpty()) {
            fields[FIELD_SCENE] = currentScene
        }

        // 附加 FrameMetrics 各阶段耗时（API 24+）
        stats.frameMetricsBreakdown?.let { breakdown ->
            fields[FIELD_METRICS_MEASURE_LAYOUT_NS] = breakdown.measureLayoutNanos
            fields[FIELD_METRICS_DRAW_NS] = breakdown.drawNanos
            fields[FIELD_METRICS_SYNC_NS] = breakdown.syncNanos
            fields[FIELD_METRICS_SWAP_NS] = breakdown.swapBuffersNanos
            fields[FIELD_METRICS_DELAYED_FRAMES] = breakdown.delayedFrames
        }

        // 判断事件级别：丢帧严重程度越高，级别越高
        val severity = when {
            stats.frozenCount > 0 || stats.dropSeverity >= FrameStats.DROP_SEVERITY_SEVERE -> ApmSeverity.ERROR
            stats.jankCount > 0 || stats.dropSeverity >= FrameStats.DROP_SEVERITY_MODERATE -> ApmSeverity.WARN
            else -> ApmSeverity.INFO
        }

        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_FPS_STATS,
            kind = ApmEventKind.METRIC,
            severity = severity, priority = ApmPriority.NORMAL,
            fields = fields
        )
    }

    companion object {
        /** 自监控 tag：读取屏幕刷新率失败。 */
        private const val ERROR_TAG_REFRESH_RATE = "fps_refresh_rate"

        /** 模块名。 */
        private const val MODULE_NAME = "fps"

        /** FPS 统计事件名。 */
        private const val EVENT_FPS_STATS = "fps_stats"

        /** 字段：FPS 值。 */
        private const val FIELD_FPS = "fps"

        /** 字段：掉帧数。 */
        private const val FIELD_DROPPED_FRAMES = "droppedFrames"

        /** 字段：卡顿次数。 */
        private const val FIELD_JANK_COUNT = "jankCount"

        /** 字段：冻结次数。 */
        private const val FIELD_FROZEN_COUNT = "frozenCount"

        /** 字段：总帧数。 */
        private const val FIELD_FRAME_COUNT = "frameCount"

        /** Field: actual monotonic duration covered by frame intervals. */
        private const val FIELD_WINDOW_DURATION_MS = "windowDurationMs"

        /** 字段：场景名。 */
        private const val FIELD_SCENE = "scene"

        /** 字段：刷新率。 */
        private const val FIELD_REFRESH_RATE = "refreshRate"

        /** 字段：丢帧严重程度。 */
        private const val FIELD_DROP_SEVERITY = "dropSeverity"

        /** 字段：FrameMetrics measure+layout 耗时。 */
        private const val FIELD_METRICS_MEASURE_LAYOUT_NS = "metricsMeasureLayoutNs"

        /** 字段：FrameMetrics draw 耗时。 */
        private const val FIELD_METRICS_DRAW_NS = "metricsDrawNs"

        /** 字段：FrameMetrics sync 耗时。 */
        private const val FIELD_METRICS_SYNC_NS = "metricsSyncNs"

        /** 字段：FrameMetrics swapBuffers 耗时。 */
        private const val FIELD_METRICS_SWAP_NS = "metricsSwapNs"

        /** 字段：FrameMetrics 延迟帧数。 */
        private const val FIELD_METRICS_DELAYED_FRAMES = "metricsDelayedFrames"
    }
}

/** Low callback rate alone is not an anomaly when only actual rendered frames are observed. */
internal fun shouldReportFrameStats(stats: FrameStats, config: FpsConfig): Boolean =
    (stats.frameMetricsBreakdown == null && stats.fps < config.fpsWarnThreshold) ||
        stats.jankCount > 0 || stats.frozenCount > 0 || stats.dropSeverity > FrameStats.DROP_SEVERITY_NONE
