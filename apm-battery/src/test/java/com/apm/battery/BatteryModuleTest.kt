package com.apm.battery

import org.junit.Assert.*
import org.junit.Test

/**
 * BatteryModule 配置与放电水位基线测试。
 */
class BatteryModuleTest {

    /** 默认配置开启电量监控。 */
    @Test
    fun `default config enables battery monitor`() {
        val config = BatteryConfig()
        assertTrue(config.enableBatteryMonitor)
    }

    /** 默认 WakeLock 告警阈值 60 秒。 */
    @Test
    fun `default wakeLock threshold is 60 seconds`() {
        val config = BatteryConfig()
        assertEquals(60_000L, config.wakeLockThresholdMs)
    }

    /** 默认 GPS 告警阈值 30 秒。 */
    @Test
    fun `default gps threshold is 30 seconds`() {
        val config = BatteryConfig()
        assertEquals(30_000L, config.gpsThresholdMs)
    }

    /** 默认检测间隔 60 秒。 */
    @Test
    fun `default check interval is 60 seconds`() {
        val config = BatteryConfig()
        assertEquals(60_000L, config.checkIntervalMs)
    }

    /** 默认电量下降告警 5%。 */
    @Test
    fun `default battery drain percent is 5`() {
        val config = BatteryConfig()
        assertEquals(5, config.batteryDrainPercent)
    }

    /** 默认开启 WakeLock Hook。 */
    @Test
    fun `default wakeLock hook is enabled`() {
        val config = BatteryConfig()
        assertTrue(config.enableWakeLockHook)
    }

    /** 默认开启后台闹钟监控。 */
    @Test
    fun `default alarm monitor is enabled`() {
        val config = BatteryConfig()
        assertTrue(config.enableAlarmMonitor)
    }

    /** 默认开启 GPS 监控。 */
    @Test
    fun `default gps monitor is enabled`() {
        val config = BatteryConfig()
        assertTrue(config.enableGpsMonitor)
    }

    /** 默认开启 CPU 监控。 */
    @Test
    fun `default cpu monitor is enabled`() {
        val config = BatteryConfig()
        assertTrue(config.enableCpuMonitor)
    }

    /** 默认 CPU 使用率告警阈值 80%。 */
    @Test
    fun `default cpu threshold is 80 percent`() {
        val config = BatteryConfig()
        assertEquals(0.8f, config.cpuThresholdPercent, 0.001f)
    }

    /** 默认 CPU 高使用率持续时长 30 秒。 */
    @Test
    fun `default cpu sustained seconds is 30`() {
        val config = BatteryConfig()
        assertEquals(30L, config.cpuSustainedSeconds)
    }

    /** 默认后台闹钟频率阈值 12 次。 */
    @Test
    fun `default alarm flood threshold is 12`() {
        val config = BatteryConfig()
        assertEquals(12, config.alarmFloodThreshold)
    }

    /** 自定义配置覆盖正确。 */
    @Test
    fun `custom config overrides defaults`() {
        val config = BatteryConfig(
            enableBatteryMonitor = false,
            wakeLockThresholdMs = 120_000L,
            gpsThresholdMs = 60_000L,
            checkIntervalMs = 30_000L,
            batteryDrainPercent = 10,
            enableWakeLockHook = false,
            enableAlarmMonitor = false,
            enableGpsMonitor = false,
            enableCpuMonitor = false,
            cpuThresholdPercent = 0.9f,
            cpuSustainedSeconds = 60L,
            alarmFloodThreshold = 20
        )
        // 验证所有自定义值已生效
        assertFalse(config.enableBatteryMonitor)
        assertEquals(120_000L, config.wakeLockThresholdMs)
        assertEquals(60_000L, config.gpsThresholdMs)
        assertEquals(30_000L, config.checkIntervalMs)
        assertEquals(10, config.batteryDrainPercent)
        assertFalse(config.enableWakeLockHook)
        assertFalse(config.enableAlarmMonitor)
        assertFalse(config.enableGpsMonitor)
        assertFalse(config.enableCpuMonitor)
        assertEquals(0.9f, config.cpuThresholdPercent, 0.001f)
        assertEquals(60L, config.cpuSustainedSeconds)
        assertEquals(20, config.alarmFloodThreshold)
    }

    /** CPU 阈值在合法范围 0~1。 */
    @Test
    fun `cpu threshold is in valid range`() {
        val config = BatteryConfig()
        // CPU 使用率阈值应为 0~1 之间的浮点数
        assertTrue(config.cpuThresholdPercent in 0f..1f)
    }

    /** 电量下降百分比大于 0。 */
    @Test
    fun `battery drain percent is positive`() {
        val config = BatteryConfig()
        // 电量下降百分比应为正整数
        assertTrue(config.batteryDrainPercent > 0)
    }

