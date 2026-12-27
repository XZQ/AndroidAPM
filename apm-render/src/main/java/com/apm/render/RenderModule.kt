package com.apm.render

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.apm.core.Apm
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * 渲染监控模块。
 * 检测 View 层级过深、View 数量过多导致的渲染性能问题。
 *
 * 监控策略：
 * 1. 在 Activity onActivityCreated 后延迟检测 View 树
 * 2. 遍历 View 树统计数量和最大深度
 * 3. 超阈值时上报告警
 *
 * 注意：过度绘制的精确检测需要配合系统开发者选项（Show HW Overdraw），
 * 本模块侧重 View 层级分析，帮助减少不必要的嵌套。
 */
class RenderModule(private val config: RenderConfig = RenderConfig()) : ApmModule, Application.ActivityLifecycleCallbacks {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null
    /** 主线程 Handler。 */
    private val mainHandler = Handler(Looper.getMainLooper())
    /** 是否正在监控。 */
    @Volatile
    private var monitoring = false
    /** OEM FrameMetrics 读取失败每会话最多记录一次，避免逐帧诊断风暴。 */
    @Volatile
    private var frameMetricsReadErrorRecorded = false

    /** Active frame listeners retained weakly by Activity. */
    private val frameListeners = WeakHashMap<Activity, Window.OnFrameMetricsAvailableListener>()

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    /** 注册 Activity 生命周期回调。 */
    @Synchronized
    override fun onStart() {
        if (monitoring || !config.enableRenderMonitor) {
            return
        }
        monitoring = true
        frameMetricsReadErrorRecorded = false
        apmContext?.application?.registerActivityLifecycleCallbacks(this)
        apmContext?.logger?.d("Render module started")
    }

    /** 注销回调。 */
    @Synchronized
    override fun onStop() {
        val entriesToDetach: List<Pair<Activity, Window.OnFrameMetricsAvailableListener>> =
            synchronized(frameListeners) {
                if (!monitoring) {
                    return
                }
                monitoring = false
                frameListeners.entries.map { (activity, listener) -> activity to listener }
                    .also { frameListeners.clear() }
            }
        for ((activity, listener) in entriesToDetach) {
            removeFrameMetricsListenerSafely(activity, listener)
        }
        mainHandler.removeCallbacksAndMessages(null)
        apmContext?.application?.unregisterActivityLifecycleCallbacks(this)
    }

