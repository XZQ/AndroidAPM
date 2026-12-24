package com.apm.battery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.apm.core.Apm
import com.apm.core.ApmClock
import com.apm.core.ApmContext
import com.apm.core.ApmExecutors
import com.apm.core.ApmModule
import com.apm.core.diagnostics.HostIntegrationPoint
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import com.apm.model.ApmPriority
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 电量监控模块。
 * 监控电量消耗异常：WakeLock 持有时间过长、GPS 持续使用、电量快速下降等。
 *
 * 监控策略：
 * 1. 注册电量变化广播，跟踪电量下降速度
 * 2. 通过宿主回调跟踪活跃 WakeLock 的持有时长
 * 3. 通过宿主回调检测 GPS/Alarm 等高耗电硬件的持续使用
 * 4. 后台采样 /proc/self/stat，检测持续高 CPU 占用
 */
class BatteryModule(private val config: BatteryConfig = BatteryConfig()) : ApmModule {

    override val name: String = MODULE_NAME

    /** APM 上下文引用。 */
    private var apmContext: ApmContext? = null
    /** 是否已启动。 */
    @Volatile
    private var started = false

    // --- 电量跟踪 ---
    /** 上一次记录的电量百分比。 */
    private var lastBatteryLevel: Int = -1
    /** 上一次记录电量的时间。 */
    private var lastBatteryTime: Long = 0L

    // --- WakeLock 跟踪 ---
    /** 活跃的 WakeLock 记录：tag → acquire 时间。 */
    private val activeWakeLocks = ConcurrentHashMap<String, Long>()

    /** Active GPS sessions mapped from caller tag to start time. */
    private val activeGpsSessions = ConcurrentHashMap<String, Long>()

    /** Alarm scheduling timestamps retained for one detection window. */
    private val alarmTimestamps = ConcurrentLinkedQueue<Long>()

    /** Optional process CPU sampler. */
    private var cpuJiffiesSampler: CpuJiffiesSampler? = null

    /** 后台周期检测执行器，避免在主线程读取 /proc/self/stat。 */
    private var checkScheduler: ScheduledExecutorService? = null

    /**
     * 实际生效的检测间隔（毫秒）：与调度周期使用同一钳制值，
     * 保证 alarm 洪泛检测窗口和上报字段与真实检测节奏一致。
     */
    private val effectiveCheckIntervalMs: Long =
        config.checkIntervalMs.coerceAtLeast(MIN_CHECK_INTERVAL_MS)

    /** 执行一轮周期检测，隔离可恢复异常以防调度线程静默取消。 */
    private fun runPeriodicCheck() {
        if (!started) {
            return
        }
        try {
            checkWakeLocks()
            checkGpsSessions()
            cpuJiffiesSampler?.sample()
        } catch (error: RuntimeException) {
            Apm.recordInternalError(ERROR_TAG_CHECK_LOOP, error)
        }
    }

