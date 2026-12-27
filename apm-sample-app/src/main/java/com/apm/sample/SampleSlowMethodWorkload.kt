package com.apm.sample

import android.os.SystemClock
import android.util.Log

/**
 * Isolated slow-method demo workload retained under ASM instrumentation.
 *
 * Keeping this workload outside [MainActivity] allows [SampleApplication] and [MainActivity] to be
 * excluded from `com.apm.slow-method` for uncontaminated zero-SDK device-soak control runs while
 * preserving live build-time ASM instrumentation for the interactive demo button.
 */
internal object SampleSlowMethodWorkload {
    /** Nanoseconds per millisecond conversion factor. */
    private const val NANOS_PER_MILLISECOND = 1_000_000L

    /** Log tag matching the sample application's diagnostic output. */
    private const val LOG_TAG = "ApmSample"

    /**
     * Executes a busy loop above the slow-method threshold so ASM entry/exit probes report it.
     *
     * @param durationMs minimum wall duration to spin on the calling thread
     * @return observed elapsed milliseconds
     */
    fun run(durationMs: Long): Long {
        val startedNs = SystemClock.elapsedRealtimeNanos()
        var blackhole = 0
        while (SystemClock.elapsedRealtimeNanos() - startedNs < durationMs * NANOS_PER_MILLISECOND) {
            blackhole = blackhole xor (blackhole + 1)
        }
        if (blackhole == Int.MIN_VALUE) {
            Log.i(LOG_TAG, "unreachable")
        }
        return (SystemClock.elapsedRealtimeNanos() - startedNs) / NANOS_PER_MILLISECOND
    }
}