    /**
     * Activity 创建后，延迟检测 View 树。
     * 延迟是为了等布局完成；使用弱引用避免延迟期间钉住已销毁 Activity。
     */
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (!monitoring) {
            return
        }
        val activityRef = WeakReference(activity)
        mainHandler.postDelayed({
            val target = activityRef.get() ?: return@postDelayed
            inspectViewTree(target)
        }, INSPECT_DELAY_MS)
    }

    /** Starts supported API 24+ frame-duration collection for one visible Activity. */
    override fun onActivityStarted(activity: Activity) {
        if (!monitoring) {
            return
        }
        attachFrameMetrics(activity)
    }

    /** Stops frame callbacks when the Activity leaves the visible state. */
    override fun onActivityStopped(activity: Activity) {
        detachFrameMetrics(activity)
    }

    /**
     * 检测 Activity 的 View 树。
     * 遍历已创建的 DecorView，统计 View 数量和最大深度，并隔离宿主主线程异常。
     */
    private fun inspectViewTree(activity: Activity) {
        if (!monitoring || activity.isDestroyed || activity.isFinishing) {
            return
        }
        try {
            // 使用 peekDecorView() 避免在 NoDisplay 或正在销毁的 Activity 上强行触发 DecorView 创建。
            val rootView = activity.window?.peekDecorView() ?: return
            val result = traverseViewTree(rootView, depth = 0)

            val stats = RenderStats(
                viewCount = result.viewCount,
                maxDepth = result.maxDepth,
                activityName = activity.javaClass.simpleName
            )

            // View 数量过多
            if (stats.viewCount >= config.viewCountThreshold) {
                reportViewCountSpike(stats)
            }

            // 层级过深
            if (stats.maxDepth >= config.viewDepthThreshold) {
                reportDeepHierarchy(stats)
            }
        } catch (error: Exception) {
            Apm.recordInternalError(ERROR_VIEW_TREE_INSPECT, error)
        }
    }

    /**
     * 递归遍历 View 树。
     * 统计 View 总数和最大深度。
     */
    private fun traverseViewTree(view: View, depth: Int): ViewTraversalResult {
        // 整棵树只分配一个累加器，避免每个 View 都在主线程产生一个结果对象。
        val accumulator = TraversalAccumulator()
        accumulateViewTree(view, depth, accumulator)
        return ViewTraversalResult(accumulator.viewCount, accumulator.maxDepth)
    }

    /**
     * 递归累加 View 总数与最大深度。
     *
     * @param view 当前节点
     * @param depth 当前深度
     * @param accumulator 本次遍历共享的累加器
     */
    private fun accumulateViewTree(view: View, depth: Int, accumulator: TraversalAccumulator) {
        accumulator.viewCount++
        if (depth > accumulator.maxDepth) {
            accumulator.maxDepth = depth
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                accumulateViewTree(child, depth + 1, accumulator)
            }
        }
    }

    /** 上报 View 数量过多。 */
    private fun reportViewCountSpike(stats: RenderStats) {
        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_VIEW_COUNT_SPIKE,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_VIEW_COUNT to stats.viewCount,
                FIELD_ACTIVITY to stats.activityName,
                FIELD_THRESHOLD to config.viewCountThreshold,
                FIELD_TIMESTAMP to stats.timestamp
            )
        )
    }

    /** 上报层级过深。 */
    private fun reportDeepHierarchy(stats: RenderStats) {
        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_DEEP_HIERARCHY,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_MAX_DEPTH to stats.maxDepth,
                FIELD_VIEW_COUNT to stats.viewCount,
                FIELD_ACTIVITY to stats.activityName,
                FIELD_THRESHOLD to config.viewDepthThreshold,
                FIELD_TIMESTAMP to stats.timestamp
            )
        )
    }

    /** Attaches one listener without duplicating callbacks across repeated starts. */
    private fun attachFrameMetrics(activity: Activity) {
        synchronized(frameListeners) {
            // Recheck monitoring under frameListeners lock so background onStop() cannot miss a concurrent attach.
            if (!monitoring || frameListeners.containsKey(activity)) {
                return
            }
            val accumulator = FrameMetricsAccumulator(
                windowSize = FRAME_METRICS_WINDOW_SIZE,
                slowFrameThresholdNanos = slowFrameThresholdNanos()
            )
            val activityName = activity.javaClass.simpleName
            // Capture WeakReference so the WeakHashMap value never forms a strong reference cycle back to Activity.
            val activityRef = WeakReference(activity)
            val listener = object : Window.OnFrameMetricsAvailableListener {
                override fun onFrameMetricsAvailable(
                    window: Window,
                    metrics: FrameMetrics,
                    droppedSinceLast: Int
                ) {
                    if (!monitoring) {
                        return
                    }
                    try {
                        val totalDurationNanos = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                        val snapshot = accumulator.record(totalDurationNanos, droppedSinceLast)
                        if (snapshot != null) {
                            reportFrameMetrics(activityName, snapshot)
                        }
                    } catch (error: Exception) {
                        // OEM 实现抛异常时摘除该监听器，避免主线程逐帧异常风暴；
                        // 与 FPS 模块 readFrameMetric 的会话级一次性记录契约一致。
                        activityRef.get()?.let(::detachFrameMetrics)
                        if (!frameMetricsReadErrorRecorded) {
                            frameMetricsReadErrorRecorded = true
                            Apm.recordInternalError(ERROR_FRAME_METRICS_READ, error)
                        }
                    }
                }
            }
            frameListeners[activity] = listener
            try {
                activity.window.addOnFrameMetricsAvailableListener(listener, mainHandler)
            } catch (error: RuntimeException) {
                // A vendor Window implementation may reject listener setup;
                // isolate that Activity without disabling hierarchy checks.
                frameListeners.remove(activity)
                apmContext?.logger?.e("Failed to attach FrameMetrics for $activityName", error)
                Apm.recordInternalError(ERROR_FRAME_METRICS_ATTACH, error)
            }
        }
    }

    /** Removes one previously attached frame listener. */
    private fun detachFrameMetrics(activity: Activity) {
        val listener = synchronized(frameListeners) { frameListeners.remove(activity) } ?: return
        removeFrameMetricsListenerSafely(activity, listener)
    }

    /** Isolates OEM Window listener-removal errors during detach or shutdown. */
    private fun removeFrameMetricsListenerSafely(
        activity: Activity,
        listener: Window.OnFrameMetricsAvailableListener
    ) {
        try {
            activity.window.removeOnFrameMetricsAvailableListener(listener)
        } catch (error: RuntimeException) {
            apmContext?.logger?.e("Failed to detach FrameMetrics for ${activity.javaClass.simpleName}", error)
            Apm.recordInternalError(ERROR_FRAME_METRICS_DETACH, error)
        }
    }

    /** Converts the configured millisecond threshold without long overflow. */
    private fun slowFrameThresholdNanos(): Long = config.slowFrameThresholdMs
        .coerceAtLeast(1L)
        .coerceAtMost(Long.MAX_VALUE / NANOS_PER_MILLISECOND) * NANOS_PER_MILLISECOND

    /** Emits one bounded frame-metrics summary. */
    private fun reportFrameMetrics(activityName: String, snapshot: FrameMetricsSnapshot) {
        Apm.emit(
            module = MODULE_NAME,
            name = EVENT_FRAME_METRICS,
            kind = ApmEventKind.METRIC,
            severity = if (snapshot.slowFrameCount > 0) ApmSeverity.WARN else ApmSeverity.INFO,
            priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_ACTIVITY to activityName,
                FIELD_FRAME_COUNT to snapshot.frameCount,
                FIELD_SLOW_FRAME_COUNT to snapshot.slowFrameCount,
                FIELD_AVERAGE_FRAME_MS to
                    (snapshot.totalDurationNanos.toDouble() / snapshot.frameCount / NANOS_PER_MILLISECOND),
                FIELD_MAX_FRAME_MS to snapshot.maxDurationNanos.toDouble() / NANOS_PER_MILLISECOND,
                FIELD_DROPPED_FRAMES to snapshot.droppedFrames,
                FIELD_THRESHOLD to config.slowFrameThresholdMs.coerceAtLeast(1L)
            )
        )
    }

    // 空实现的回调
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        detachFrameMetrics(activity)
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    /** View 树遍历结果。 */
    private data class ViewTraversalResult(val viewCount: Int, val maxDepth: Int)

    /** 一次 View 树遍历共享的可变累加器。 */
    private class TraversalAccumulator {
        /** 已遍历的 View 总数。 */
        var viewCount = 0
        /** 观察到的最大深度。 */
        var maxDepth = 0
    }

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "render"
        /** View 数量告警事件。 */
        private const val EVENT_VIEW_COUNT_SPIKE = "view_count_spike"
        /** 层级过深事件。 */
        private const val EVENT_DEEP_HIERARCHY = "deep_hierarchy"
        /** Fixed-window FrameMetrics summary event. */
        private const val EVENT_FRAME_METRICS = "frame_metrics"
        /** 字段：View 数量。 */
        private const val FIELD_VIEW_COUNT = "viewCount"
        /** 字段：最大深度。 */
        private const val FIELD_MAX_DEPTH = "maxDepth"
        /** 字段：Activity 名。 */
        private const val FIELD_ACTIVITY = "activity"
        /** 字段：阈值。 */
        private const val FIELD_THRESHOLD = "threshold"
        /** 字段：渲染视图采样时间戳（Unix epoch 毫秒）。 */
        private const val FIELD_TIMESTAMP = "timestamp"
        /** Field: number of frames in one metrics window. */
        private const val FIELD_FRAME_COUNT = "frameCount"
        /** Field: slow frames in one metrics window. */
        private const val FIELD_SLOW_FRAME_COUNT = "slowFrameCount"
        /** Field: average total frame duration in milliseconds. */
        private const val FIELD_AVERAGE_FRAME_MS = "averageFrameMs"
        /** Field: maximum total frame duration in milliseconds. */
        private const val FIELD_MAX_FRAME_MS = "maxFrameMs"
        /** Field: platform-reported dropped listener callbacks. */
        private const val FIELD_DROPPED_FRAMES = "droppedFrames"
        /** 延迟检测时间（毫秒），等待布局完成。 */
        private const val INSPECT_DELAY_MS = 1000L
        /** Frames summarized in one bounded metrics event. */
        private const val FRAME_METRICS_WINDOW_SIZE = 60
        /** Nanoseconds contained in one millisecond. */
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        /** Internal-error tag for vendor listener setup failures. */
        private const val ERROR_FRAME_METRICS_ATTACH = "render_frame_metrics_attach"
        /** Internal-error tag for vendor listener removal failures. */
        private const val ERROR_FRAME_METRICS_DETACH = "render_frame_metrics_detach"
        /** 自监控 tag：OEM FrameMetrics 指标读取失败。 */
        private const val ERROR_FRAME_METRICS_READ = "render_frame_metrics_read"
        /** 自监控 tag：View 树遍历异常隔离。 */
        private const val ERROR_VIEW_TREE_INSPECT = "render_view_tree_inspect"
    }
}