    /** 电量变化广播接收器（惰性创建，使模块可在纯 JVM 测试中直接实例化）。 */
    private val batteryReceiver by lazy {
        object : BroadcastReceiver() {
            /** 接收系统粘性电量广播并换算百分比。 */
            override fun onReceive(context: Context, intent: Intent) {
                if (!started) {
                    return
                }
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) {
                        val percent = level * PERCENT_MULTIPLIER / scale
                        onBatteryLevelChanged(percent)
                    }
                }
            }
        }
    }

    override fun onInitialize(context: ApmContext) {
        apmContext = context
    }

    /** 注册电量广播和定时检测。 */
    @Synchronized
    override fun onStart() {
        if (started || !config.enableBatteryMonitor) {
            return
        }
        started = true
        // 注册电量变化广播
        apmContext?.application?.registerReceiver(batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (config.enableCpuMonitor) {
            cpuJiffiesSampler = CpuJiffiesSampler(config).apply {
                onCpuHigh = { cpuPercent, durationSec ->
                    Apm.emit(
                        module = MODULE_NAME,
                        name = EVENT_CPU_HIGH,
                        kind = ApmEventKind.ALERT,
                        severity = ApmSeverity.WARN,
                        priority = ApmPriority.LOW,
                        fields = mapOf(
                            FIELD_CPU_PERCENT to cpuPercent,
                            FIELD_DURATION_SECONDS to durationSec,
                            FIELD_THRESHOLD to config.cpuThresholdPercent
                        )
                    )
                }
            }
        }
        // 在后台单线程执行器上周期采样，杜绝主线程 /proc I/O；间隔与检测窗口共用同一钳制值
        checkScheduler = ApmExecutors.newSingleThreadScheduledExecutor(CHECK_THREAD_NAME).apply {
            // 首次基线读取同样放在后台：start() 会同步读 /proc/self/stat，不能落在 init 线程上。
            execute { cpuJiffiesSampler?.start() }
            scheduleWithFixedDelay(
                ::runPeriodicCheck, effectiveCheckIntervalMs, effectiveCheckIntervalMs, TimeUnit.MILLISECONDS
            )
        }
        apmContext?.setHostIntegrationModuleActive(
            HostIntegrationPoint.BATTERY,
            config.enableWakeLockHook || config.enableGpsMonitor || config.enableAlarmMonitor
        )
        apmContext?.logger?.d("Battery module started")
    }

    /** 注销广播和定时检测。 */
    @Synchronized
    override fun onStop() {
        if (!started) {
            return
        }
        started = false
        apmContext?.setHostIntegrationModuleActive(HostIntegrationPoint.BATTERY, false)
        checkScheduler?.shutdownNow()
        checkScheduler = null
        cpuJiffiesSampler?.stop()
        cpuJiffiesSampler = null
        activeWakeLocks.clear()
        activeGpsSessions.clear()
        alarmTimestamps.clear()
        // A later restart must establish a fresh battery drain baseline.
        lastBatteryLevel = -1
        lastBatteryTime = 0L
        try {
            apmContext?.application?.unregisterReceiver(batteryReceiver)
        } catch (error: Exception) {
            // 未注册即注销会抛 IllegalArgumentException；降级但必须可观测，不能静默吞掉。
            Apm.recordInternalError(ERROR_TAG_RECEIVER_UNREGISTER, error)
        }
    }

    /**
     * 记录 WakeLock 获取。
     * 由外部（如代理 PowerManager）调用。
     */
    fun onWakeLockAcquired(tag: String) {
        if (!started || !config.enableWakeLockHook) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.BATTERY)
        activeWakeLocks[tag] = ApmClock.monotonicTimeMillis()
    }

    /**
     * 记录 WakeLock 释放。
     * 检查持有时长是否超过阈值。
     */
    fun onWakeLockReleased(tag: String) {
        if (!started || !config.enableWakeLockHook) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.BATTERY)
        val acquireTime = activeWakeLocks.remove(tag) ?: return
        val duration = ApmClock.elapsedMillisSince(acquireTime)
        if (duration >= config.wakeLockThresholdMs) {
            Apm.emit(
                module = MODULE_NAME,
                name = EVENT_WAKELOCK_HELD,
                kind = ApmEventKind.ALERT,
                severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
                fields = mapOf(
                    FIELD_WAKELOCK_TAG to tag,
                    FIELD_DURATION_MS to duration,
                    FIELD_THRESHOLD to config.wakeLockThresholdMs
                )
            )
        }
    }

    /**
     * Records the beginning of an application-owned GPS session.
     *
     * @param tag stable location request identifier
     */
    fun onGpsStarted(tag: String) {
        if (!started || !config.enableGpsMonitor) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.BATTERY)
        activeGpsSessions[tag] = ApmClock.monotonicTimeMillis()
    }

    /**
     * Records the end of an application-owned GPS session.
     *
     * @param tag stable location request identifier
     */
    fun onGpsStopped(tag: String) {
        if (!started || !config.enableGpsMonitor) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.BATTERY)
        val startedAt = activeGpsSessions.remove(tag) ?: return
        val duration = ApmClock.elapsedMillisSince(startedAt)
        if (duration >= config.gpsThresholdMs) {
            emitGpsUsage(tag, duration, EVENT_GPS_USED_TOO_LONG)
        }
    }

    /**
     * Records one application alarm schedule operation.
     *
     * Call this from the application's AlarmManager wrapper. A flood event is
     * emitted when the configured count is reached within one check interval.
     */
    fun onAlarmScheduled() {
        if (!started || !config.enableAlarmMonitor || config.alarmFloodThreshold <= 0) {
            return
        }
        apmContext?.recordHostIntegrationObservation(HostIntegrationPoint.BATTERY)
        val now = ApmClock.monotonicTimeMillis()
        alarmTimestamps += now
        removeExpiredAlarms(now)
        if (alarmTimestamps.size >= config.alarmFloodThreshold) {
            Apm.emit(
                module = MODULE_NAME,
                name = EVENT_ALARM_FLOOD,
                kind = ApmEventKind.ALERT,
                severity = ApmSeverity.WARN,
                priority = ApmPriority.LOW,
                fields = mapOf(
                    FIELD_ALARM_COUNT to alarmTimestamps.size,
                    FIELD_DURATION_MS to effectiveCheckIntervalMs,
                    FIELD_THRESHOLD to config.alarmFloodThreshold
                )
            )
            alarmTimestamps.clear()
        }
    }

    /**
     * 电量变化回调。
     * 跟踪电量下降速度，并在充电回升时自动抬高放电基线。
     */
    internal fun onBatteryLevelChanged(
        percent: Int,
        onDrain: ((drop: Int, durationMs: Long, currentLevel: Int) -> Unit)? = null
    ) {
        if (percent < 0) {
            return
        }
        if (lastBatteryLevel < 0 || percent > lastBatteryLevel) {
            // 首次记录或充电回升时刷新放电基线，确保拔电后的下降幅度从峰值起算
            lastBatteryLevel = percent
            lastBatteryTime = ApmClock.monotonicTimeMillis()
            return
        }

        val drop = lastBatteryLevel - percent
        if (drop >= config.batteryDrainPercent) {
            val duration = ApmClock.elapsedMillisSince(lastBatteryTime)
            if (onDrain != null) {
                onDrain(drop, duration, percent)
            } else {
                Apm.emit(
                    module = MODULE_NAME,
                    name = EVENT_BATTERY_DRAIN,
                    kind = ApmEventKind.ALERT,
                    severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
                    fields = mapOf(
                        FIELD_DROP_PERCENT to drop,
                        FIELD_DURATION_MS to duration,
                        FIELD_CURRENT_LEVEL to percent
                    )
                )
            }
            // 重置基准
            lastBatteryLevel = percent
            lastBatteryTime = ApmClock.monotonicTimeMillis()
        }
    }

    /** 检查长时间持有的 WakeLock。 */
    private fun checkWakeLocks() {
        if (!config.enableWakeLockHook) {
            return
        }
        val now = ApmClock.monotonicTimeMillis()
        for ((tag, acquireTime) in activeWakeLocks) {
            val duration = now - acquireTime
            if (duration >= config.wakeLockThresholdMs) {
                Apm.emit(
                    module = MODULE_NAME,
                    name = EVENT_WAKELOCK_STILL_HELD,
                    kind = ApmEventKind.ALERT,
                    severity = ApmSeverity.WARN, priority = ApmPriority.LOW,
                    fields = mapOf(
                        FIELD_WAKELOCK_TAG to tag,
                        FIELD_DURATION_MS to duration
                    )
                )
            }
        }
    }

    /** Checks application-reported GPS sessions that are still active. */
    private fun checkGpsSessions() {
        if (!config.enableGpsMonitor) {
            return
        }
        val now = ApmClock.monotonicTimeMillis()
        for ((tag, startedAt) in activeGpsSessions) {
            val duration = now - startedAt
            if (duration >= config.gpsThresholdMs) {
                emitGpsUsage(tag, duration, EVENT_GPS_STILL_ACTIVE)
            }
        }
    }

    /**
     * Emits a GPS duration event.
     *
     * @param tag caller-defined session tag
     * @param durationMs session duration
     * @param eventName event type
     */
    private fun emitGpsUsage(tag: String, durationMs: Long, eventName: String) {
        Apm.emit(
            module = MODULE_NAME,
            name = eventName,
            kind = ApmEventKind.ALERT,
            severity = ApmSeverity.WARN,
            priority = ApmPriority.LOW,
            fields = mapOf(
                FIELD_GPS_TAG to tag,
                FIELD_DURATION_MS to durationMs,
                FIELD_THRESHOLD to config.gpsThresholdMs
            )
        )
    }

    /**
     * Removes alarm timestamps outside the current detection window.
     *
     * @param now current monotonic time
     */
    private fun removeExpiredAlarms(now: Long) {
        // 窗口与实际调度周期一致：配置低于最小间隔时按钳制后的窗口保留时间戳，避免洪泛漏报
        val cutoff = now - effectiveCheckIntervalMs
        while (alarmTimestamps.peek()?.let { it < cutoff } == true) {
            alarmTimestamps.poll()
        }
    }

    companion object {
        /** 电量百分比换算乘数。 */
        private const val PERCENT_MULTIPLIER = 100
        /** 后台周期检查线程名。 */
        private const val CHECK_THREAD_NAME = "apm-battery-check"
        /** 最小周期检查间隔（毫秒），防止非正配置触发调度异常。 */
        private const val MIN_CHECK_INTERVAL_MS = 1_000L
        /** 模块名。 */
        private const val MODULE_NAME = "battery"
        /** WakeLock 持有告警事件。 */
        private const val EVENT_WAKELOCK_HELD = "wakelock_held_too_long"
        /** WakeLock 仍在持有告警事件。 */
        private const val EVENT_WAKELOCK_STILL_HELD = "wakelock_still_held"
        /** 电量快速下降事件。 */
        private const val EVENT_BATTERY_DRAIN = "battery_drain"
        /** GPS session completed above the configured threshold. */
        private const val EVENT_GPS_USED_TOO_LONG = "gps_used_too_long"
        /** GPS session remains active above the configured threshold. */
        private const val EVENT_GPS_STILL_ACTIVE = "gps_still_active"
        /** Too many alarms were scheduled in one detection window. */
        private const val EVENT_ALARM_FLOOD = "alarm_schedule_flood"
        /** Sustained high process CPU event. */
        private const val EVENT_CPU_HIGH = "cpu_high_usage"
        /** 字段：WakeLock 标签。 */
        private const val FIELD_WAKELOCK_TAG = "wakeLockTag"
        /** Field: caller-defined GPS session tag. */
        private const val FIELD_GPS_TAG = "gpsTag"
        /** Field: number of alarms in the current window. */
        private const val FIELD_ALARM_COUNT = "alarmCount"
        /** 字段：耗时。 */
        private const val FIELD_DURATION_MS = "durationMs"
        /** 字段：阈值。 */
        private const val FIELD_THRESHOLD = "threshold"
        /** 字段：下降百分比。 */
        private const val FIELD_DROP_PERCENT = "dropPercent"
        /** 字段：当前电量。 */
        private const val FIELD_CURRENT_LEVEL = "currentLevel"
        /** Field: process CPU ratio. */
        private const val FIELD_CPU_PERCENT = "cpuPercent"
        /** Field: sustained duration in seconds. */
        private const val FIELD_DURATION_SECONDS = "durationSec"
        /** 自监控 tag：后台周期检测任务的可恢复异常。 */
        private const val ERROR_TAG_CHECK_LOOP = "battery_check_loop"

        /** 自监控 tag：注销电量广播失败。 */
        private const val ERROR_TAG_RECEIVER_UNREGISTER = "battery_receiver_unregister"
    }
}
