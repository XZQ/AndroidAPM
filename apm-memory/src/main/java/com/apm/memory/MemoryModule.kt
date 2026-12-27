package com.apm.memory

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.apm.core.Apm
import com.apm.core.ApmContext
import com.apm.core.ApmModule
import com.apm.model.ApmEvent
import com.apm.memory.leak.LeakCheckQueue
import com.apm.memory.leak.ActivityLeakDetector
import com.apm.memory.leak.FragmentLeakDetector
import com.apm.memory.leak.ViewModelLeakDetector
import com.apm.memory.nativeheap.NativeHeapMonitor
import com.apm.memory.oom.HprofDumper
import com.apm.memory.oom.OomMonitor
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 内存监控模块。
 * 实现 [ApmModule]，提供 Java Heap 采样、泄漏检测、OOM 预警、Native 监控等能力。
 *
 * 注册方式：
 * ```kotlin
 * Apm.register(MemoryModule(MemoryConfig()))
 * ```
 */
class MemoryModule(private val config: MemoryConfig = MemoryConfig()) : ApmModule, Application.ActivityLifecycleCallbacks, DefaultLifecycleObserver {

    override val name: String = MODULE_NAME

    // --- 核心组件 ---
    /** APM 上下文，在 onInitialize 时注入。 */
    private lateinit var apmContext: ApmContext
    /** 内存指标采集器。 */
    private lateinit var sampler: MemorySampler
    /** 事件上报器。 */
    private lateinit var reporter: MemoryReporter
    /** 定时采样调度器；按会话在 onStart 创建并在 onStop 释放，支持直接 onStop/onStart 重启。 */
    @Volatile
    private var scheduler: MemorySampleScheduler? = null

    // --- 状态 ---
    /** 当前场景标签（如 Activity 类名）；主线程写入、采样线程读取，volatile 保证可见性。 */
    @Volatile
    private var currentScene: String = DEFAULT_SCENE
    /** 是否前台；主线程写入、采样线程读取，volatile 保证可见性。 */
    @Volatile
    private var foreground: Boolean = true
    /** 模块是否已启动；生命周期回调与 stop 可能在不同线程，volatile 保证可见性。 */
    @Volatile
    private var started: Boolean = false
    /** 当前设备是否命中采样（由 sampleRate 决定）。 */
    private var samplingEnabled: Boolean = true

    // --- 泄漏检测 ---
    /** One bounded background queue shared by all lifecycle leak detectors in this session. */
    private var leakChecks: LeakCheckQueue? = null
    /** Activity 泄漏检测器。 */
    private var activityLeakDetector: ActivityLeakDetector? = null
    /** ViewModel 泄漏检测器。 */
    @Volatile
    private var viewModelLeakDetector: ViewModelLeakDetector? = null
    /** 每个 Activity 对应的 Fragment 泄漏检测器。线程安全 Map。 */
    private val fragmentLeakDetectors = ConcurrentHashMap<Activity, FragmentLeakDetector>()

    // --- OOM ---
    /** OOM 预警监控器。 */
    @Volatile
    private var oomMonitor: OomMonitor? = null
    /** Hprof 文件 dump 器。 */
    private var hprofDumper: HprofDumper? = null

    // --- Native ---
    /** Native Heap 监控器。 */
    @Volatile
    private var nativeHeapMonitor: NativeHeapMonitor? = null

    /** 系统内存回调：onTrimMemory / onLowMemory。回调来自主线程，采样一律转交采样线程。 */
    private val trimCallbacks = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        /** 系统低内存回调，触发一次即时采样。 */
        override fun onLowMemory() {
            captureInBackground(REASON_LOW_MEMORY)
        }