    /**
     * 回归：配置检测间隔低于最小钳制值时，alarm 洪泛检测窗口须与真实调度周期一致。
     * 旧实现窗口用原始 1ms 配置，连续 schedule 会互相过期导致洪泛漏报。
     */
    @Test
    fun `alarm flood window uses clamped interval when config is below minimum`() {
        val module = BatteryModule(
            BatteryConfig(
                checkIntervalMs = 1L,
                alarmFloodThreshold = ALARM_FLOOD_TEST_THRESHOLD,
                enableCpuMonitor = false
            )
        )
        // 纯 JVM 环境无 Android runtime：反射置位 started，仅验证窗口保留逻辑
        val startedField = BatteryModule::class.java.getDeclaredField("started").apply {
            isAccessible = true
        }
        startedField.setBoolean(module, true)
        val timestampsField = BatteryModule::class.java.getDeclaredField("alarmTimestamps").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val timestamps = timestampsField.get(module) as Collection<Long>

        // 连续快速 schedule：钳制后的 1s 窗口内所有时间戳都应保留，达到阈值即触发洪泛并清空
        repeat(ALARM_FLOOD_TEST_THRESHOLD) { module.onAlarmScheduled() }
        assertTrue(
            "Clamped 1s window must retain rapid alarms until the flood threshold clears them",
            timestamps.isEmpty()
        )

        // 未达阈值的一批不得被 1ms 原始窗口误过期
        repeat(ALARM_FLOOD_TEST_THRESHOLD - 1) { module.onAlarmScheduled() }
        assertEquals(ALARM_FLOOD_TEST_THRESHOLD - 1, timestamps.size)
    }

    /** 充电回升会刷新放电基线，且无效负百分比不会误触电量暴跌告警。 */
    @Test
    fun `charging resets drain baseline and negative battery level is ignored`() {
        val module = BatteryModule(BatteryConfig(batteryDrainPercent = 5, enableCpuMonitor = false))
        val observedDrops = ArrayList<Pair<Int, Int>>()

        // 负值输入不得建立基线或产生伪告警
        module.onBatteryLevelChanged(-1) { drop, _, level -> observedDrops += drop to level }
        // 初始 80% -> 充电升至 95% -> 拔电降至 89%（距峰值下降 6% >= 5%）
        module.onBatteryLevelChanged(80) { drop, _, level -> observedDrops += drop to level }
        module.onBatteryLevelChanged(95) { drop, _, level -> observedDrops += drop to level }
        module.onBatteryLevelChanged(89) { drop, _, level -> observedDrops += drop to level }

        assertEquals(listOf(6 to 89), observedDrops)
    }

    /** Un-released dynamic WakeLock/GPS tags stay bounded at capacity and alert once per session. */
    @Test
    fun `active wakelock and gps sessions stay bounded and alert once per session`() {
        val module = BatteryModule(
            BatteryConfig(
                wakeLockThresholdMs = 0L,
                gpsThresholdMs = 0L,
                enableCpuMonitor = false
            )
        )
        BatteryModule::class.java.getDeclaredField("started").apply { isAccessible = true }.setBoolean(module, true)
        repeat(300) { index ->
            module.onWakeLockAcquired("wl-$index")
            module.onGpsStarted("gps-$index")
        }
        val wakeLocks = BatteryModule::class.java.getDeclaredField("activeWakeLocks")
            .apply { isAccessible = true }.get(module) as Map<*, *>
        val gpsSessions = BatteryModule::class.java.getDeclaredField("activeGpsSessions")
            .apply { isAccessible = true }.get(module) as Map<*, *>
        assertEquals(256, wakeLocks.size)
        assertEquals(256, gpsSessions.size)

        // First periodic check marks every overdue session as alerted so later ticks do not spam.
        val checkWakeLocks = BatteryModule::class.java.getDeclaredMethod("checkWakeLocks").apply { isAccessible = true }
        val checkGps = BatteryModule::class.java.getDeclaredMethod("checkGpsSessions").apply { isAccessible = true }
        checkWakeLocks.invoke(module)
        checkGps.invoke(module)

        val alertedField = wakeLocks.values.first()!!.javaClass.getDeclaredField("alerted").apply { isAccessible = true }
        assertTrue(wakeLocks.values.all { alertedField.getBoolean(it) })
        assertTrue(gpsSessions.values.all { alertedField.getBoolean(it) })

        // Re-acquiring a tag creates a fresh unalerted session.
        module.onWakeLockAcquired("wl-299")
        assertFalse(alertedField.getBoolean(wakeLocks["wl-299"]))
    }

    companion object {
        /** 洪泛窗口回归使用的闹钟次数阈值。 */
        private const val ALARM_FLOOD_TEST_THRESHOLD = 5
    }
}
