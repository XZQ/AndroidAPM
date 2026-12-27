package com.apm.core.throttle

import com.apm.model.ApmEvent
import com.apm.model.ApmSeverity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resolves verified dynamic sampling and rate-limit policy for one event.
 *
 * Keys use global, module, then event specificity. Every read keeps the previous resolved value as
 * its default, so absent overrides preserve the application-bundled configuration.
 */
internal class DynamicEventPolicy(
    /** Provider whose signed snapshot is exposed through typed getters. */
    private val provider: DynamicConfigProvider,
    /** Recoverable provider failure sink. */
    private val onError: (Exception) -> Unit
) {

    /**
     * Bounded two-level memo (module → name → six precomputed keys). Eliminates per-event
     * StringBuilder/String cache-key allocation and any separator-collision edge case on cache hits.
     */
    private val eventKeysByModule = ConcurrentHashMap<String, ConcurrentHashMap<String, EventPolicyKeys>>()

    /** Total cached (module, name) entries across all module buckets. */
    private val cachedKeyCount = AtomicInteger(0)

    /** Returns whether one event is retained by deterministic event-id sampling. */
    fun shouldSample(event: ApmEvent): Boolean {
        if (event.severity == ApmSeverity.ERROR || event.severity == ApmSeverity.FATAL) {
            return true
        }
        // Default NOOP provider always returns FULL_BASIS_POINTS; skip key-cache lookup and 3 calls.
        if (provider === DynamicConfigProvider.NOOP) {
            return true
        }
        val keys = keysFor(event.module, event.name)
        val global = readLong(KEY_DEFAULT_SAMPLE_BASIS_POINTS, FULL_BASIS_POINTS)
        val module = readLong(keys.moduleSamplingKey, global)
        val eventSpecific = readLong(keys.eventSamplingKey, module)
            .coerceIn(0L, FULL_BASIS_POINTS)
        if (eventSpecific == FULL_BASIS_POINTS) {
            return true
        }
        if (eventSpecific == 0L) {
            return false
        }
        val bucket = (event.eventId.hashCode() and POSITIVE_HASH_MASK) % FULL_BASIS_POINTS.toInt()
        return bucket < eventSpecific
    }

    /** Resolves bounded rate-limit capacity and window for one event bucket. */
    fun rateLimitFor(
        event: ApmEvent,
        defaultEventsPerWindow: Int,
        defaultWindowMs: Long
    ): DynamicRateLimit {
        // Default NOOP provider always echoes bundled defaults; skip key-cache lookup and 6 calls.
        if (provider === DynamicConfigProvider.NOOP) {
            return DynamicRateLimit(
                eventsPerWindow = defaultEventsPerWindow.toLong().coerceIn(0L, MAX_EVENTS_PER_WINDOW).toInt(),
                windowMs = defaultWindowMs.coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS)
            )
        }
        val keys = keysFor(event.module, event.name)
        val globalCapacity = readLong(
            KEY_DEFAULT_EVENTS_PER_WINDOW,
            defaultEventsPerWindow.toLong()
        )
        val moduleCapacity = readLong(keys.moduleCapacityKey, globalCapacity)
        val eventCapacity = readLong(keys.eventCapacityKey, moduleCapacity)
            .coerceIn(0L, MAX_EVENTS_PER_WINDOW).toInt()

        val globalWindow = readLong(KEY_DEFAULT_WINDOW_MS, defaultWindowMs)
        val moduleWindow = readLong(keys.moduleWindowKey, globalWindow)
        val eventWindow = readLong(keys.eventWindowKey, moduleWindow)
            .coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS)
        return DynamicRateLimit(eventCapacity, eventWindow)
    }

    /** Reads one long while keeping a custom provider failure outside the host event path. */
    private fun readLong(key: String, defaultValue: Long): Long {
        return try {
            provider.getLongValue(key, defaultValue)
        } catch (error: Exception) {
            onError(error)
            defaultValue
        }
    }

    /** Returns the cached interpolated key set for one (module, name) stream. */
    private fun keysFor(module: String, name: String): EventPolicyKeys {
        eventKeysByModule[module]?.get(name)?.let { return it }
        val computed = EventPolicyKeys(
            moduleSamplingKey = "apm.sampling.$module.basis_points",
            eventSamplingKey = "apm.sampling.$module.$name.basis_points",
            moduleCapacityKey = "apm.rate_limit.$module.events_per_window",
            eventCapacityKey = "apm.rate_limit.$module.$name.events_per_window",
            moduleWindowKey = "apm.rate_limit.$module.window_ms",
            eventWindowKey = "apm.rate_limit.$module.$name.window_ms"
        )
        // Cache only while below the capacity bound; decisions stay correct either way.
        if (module.length <= MAX_CACHED_IDENTIFIER_CHARS &&
            name.length <= MAX_CACHED_IDENTIFIER_CHARS &&
            cachedKeyCount.get() < MAX_CACHED_EVENT_KEYS
        ) {
            val moduleMap = eventKeysByModule[module] ?: run {
                if (eventKeysByModule.size >= MAX_CACHED_MODULES) {
                    return computed
                }
                eventKeysByModule.computeIfAbsent(module) { ConcurrentHashMap() }
            }
            if (cachedKeyCount.get() < MAX_CACHED_EVENT_KEYS &&
                moduleMap.putIfAbsent(name, computed) == null
            ) {
                cachedKeyCount.incrementAndGet()
            }
        }
        return computed
    }

    companion object {
        /** Default event sampling key in ten-thousandths. */
        private const val KEY_DEFAULT_SAMPLE_BASIS_POINTS =
            "apm.sampling.default_basis_points"

        /** Default rate-limit capacity key. */
        private const val KEY_DEFAULT_EVENTS_PER_WINDOW =
            "apm.rate_limit.default_events_per_window"

        /** Default rate-limit window key. */
        private const val KEY_DEFAULT_WINDOW_MS = "apm.rate_limit.default_window_ms"

        /** Sampling denominator. */
        private const val FULL_BASIS_POINTS = 10_000L

        /** Removes the signed bit from a stable JVM string hash. */
        private const val POSITIVE_HASH_MASK = 0x7FFFFFFF

        /** Dynamic rate-limit bounds prevent signed config from creating extreme local state. */
        private const val MAX_EVENTS_PER_WINDOW = 1_000_000L
        private const val MIN_WINDOW_MS = 1_000L
        private const val MAX_WINDOW_MS = 24L * 60L * 60L * 1_000L

        /** Upper bound for the interpolated-key cache; mirrors the RateLimiter bucket bound. */
        private const val MAX_CACHED_EVENT_KEYS = 256

        /** Upper bound on distinct cached module buckets to cap outer-map memory. */
        private const val MAX_CACHED_MODULES = 64

        /** Prevents one cached stream from retaining oversized host-controlled identifiers. */
        private const val MAX_CACHED_IDENTIFIER_CHARS = 128
    }
}

/** Precomputed interpolated dynamic-config keys for one (module, name) event stream. */
private data class EventPolicyKeys(
    /** Module-level sampling override key. */
    val moduleSamplingKey: String,
    /** Event-level sampling override key. */
    val eventSamplingKey: String,
    /** Module-level rate-limit capacity key. */
    val moduleCapacityKey: String,
    /** Event-level rate-limit capacity key. */
    val eventCapacityKey: String,
    /** Module-level rate-limit window key. */
    val moduleWindowKey: String,
    /** Event-level rate-limit window key. */
    val eventWindowKey: String
)

/** One bounded dynamic token-bucket policy. */
internal data class DynamicRateLimit(
    /** Tokens restored at each window boundary. */
    val eventsPerWindow: Int,
    /** Fixed refill window in milliseconds. */
    val windowMs: Long
)
