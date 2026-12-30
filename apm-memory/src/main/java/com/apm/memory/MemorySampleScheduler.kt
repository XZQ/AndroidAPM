package com.apm.memory

import com.apm.core.Apm
import com.apm.core.ApmExecutors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Runs one periodic sampling tick without cancelling subsequent fixed-delay executions.
 *
 * `scheduleWithFixedDelay` permanently suppresses a periodic task after an uncaught exception,
 * so one recoverable PSS/Debug failure would otherwise stop memory sampling for the session.
 */
internal inline fun runSamplingTick(sample: () -> Unit, onFailure: (Exception) -> Unit) {
    try {
        sample()
    } catch (error: Exception) {
        onFailure(error)
    }
}

/**
 * 内存采样调度器。
 * 使用 [ApmExecutors] 单线程定时执行器（默认最低优先级），按前后台不同间隔周期触发采样。
 *
 * @param sampleAction 每次采样周期触发的回调
 */
internal class MemorySampleScheduler(private val sampleAction: () -> Unit) {
    /** 单线程定时执行器：周期性内存轮询非时间敏感，经 [ApmExecutors] 以最低优先级后台执行。 */
    private val executor: ScheduledExecutorService = ApmExecutors.newSingleThreadScheduledExecutor(THREAD_NAME)

    /** 当前定时任务的 Future，用于取消和重新调度。 */
    private var future: ScheduledFuture<*>? = null

    /**
     * 启动定时采样。
     * @param intervalMs 初始采样间隔（毫秒）
     */
    fun start(intervalMs: Long) {
        reschedule(intervalMs)
    }

    /**
     * 重新调度采样间隔。
     * 取消旧任务，以新间隔提交新任务。
     *
     * @param intervalMs 新的采样间隔（毫秒）
     */
    fun reschedule(intervalMs: Long) {
        // 取消之前的定时任务
        future?.cancel(false)
        future = try {
            executor.scheduleWithFixedDelay(
                { runSamplingTick(sampleAction, ::recordSamplingFailure) },
                INITIAL_DELAY_MS,
                intervalMs,
                TimeUnit.MILLISECONDS
            )
        } catch (_: RejectedExecutionException) {
            // stop() 与宿主生命周期回调可能在不同线程竞态：执行器已关闭时静默放弃重调度，
            // 绝不让 RejectedExecutionException 经 LifecycleRegistry 抛到宿主主线程。
            null
        }
    }

    /**
     * 在采样线程上立即执行一次即时采样。
     * 系统 onTrimMemory/onLowMemory 回调运行在主线程，而 PSS 采集耗时 5~20ms，不能同步执行。
     *
     * @param action 即时采样动作，通常携带本次触发原因
     */
    fun captureNow(action: () -> Unit) {
        try {
            executor.execute { runSamplingTick(action, ::recordSamplingFailure) }
        } catch (_: RejectedExecutionException) {
            // stop() 之后到达的系统回调直接丢弃，绝不让异常经系统回调抛到宿主主线程
        }
    }

    /** Makes one recoverable sampling failure visible without killing the periodic task. */
    private fun recordSamplingFailure(error: Exception) {
        Apm.recordInternalError(ERROR_SAMPLE_TICK, error)
    }

    /** 停止调度器，取消任务并关闭执行器。 */
    fun stop() {
        future?.cancel(false)
        executor.shutdown()
    }

    companion object {
        /** 工作线程名。 */
        private const val THREAD_NAME = "memory-sampler"
        /** 初始延迟：0，启动后立即执行第一次采样。 */
        private const val INITIAL_DELAY_MS = 0L
        /** 自监控 tag：单轮采样失败（周期任务继续存活）。 */
        private const val ERROR_SAMPLE_TICK = "memory_sample_tick"
    }
}
