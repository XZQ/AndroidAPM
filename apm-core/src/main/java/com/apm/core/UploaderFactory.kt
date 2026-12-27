package com.apm.core

import com.apm.model.ApmEvent
import com.apm.uploader.ApmUploader
import com.apm.uploader.BatchApmUploader
import com.apm.uploader.HttpApmUploader
import com.apm.uploader.HttpEndpointProvider
import com.apm.uploader.LogcatApmUploader
import com.apm.uploader.RetryPolicy
import com.apm.uploader.RetryingApmUploader
import com.apm.uploader.UploaderLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 上传器工厂。
 * 统一封装默认上传器选择和重试包装逻辑。
 */
internal object UploaderFactory {

    /**
     * 根据配置创建最终 uploader。
     *
     * 选择顺序：
     * 1. 显式传入的自定义 uploader
     * 2. `http(s)` endpoint → [HttpApmUploader]
     * 3. 显式 `logcat://` endpoint → [LogcatApmUploader]
     * 4. 空或未知 endpoint → 安全丢弃，不输出事件 payload
     *
     * @param config APM 全局配置
     * @param durableStore 存储是否支持持久 outbox（决定重试归属）
     * @param logger 核心日志实现，适配为 uploader 内部日志以尊重 debugLogging 开关
     * @return 可直接交给分发器使用的 uploader
     */
    fun create(config: ApmConfig, durableStore: Boolean = false, logger: ApmLogger? = null): ApmUploader {
        // 把 core 的 ApmLogger 适配为 uploader 模块的 UploaderLogger；
        // 未传入时退回 uploader 模块默认实现（警告/错误可见，调试静默）
        val uploaderLogger = logger?.let { adaptLogger(it) } ?: UploaderLogger.DEFAULT
        val baseUploader = config.uploader
            ?: createDefaultUploader(config.endpoint, config, uploaderLogger)
        if (durableStore) {
            // The persistent worker owns retries so wrapping it would create two queues.
            // 已知危险组合必须快速失败：RetryingApmUploader.upload() 在内存入队时即返回 true，
            // 持久 worker 会把它当作交付成功而 ACK 删除 SQLite 行，进程死亡即丢失事件。
            if (baseUploader is RetryingApmUploader) {
                throw IllegalArgumentException(
                    "RetryingApmUploader must not be combined with the durable SQLite outbox: " +
                        "upload() only accepts into a bounded memory queue, and the persistent " +
                        "worker would delete durable rows before delivery. Pass the raw transport " +
                        "via ApmConfig.uploader (the persistent worker owns retries)."
                )
            }
            return baseUploader
        }
        // 非持久路径的交付发生在进程级 EventDeliveryBarrier 锁内：阻塞式 upload()
        // （原始 HTTP 或自定义传输）会拖住 CRITICAL 同步交接与同意擦除整个请求时长。
        // 因此始终交给有界异步包装器，屏障绝不等待网络 IO；关闭重试时每个事件只尝试一次。
        return RetryingApmUploader(
            delegate = baseUploader,
            retryPolicy = RetryPolicy(
                maxRetries = if (config.enableRetry) config.maxRetries else 0,
                baseDelayMs = config.retryBaseDelayMs
            ),
            batchSize = config.uploadBatchSize.coerceAtLeast(1),
            logger = uploaderLogger
        )
    }

    /**
     * 将 core 的 [ApmLogger] 适配为 uploader 模块的 [UploaderLogger]。
     * apm-uploader 不依赖 apm-core，因此在 core 侧做单向适配。
     *
     * @param logger 核心日志实现
     * @return 转发到核心日志的 uploader 日志实现
     */
    private fun adaptLogger(logger: ApmLogger): UploaderLogger = object : UploaderLogger {
        /** 调试日志转发到核心 logger（受 debugLogging 门控）。 */
        override fun d(message: String) = logger.d(message)

        /** 警告日志转发到核心 logger。 */
        override fun w(message: String) = logger.w(message)

        /** 错误日志转发到核心 logger。 */
        override fun e(message: String, throwable: Throwable?) = logger.e(message, throwable)
    }

    /**
     * 基于 endpoint 和配置构建默认 uploader。
     * 传入完整配置以支持序列化格式选择。
     *
     * Scheme matching is case-insensitive because RFC 3986 scheme names are case-insensitive and
     * the strict endpoint validator in [validateForRuntime] already accepts any case.
     *
     * @param endpoint 上传地址
     * @param config APM 全局配置
     * @param uploaderLogger uploader 内部日志实现
     * @return HTTP、显式 Logcat 或 payload-safe discard uploader
     */
    private fun createDefaultUploader(endpoint: String, config: ApmConfig, uploaderLogger: UploaderLogger): ApmUploader {
        return when {
            endpoint.startsWith(HTTP_PREFIX, ignoreCase = true) ||
                endpoint.startsWith(HTTPS_PREFIX, ignoreCase = true) -> HttpApmUploader(
                endpoint = endpoint,
                endpointProvider = createEndpointProvider(config),
                headers = config.httpHeaders,
                headerProvider = config.httpHeaderProvider,
                enableGzip = config.enableHttpGzip,
                serializationFormat = config.serializationFormat,
                logger = uploaderLogger,
                resourceContext = config.resourceContext,
                maxBatchBytes = config.maxUploadBatchBytes
            )
            endpoint.startsWith(LOGCAT_PREFIX, ignoreCase = true) -> LogcatApmUploader(endpoint = endpoint)
            else -> DiscardingApmUploader(uploaderLogger)
        }
    }

    /** Creates the opt-in bridge from verified dynamic configuration to the HTTP uploader. */
    private fun createEndpointProvider(config: ApmConfig): HttpEndpointProvider {
        if (!config.enableDynamicHttpEndpoint) {
            return HttpEndpointProvider.DEFAULT
        }
        return HttpEndpointProvider { defaultEndpoint ->
            config.dynamicConfigProvider.getString(DYNAMIC_HTTP_ENDPOINT_KEY, defaultEndpoint)
        }
    }

    /** HTTP endpoint 前缀。 */
    private const val HTTP_PREFIX = "http://"

    /** HTTPS endpoint 前缀。 */
    private const val HTTPS_PREFIX = "https://"

    /** Explicit development-only Logcat endpoint prefix. */
    private const val LOGCAT_PREFIX = "logcat://"

    /** Signed dynamic-config key used for upload endpoint rotation. */
    private const val DYNAMIC_HTTP_ENDPOINT_KEY = "apm.upload.endpoint"

    /**
     * Safe fallback for missing or malformed delivery configuration.
     *
     * Events are acknowledged without payload output so a production misconfiguration cannot
     * leak telemetry to Logcat or grow the durable outbox without bound. A generic warning is
     * emitted once and intentionally contains no event data.
     */
    private class DiscardingApmUploader(
        /** Logger used for the one-time configuration warning. */
        private val logger: UploaderLogger
    ) : BatchApmUploader {
        /** Ensures high-volume telemetry cannot create repeated warning overhead. */
        private val warned = AtomicBoolean(false)

        /** Discards one batch without serializing or logging any payload. */
        override fun uploadBatch(events: List<ApmEvent>): Boolean {
            if (events.isEmpty()) {
                return true
            }
            if (warned.compareAndSet(false, true)) {
                logger.w(
                    "APM delivery is disabled because endpoint is empty or unsupported; " +
                        "configure HTTPS, an explicit logcat:// development endpoint, or a custom uploader."
                )
            }
            return true
        }
    }
}