        /** onTrimMemory 回调，高危级别触发即时采样。 */
        override fun onTrimMemory(level: Int) {
            if (!config.enableTrimCallbacks) {
                return
            }
            // 仅响应高危级别
            if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            ) {
                captureInBackground("$REASON_TRIM_MEMORY_PREFIX$level")
            }
        }
    }

    /**
     * 把系统内存回调触发的采样转交采样线程。
     * PSS/proc 采集耗时 5~20ms，在低内存时的主线程同步执行会直接加重卡顿。
     */
    private fun captureInBackground(reason: String) {
        scheduler?.captureNow { captureOnce(reason) }
    }

    /** Dispatches ProcessLifecycleOwner mutations to the main thread to avoid LifecycleRegistry ISE. */
    private fun runOnMainThread(errorTag: String, action: () -> Unit) {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper == null || Looper.myLooper() === mainLooper) {
            action()
        } else {
            Handler(mainLooper).post {
                try {
                    action()
                } catch (error: Exception) {
                    Apm.recordInternalError(errorTag, error)
                }
            }
        }
    }

    /**
     * 模块初始化。创建核心组件，决定设备采样。
     */
    override fun onInitialize(context: ApmContext) {
        apmContext = context
        sampler = MemorySampler(context.application)
        reporter = MemoryReporter(config)
        // Random.nextFloat() 落在 [0.0f, 1.0f)，必须严格小于 sampleRate，避免 sampleRate=0f 时意外命中。
        samplingEnabled = config.sampleRate > 0f && Random.nextFloat() < config.sampleRate
    }

    /**
     * 启动模块。注册生命周期回调，启动各子功能。
     */
    @Synchronized
    override fun onStart() {
        if (started || !samplingEnabled) {
            return
        }
        started = true

        // 注册生命周期回调；ProcessLifecycleOwner 强制主线程调用，后台触发（AutoThrottle/远控）时切回主线程。
        apmContext.application.registerActivityLifecycleCallbacks(this)
        apmContext.application.registerComponentCallbacks(trimCallbacks)
        runOnMainThread(ERROR_UNREGISTER_PROCESS_LIFECYCLE) {
            synchronized(this@MemoryModule) {
                if (started) {
                    ProcessLifecycleOwner.get().lifecycle.addObserver(this@MemoryModule)
                }
            }
        }

        // 启动定时采样（按会话新建调度器，确保 onStop 后直接 onStart 可恢复）
        val activeScheduler = MemorySampleScheduler {
            captureOnce(REASON_PERIODIC)
        }
        scheduler = activeScheduler
        activeScheduler.start(config.foregroundIntervalMs)

        // Activity/Fragment lifecycle bursts share one delayed GC request and one watch budget.
        if (config.enableActivityLeak || config.enableFragmentLeak) {
            leakChecks = LeakCheckQueue(config.leakCheckDelayMs)
        }
        // Activity 泄漏检测
        if (config.enableActivityLeak) {
            activityLeakDetector = ActivityLeakDetector(
                checkDelayMs = config.leakCheckDelayMs,
                checkQueue = leakChecks,
                onLeakFound = { reporter.onLeakFound(it) }
            )
            apmContext.application.registerActivityLifecycleCallbacks(activityLeakDetector)
        }

        // ViewModel 泄漏检测
        if (config.enableViewModelLeak) {
            viewModelLeakDetector = ViewModelLeakDetector()
        }

        // OOM 预警 + Hprof Dump
        if (config.enableOomMonitor) {
            if (config.enableHprofDump) {
                val dumpContext = apmContext
                hprofDumper = HprofDumper(
                    dumpContext.application, config, dumpContext.logger,
                    guardedReport = { report, guard ->
                        dumpContext.emitInSession(ApmEvent(
                            module = MODULE_NAME, name = report.name, kind = report.kind,
                            severity = report.severity, priority = report.priority,
                            scene = report.scene, foreground = report.foreground, fields = report.fields
                        ), critical = false, handoffGuard = guard)
                    }
                )
                hprofDumper?.init()
                hprofDumper?.cleanupOldFiles()
            }
            oomMonitor = OomMonitor(config, hprofDumper)
        }

        // Native Heap 监控
        if (config.enableNativeMonitor) {
            nativeHeapMonitor = NativeHeapMonitor()
            nativeHeapMonitor?.enable()
        }

        apmContext.logger.d("Memory module started")
    }

    /**
     * 停止模块。释放所有资源。
     */
    @Synchronized
    override fun onStop() {
        if (!started) {
            return
        }
        started = false

        // 注销生命周期回调：逐项隔离，任一失败不跳过其余清理，也不向宿主抛出。
        unregisterSafely(ERROR_UNREGISTER_LEAK_DETECTOR) {
            activityLeakDetector?.let {
                apmContext.application.unregisterActivityLifecycleCallbacks(it)
            }
        }
        unregisterSafely(ERROR_UNREGISTER_LIFECYCLE) {
            apmContext.application.unregisterActivityLifecycleCallbacks(this)
        }
        unregisterSafely(ERROR_UNREGISTER_TRIM) {
            apmContext.application.unregisterComponentCallbacks(trimCallbacks)
        }
        unregisterSafely(ERROR_UNREGISTER_PROCESS_LIFECYCLE) {
            runOnMainThread(ERROR_UNREGISTER_PROCESS_LIFECYCLE) {
                ProcessLifecycleOwner.get().lifecycle.removeObserver(this@MemoryModule)
            }
        }

        // 释放泄漏检测器
        activityLeakDetector?.shutdown()
        activityLeakDetector = null
        viewModelLeakDetector = null

        // 注销 Fragment 泄漏检测器
        fragmentLeakDetectors.forEach { (activity, detector) ->
            if (activity is FragmentActivity) {
                runCatching { detector.unregister(activity.supportFragmentManager) }
            }
        }
        fragmentLeakDetectors.clear()
        leakChecks?.shutdown()
        leakChecks = null

        // 释放 OOM/Dump 资源
        hprofDumper?.shutdown()
        hprofDumper = null
        oomMonitor = null

        // 释放 Native 监控
        nativeHeapMonitor?.disable()
        nativeHeapMonitor = null

        scheduler?.stop()
        scheduler = null
    }

    // --- ProcessLifecycleObserver: 前后台切换 ---

    /** 进入前台：切换到前台采样间隔。 */
    @Synchronized
    override fun onStart(owner: LifecycleOwner) {
        // stop() 可能在其他线程先行关闭调度器；已停止的会话不再重调度。
        if (!started) return
        foreground = true
        scheduler?.reschedule(config.foregroundIntervalMs)
    }

    /** 进入后台：切换到后台采样间隔（降低频率）。 */
    @Synchronized
    override fun onStop(owner: LifecycleOwner) {
        if (!started) return
        foreground = false
        scheduler?.reschedule(config.backgroundIntervalMs)
    }

    /** 隔离单项注销失败，保证其余清理继续执行。 */
    private fun unregisterSafely(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            Apm.recordInternalError(tag, error)
        }
    }

    /**
     * 执行一次即时采样。
     * 可手动调用，也可由调度器/TrimMemory 触发。
     *
     * @param reason 采样原因标识
     */
    fun captureOnce(reason: String = REASON_MANUAL) {
        if (!started || !samplingEnabled || !Apm.isInitialized()) {
            return
        }
        val snapshot = sampler.buildSnapshot(currentScene, foreground)
        reporter.onSnapshot(snapshot, reason)
        // OOM 检查独立于上报逻辑，始终执行；使用局部变量快照防止并发 onStop 置空竞态。
        oomMonitor?.check(snapshot)
        nativeHeapMonitor?.reportStats(currentScene)
    }

    // --- ActivityLifecycleCallbacks ---

    /** Activity 创建时注册 Fragment 泄漏检测器。 */
    @Synchronized
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (started && config.enableFragmentLeak && activity is FragmentActivity) {
            val detector = FragmentLeakDetector(activity, checkQueue = leakChecks) { result ->
                reporter.onLeakFound(result)
            }
            detector.register(activity.supportFragmentManager)
            fragmentLeakDetectors[activity] = detector
        }
    }

    override fun onActivityStarted(activity: Activity) = Unit

    /** Activity onResume 时更新当前场景。 */
    override fun onActivityResumed(activity: Activity) {
        currentScene = activity.javaClass.simpleName
    }

    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    /** Activity 销毁时清理关联的 Fragment 泄漏检测器；ViewModel 检查由宿主显式调用 [checkViewModel]。 */
    @Synchronized
    override fun onActivityDestroyed(activity: Activity) {
        // 清理该 Activity 的 Fragment 泄漏检测器
        fragmentLeakDetectors.remove(activity)?.let { detector ->
            if (activity is FragmentActivity) {
                runCatching { detector.unregister(activity.supportFragmentManager) }
            }
        }
    }

    /**
     * Checks a ViewModel supplied by the host without relying on restricted
     * ViewModelStore enumeration APIs.
     *
     * @param viewModel ViewModel instance to inspect
     */
    fun checkViewModel(viewModel: androidx.lifecycle.ViewModel) {
        if (!started || !config.enableViewModelLeak) {
            return
        }
        viewModelLeakDetector?.checkViewModel(viewModel)?.let(reporter::onLeakFound)
    }

    companion object {
        /** 模块名。 */
        private const val MODULE_NAME = "memory"
        /** 默认场景标签。 */
        private const val DEFAULT_SCENE = "unknown"
        /** 采样原因：定时周期采样。 */
        private const val REASON_PERIODIC = "periodic"
        /** 采样原因：手动触发。 */
        private const val REASON_MANUAL = "manual"
        /** 采样原因：系统低内存回调。 */
        private const val REASON_LOW_MEMORY = "low_memory"
        /** 采样原因：TrimMemory 回调前缀。 */
        private const val REASON_TRIM_MEMORY_PREFIX = "trim_memory_"
        /** 注销失败诊断标签：Activity 泄漏检测器。 */
        private const val ERROR_UNREGISTER_LEAK_DETECTOR = "memory_unregister_leak_detector"
        /** 注销失败诊断标签：Activity 生命周期回调。 */
        private const val ERROR_UNREGISTER_LIFECYCLE = "memory_unregister_lifecycle"
        /** 注销失败诊断标签：TrimMemory 回调。 */
        private const val ERROR_UNREGISTER_TRIM = "memory_unregister_trim"
        /** 注销失败诊断标签：进程生命周期观察者。 */
        private const val ERROR_UNREGISTER_PROCESS_LIFECYCLE = "memory_unregister_process_lifecycle"
    }
}
