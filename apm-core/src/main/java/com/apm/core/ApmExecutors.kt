package com.apm.core

import android.os.HandlerThread
import android.os.Process
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory

/**
 * SDK 共享线程设施。
 *
 * 统一各组件创建线程的方式：
 * - 线程名带 "apm-" 前缀，便于 systrace/线程 dump 中定位 SDK 线程
 * - 全部为 daemon 线程，绝不阻止宿主进程退出
 * - 后台任务默认使用最低优先级（PRIORITY_BACKGROUND），减少与宿主主流程的 CPU 竞争
 * - 提供两级优先级常量 PRIORITY_BACKGROUND（聚合/IO/上传）与 PRIORITY_MEASUREMENT（采样/信号分析），按任务性质选配
 *
 * 各监控模块与核心组件应优先使用本工具而非裸 new Thread()/Executors。
 */
object ApmExecutors {

    /** SDK 线程名统一前缀。 */
    private const val THREAD_NAME_PREFIX = "apm-"

    /** 后台任务优先级：最低优先级，用于聚合/IO/上传等可延迟工作，避免与宿主主流程争夺 CPU。 */
    const val PRIORITY_BACKGROUND: Int = Thread.MIN_PRIORITY

    /** 测量/采样任务优先级：普通优先级，用于栈采样、ANR 信号分析等时间敏感任务，避免被宿主负载饿死而引入测量抖动。 */
    const val PRIORITY_MEASUREMENT: Int = Thread.NORM_PRIORITY

    /**
     * 创建命名线程工厂。
     *
     * @param name 线程名（无 "apm-" 前缀时自动补齐）
     * @param priority 线程优先级，默认最低优先级
     * @return daemon 线程工厂
     */
    fun threadFactory(name: String, priority: Int = Thread.MIN_PRIORITY): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, normalizeName(name)).apply {
            // daemon + 低优先级：监控线程不阻止退出、不与宿主抢 CPU
            isDaemon = true
            this.priority = priority
        }
    }

    /**
     * 创建单线程串行执行器。
     *
     * @param name 线程名
     * @param priority 线程优先级
     * @return 单线程执行器
     */
    fun newSingleThreadExecutor(
        name: String,
        priority: Int = Thread.MIN_PRIORITY
    ): ExecutorService = Executors.newSingleThreadExecutor(threadFactory(name, priority))

    /**
     * 创建单线程定时执行器。
     *
     * @param name 线程名
     * @param priority 线程优先级
     * @return 单线程定时执行器
     */
    fun newSingleThreadScheduledExecutor(name: String, priority: Int = Thread.MIN_PRIORITY): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(threadFactory(name, priority))

    /**
     * 创建并启动一个命名 daemon 线程。
     *
     * @param name 线程名
     * @param priority 线程优先级
     * @param block 线程体
     * @return 已启动的线程
     */
    fun startThread(name: String, priority: Int = Thread.MIN_PRIORITY, block: Runnable): Thread = Thread(block, normalizeName(name)).apply {
        isDaemon = true
        this.priority = priority
        start()
    }

    /**
     * 创建并启动一个命名 daemon HandlerThread。
     *
     * @param name 线程名
     * @param androidPriority Android OS 线程优先级（`Process.THREAD_PRIORITY_*`）。
     *   注意它与 Java 线程优先级 [PRIORITY_BACKGROUND]/[PRIORITY_MEASUREMENT] 不是同一量纲，
     *   不能互相代入。
     * @return 已启动的 HandlerThread
     */
    fun newHandlerThread(
        name: String,
        androidPriority: Int = Process.THREAD_PRIORITY_DEFAULT
    ): HandlerThread = HandlerThread(normalizeName(name), androidPriority).apply {
        // daemon：与 SDK 线程治理一致，绝不阻止宿主进程/JVM 退出。
        isDaemon = true
        start()
    }

    /**
     * 补齐线程名前缀。
     *
     * @param name 原始线程名
     * @return 带 "apm-" 前缀的线程名
     */
    private fun normalizeName(name: String): String {
        // 已带前缀的名称原样保留
        return if (name.startsWith(THREAD_NAME_PREFIX)) name else THREAD_NAME_PREFIX + name
    }
}
