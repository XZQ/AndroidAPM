package com.apm.uploader

import com.apm.model.ApmEvent
import com.apm.model.ApmBatchEnvelopeSerializer
import com.apm.model.ApmResourceContext
import com.apm.model.ApmOccurrenceContext
import com.apm.model.ApmWireProtocol
import com.apm.model.SerializationFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.SocketException
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * Integration tests for HTTP batching and compression.
 */
class HttpApmUploaderTest {

    /** A large accepted response is capped by bytes and does not prevent the next exchange. */
    @Test
    fun `large response body cannot monopolize accepted delivery`() {
        assertBoundedResponseBody(trickle = false)
    }

    /** Continuous bytes defeat inactivity timeouts but cannot force draining until response completion. */
    @Test
    fun `trickling response body obeys a total drain deadline`() {
        assertBoundedResponseBody(trickle = true)
    }

    /** A socket already connected with a long timeout must not wait for optional delayed body bytes. */
    @Test
    fun `body pause after headers does not rely on changing connected socket timeout`() {
        assertBoundedResponseBody(trickle = false, delayBody = true)
    }

    /** Standard chunk framing must discard its still-open socket instead of awaiting an incomplete chunk. */
    @Test
    fun `chunked response is discarded without waiting for incomplete framing`() {
        assertBoundedResponseBody(trickle = false, chunkedBody = true)
    }

    /** Serves an oversized body followed by a normal exact-ACK response over real loopback sockets. */
    private fun assertBoundedResponseBody(
        trickle: Boolean,
        delayBody: Boolean = false,
        chunkedBody: Boolean = false
    ) {
        ServerSocket(0).use { server ->
            val requestCount = AtomicInteger()
            val serverFailure = AtomicReference<Throwable>()
            val releaseBody = CountDownLatch(1)
            val discardedChunkedConnection = CountDownLatch(1)
            val serverThread = Thread {
                try {
                    repeat(2) { index ->
                        server.accept().use { socket ->
                            val input = BufferedInputStream(socket.getInputStream())
                            val headers = readHeaders(input)
                            input.readNBytes(headers.getValue("content-length").toInt())
                            requestCount.incrementAndGet()
                            val output = socket.getOutputStream()
                            val head = "HTTP/1.1 200 OK\r\n" +
                                "${ApmWireProtocol.HEADER_SCHEMA_VERSION}: 2\r\n" +
                                "${ApmWireProtocol.HEADER_BATCH_ID}: ${headers.getValue(ApmWireProtocol.HEADER_BATCH_ID.lowercase(Locale.US))}\r\n" +
                                "${ApmWireProtocol.HEADER_EVENT_COUNT}: 1\r\n" +
                                (if (index == 0 && chunkedBody) "Transfer-Encoding: chunked\r\n"
                                else "Content-Length: ${if (index == 0) { if (delayBody) 1 else Int.MAX_VALUE } else 0}\r\n") +
                                "Connection: ${if (index == 0 && chunkedBody) "keep-alive" else "close"}\r\n\r\n"
                            // Keep chunk framing incomplete while placing a byte after the response headers.
                            output.write((head + if (index == 0 && chunkedBody) "1" else "")
                                .toByteArray(Charsets.ISO_8859_1))
                            output.flush()
                            if (index == 0) {
                                try {
                                    if (chunkedBody) {
                                        socket.soTimeout = MAX_DRAIN_TEST_MS.toInt()
                                        try {
                                            check(input.read() == -1) { "Unexpected request on undrained chunked connection" }
                                        } catch (_: SocketException) {
                                            // Closing an unread response can reset instead of gracefully ending the socket.
                                        }
                                        discardedChunkedConnection.countDown()
                                    } else if (delayBody) {
                                        releaseBody.await(STREAM_RESPONSE_SECONDS, TimeUnit.SECONDS)
                                        output.write(0)
                                        output.flush()
                                    } else {
                                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STREAM_RESPONSE_SECONDS)
                                        val body = ByteArray(if (trickle) 1 else LARGE_RESPONSE_CHUNK_BYTES)
                                        while (System.nanoTime() < deadline) {
                                            output.write(body)
                                            output.flush()
                                            if (trickle) Thread.sleep(TRICKLE_INTERVAL_MS)
                                        }
                                    }
                                } catch (_: IOException) {
                                    // Budget exhaustion closes the first socket; a second POST must still arrive.
                                }
                            }
                        }
                    }
                } catch (error: Exception) {
                    serverFailure.set(error)
                }
            }.apply { isDaemon = true; name = "http-bounded-body-server"; start() }
            val uploader = HttpApmUploader(
                "http://127.0.0.1:${server.localPort}/events",
                readTimeoutMs = if (delayBody || chunkedBody) LONG_STREAM_READ_TIMEOUT_MS else STREAM_READ_TIMEOUT_MS,
                serializationFormat = SerializationFormat.PROTOBUF_ENVELOPE_V2,
                resourceContext = RESOURCE,
                logger = SILENT_LOGGER
            )
            try {
                val start = System.nanoTime()
                assertTrue("Exact ACK must remain sufficient after bounded body discard",
                    uploader.uploadBatch(listOf(event("bounded-body"))))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                assertTrue("Response drain took ${elapsedMs}ms", elapsedMs < MAX_DRAIN_TEST_MS)
                if (chunkedBody) {
                    assertTrue("Chunked response must close without awaiting chunk completion",
                        discardedChunkedConnection.await(MAX_DRAIN_TEST_MS, TimeUnit.MILLISECONDS))
                }
                releaseBody.countDown()
                assertTrue(uploader.uploadBatch(listOf(event("after-bounded-body"))))
                serverThread.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS))
                assertFalse(serverThread.isAlive)
                assertNull(serverFailure.get())
                assertEquals(2, requestCount.get())
            } finally {
                releaseBody.countDown()
                uploader.shutdown()
                server.close()
                serverThread.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS))
            }
        }
    }

    /** Shutdown during a blocked response forbids subsequent physical batches and new admissions. */
    @Test
    fun `shutdown cancels active response and prevents next split request`() {
        ServerSocket(0).use { server ->
            server.soTimeout = 3_000
            val events = listOf(event("cancel-a"), event("cancel-b"))
            val first = ApmBatchEnvelopeSerializer.serialize(listOf(events.first()), RESOURCE)
            val second = ApmBatchEnvelopeSerializer.serialize(listOf(events.last()), RESOURCE)
            // Guard against ApmEventIdGenerator crossing a hex-width boundary between adjacent events.
            val singleEventBudget = maxOf(first.payload.size, second.payload.size)
            val received = CountDownLatch(1)
            val releaseResponse = CountDownLatch(1)
            val requestCount = AtomicInteger()
            val result = AtomicReference<Boolean>()
            val serverThread = Thread {
                try {
                    server.accept().use { socket ->
                        val input = BufferedInputStream(socket.getInputStream())
                        val headers = readHeaders(input)
                        input.readNBytes(headers.getValue("content-length").toInt())
                        requestCount.incrementAndGet()
                        received.countDown()
                        releaseResponse.await(3, TimeUnit.SECONDS)
                        try {
                            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\n" +
                                "${ApmWireProtocol.HEADER_SCHEMA_VERSION}: 2\r\n" +
                                "${ApmWireProtocol.HEADER_BATCH_ID}: ${first.batchId}\r\n" +
                                "${ApmWireProtocol.HEADER_EVENT_COUNT}: 1\r\n" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                        } catch (_: IOException) { /* cancellation may already have closed the socket */ }
                    }
                    // Apply the short idle window only to prove no follow-up split POST arrives.
                    server.soTimeout = 500
                    server.accept().use { requestCount.incrementAndGet() }
                } catch (_: SocketTimeoutException) { /* no second POST is the expected outcome */ }
                catch (_: IOException) { /* test cleanup closes the listener */ }
            }.apply { isDaemon = true; name = "http-cancel-test-server"; start() }
            val uploader = versionedUploader("http://127.0.0.1:${server.localPort}/events", singleEventBudget)
            val client = Thread { result.set(uploader.uploadBatch(events)) }.apply {
                isDaemon = true; name = "http-cancel-test-client"; start()
            }
            try {
                assertTrue(received.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val stopped = CountDownLatch(1)
                Thread { uploader.shutdown(); stopped.countDown() }.apply { isDaemon = true; start() }
                assertTrue("shutdown must not wait on the blocked platform disconnect lock", stopped.await(1, TimeUnit.SECONDS))
                assertFalse(uploader.uploadBatch(events))
                releaseResponse.countDown()
                client.join(3_000L)
                serverThread.join(3_000L)
                assertFalse(client.isAlive)
                assertEquals(false, result.get())
                assertEquals(1, requestCount.get())
                assertTrue(uploader.isShutdownComplete())
            } finally {
                releaseResponse.countDown()
                uploader.shutdown()
                server.close()
                client.join(3_000L)
                serverThread.join(3_000L)
            }
        }
    }

    /** Shutdown racing credential resolution cannot admit a new connection after the provider returns. */
    @Test
    fun `shutdown before connection registration blocks late provider result`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ServerSocket(0).use { server ->
            server.soTimeout = 200
            val uploader = HttpApmUploader("http://127.0.0.1:${server.localPort}",
                headerProvider = HttpHeaderProvider {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    emptyMap()
                }, logger = SILENT_LOGGER)
            val result = AtomicReference<Boolean>()
            val client = Thread { result.set(uploader.uploadBatch(listOf(event("provider")))) }.apply {
                isDaemon = true; start()
            }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                uploader.shutdown()
                release.countDown()
                client.join(3_000L)
                assertFalse(client.isAlive)
                assertEquals(false, result.get())
                try {
                    server.accept().use { throw AssertionError("Unexpected HTTP connection after shutdown") }
                } catch (_: SocketTimeoutException) { /* expected: no connection */ }
            } finally { release.countDown(); uploader.shutdown(); client.join(3_000L) }
        }
    }

    /** Preflight classifies only permanent identity incompatibility and never invents an occurrence. */
    @Test
    fun `v3 preflight rejects legacy and invalid occurrences independently`() {
        val uploader = v3Uploader("http://127.0.0.1:1/events")
        val legacy = event("legacy")
        assertEquals(UploadRejectionReason.OCCURRENCE_REQUIRED, uploader.rejectionReason(legacy))
        assertEquals(UploadRejectionReason.OCCURRENCE_INVALID,
            uploader.rejectionReason(legacy.withOccurrenceContext(OCCURRENCE.copy(versionCode = "01"))))
        assertEquals(UploadRejectionReason.OCCURRENCE_INVALID,
            uploader.rejectionReason(legacy.withOccurrenceContext(OCCURRENCE.copy(versionCode = "\u0661\u0662"))))
        assertNull(uploader.rejectionReason(legacy.withOccurrenceContext(OCCURRENCE)))
        assertFalse(uploader.uploadBatch(listOf(legacy, legacy.withOccurrenceContext(OCCURRENCE))))
        assertNull(legacy.occurrence)
    }

    /** Versioned 2xx is accepted only when schema, stable batch ID, and event count all match. */
    @Test
    fun `versioned batch requires exact whole batch ack`() {
        val events = listOf(event("versioned-a"), event("versioned-b"))
        val expected = ApmBatchEnvelopeSerializer.serialize(events, RESOURCE)
        val requestHeaders = AtomicReference<Map<String, String>>()
        val ackHeaders = mapOf(
            ApmWireProtocol.HEADER_SCHEMA_VERSION to ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V2.toString(),
            ApmWireProtocol.HEADER_BATCH_ID to expected.batchId,
            ApmWireProtocol.HEADER_EVENT_COUNT to events.size.toString()
        )
        withRawHttpServer(
            responses = listOf(RawResponse(HTTP_OK, ackHeaders)),
            createUploader = { endpoint -> versionedUploader(endpoint) },
            requestHeaderSink = requestHeaders::set
        ) { uploader, requestCount ->
            assertTrue(uploader.uploadBatch(events))
            assertEquals(1, requestCount.get())
            assertEquals(
                ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V2.toString(),
                requestHeaders.get()[ApmWireProtocol.HEADER_SCHEMA_VERSION.lowercase(Locale.US)]
            )
            assertEquals(
                expected.batchId,
                requestHeaders.get()[ApmWireProtocol.HEADER_BATCH_ID.lowercase(Locale.US)]
            )
            assertEquals(
                events.size.toString(),
                requestHeaders.get()[ApmWireProtocol.HEADER_EVENT_COUNT.lowercase(Locale.US)]
            )
            assertEquals(
                ApmWireProtocol.CONTENT_TYPE_ENVELOPE_V2,
                requestHeaders.get()["content-type"]
            )
        }
    }

    /** Missing or partial 2xx ACK metadata keeps the complete durable batch pending. */
    @Test
    fun `versioned batch rejects missing or mismatched ack`() {
        val events = listOf(event("versioned-reject"))
        val expected = ApmBatchEnvelopeSerializer.serialize(events, RESOURCE)
        withRawHttpServer(
            responses = listOf(
                RawResponse(HTTP_OK),
                RawResponse(
                    HTTP_OK,
                    mapOf(
                        ApmWireProtocol.HEADER_SCHEMA_VERSION to
                            ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V2.toString(),
                        ApmWireProtocol.HEADER_BATCH_ID to expected.batchId,
                        ApmWireProtocol.HEADER_EVENT_COUNT to "2"
                    )
                )
            ),
            createUploader = { endpoint -> versionedUploader(endpoint) }
        ) { uploader, requestCount ->
            assertFalse(uploader.uploadBatch(events))
            assertFalse(uploader.uploadBatch(events))
            assertEquals(2, requestCount.get())
        }
    }

    /** Non-canonical numeric ACKs and decorated batch identities are rejected fail-closed. */
    @Test
    fun `versioned ack rejects ambiguous fixed corpus`() {
        val events = listOf(event("versioned-ambiguous"))
        val expected = ApmBatchEnvelopeSerializer.serialize(events, RESOURCE)
        val valid = mapOf(
            ApmWireProtocol.HEADER_SCHEMA_VERSION to
                ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V2.toString(),
            ApmWireProtocol.HEADER_BATCH_ID to expected.batchId,
            ApmWireProtocol.HEADER_EVENT_COUNT to "1"
        )
        val responses = AMBIGUOUS_ACK_VALUES.map { (header, value) ->
            RawResponse(HTTP_OK, valid + (header to value))
        }
        withRawHttpServer(
            responses = responses,
            createUploader = { endpoint -> versionedUploader(endpoint) }
        ) { uploader, requestCount ->
            repeat(responses.size) {
                assertFalse(uploader.uploadBatch(events))
            }
            assertEquals(responses.size, requestCount.get())
        }
    }

    /** Encoded-size budget creates separately ACKed physical requests without changing event order. */
    @Test
    fun `versioned batch splits by encoded byte budget`() {
        val events = listOf(event("split-a"), event("split-b"))
        val first = ApmBatchEnvelopeSerializer.serialize(listOf(events[0]), RESOURCE)
        val second = ApmBatchEnvelopeSerializer.serialize(listOf(events[1]), RESOURCE)
        val combined = ApmBatchEnvelopeSerializer.serialize(events, RESOURCE)
        assertTrue(combined.payload.size > maxOf(first.payload.size, second.payload.size))
        val responses = listOf(first, second).map { batch ->
            RawResponse(
                HTTP_OK,
                mapOf(
                    ApmWireProtocol.HEADER_SCHEMA_VERSION to
                        ApmWireProtocol.ENVELOPE_SCHEMA_VERSION_V2.toString(),
                    ApmWireProtocol.HEADER_BATCH_ID to batch.batchId,
                    ApmWireProtocol.HEADER_EVENT_COUNT to "1"
                )
            )
        }
        withRawHttpServer(
            responses = responses,
            createUploader = { endpoint ->
                versionedUploader(endpoint, maxBatchBytes = maxOf(first.payload.size, second.payload.size))
            }
        ) { uploader, requestCount ->
            assertTrue(uploader.uploadBatch(events))
            assertEquals(2, requestCount.get())
        }
    }

    /** One event larger than the configured envelope budget fails before opening a connection. */
    @Test
    fun `versioned oversized single event fails before network`() {
        val uploader = versionedUploader("http://127.0.0.1:1/events", maxBatchBytes = 1)

        assertFalse(uploader.uploadBatch(listOf(event("oversized"))))
    }

    /** Schema V3 sends occurrence identity with its own media type, batch prefix, and exact ACK. */
    @Test
    fun `v3 batch requires exact v3 ack`() {
        val events = listOf(event("v3-event").withOccurrenceContext(OCCURRENCE))
        val expected = ApmBatchEnvelopeSerializer.serializeV3(events, RESOURCE)
        val requestHeaders = AtomicReference<Map<String, String>>()
        withRawHttpServer(
            responses = listOf(
                RawResponse(
                    HTTP_OK,
                    mapOf(
                        ApmWireProtocol.HEADER_SCHEMA_VERSION to "3",
                        ApmWireProtocol.HEADER_BATCH_ID to expected.batchId,
                        ApmWireProtocol.HEADER_EVENT_COUNT to "1"
                    )
                )
            ),
            createUploader = { endpoint -> v3Uploader(endpoint) },
            requestHeaderSink = requestHeaders::set
        ) { uploader, requestCount ->
            assertTrue(uploader.uploadBatch(events))
            assertEquals(1, requestCount.get())
            assertEquals("3", requestHeaders.get()[ApmWireProtocol.HEADER_SCHEMA_VERSION.lowercase(Locale.US)])
            assertEquals(ApmWireProtocol.CONTENT_TYPE_ENVELOPE_V3, requestHeaders.get()["content-type"])
            assertTrue(expected.batchId.startsWith("b3-"))
        }
    }

    /** A gzip batch is transmitted as one request with a matching header. */
    @Test
    fun `gzip batch uses one request and can be decoded`() {
        ServerSocket(0).use { server ->
            val body = AtomicReference<String>()
            val encoding = AtomicReference<String>()
            val received = CountDownLatch(1)
            val serverThread = Thread {
                server.accept().use { socket ->
                    val input = BufferedInputStream(socket.getInputStream())
                    val headers = readHeaders(input)
                    val length = headers["content-length"]?.toInt() ?: 0
                    val compressed = input.readNBytes(length)
                    encoding.set(headers["content-encoding"])
                    body.set(GZIPInputStream(compressed.inputStream()).bufferedReader().readText())
                    socket.getOutputStream().use { output ->
                        output.write(
                            "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray()
                        )
                        output.flush()
                    }
                    received.countDown()
                }
            }.apply {
                name = "http-apm-uploader-test"
                start()
            }
            val uploader = HttpApmUploader(
                endpoint = "http://127.0.0.1:${server.localPort}/events",
                enableGzip = true
            )

            assertTrue(uploader.uploadBatch(listOf(event("first"), event("second"))))
            assertTrue(received.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals("gzip", encoding.get())
            assertTrue(body.get().contains("name=first"))
            assertTrue(body.get().contains("name=second"))
            assertEquals(2, body.get().lineSequence().count())
            serverThread.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS))
        }
    }

    /** 429 with Retry-After seconds surfaces a millisecond hint and fails the batch. */
    @Test
    fun `retry after seconds header is surfaced as hint`() {
        withRawHttpServer(
            listOf(RawResponse(HTTP_RATE_LIMITED, mapOf("Retry-After" to "7")))
        ) { uploader, _ ->
            assertFalse(uploader.uploadBatch(listOf(event("limited"))))
            assertEquals(7_000L, uploader.retryAfterHintMs())
        }
    }

    /** A successful upload clears any previous Retry-After hint. */
    @Test
    fun `successful upload clears retry after hint`() {
        withRawHttpServer(
            listOf(
                RawResponse(HTTP_RATE_LIMITED, mapOf("Retry-After" to "3")),
                RawResponse(HTTP_OK)
            )
        ) { uploader, _ ->
            // 第一次 429 记录提示
            assertFalse(uploader.uploadBatch(listOf(event("first"))))
            assertEquals(3_000L, uploader.retryAfterHintMs())
            // 第二次 200 清除提示
            assertTrue(uploader.uploadBatch(listOf(event("second"))))
            assertNull(uploader.retryAfterHintMs())
        }
    }

    /** Error responses with bodies are drained without breaking result mapping. */
    @Test
    fun `error response body is consumed and mapped to failure`() {
        withRawHttpServer(
            listOf(RawResponse(HTTP_SERVER_ERROR_CODE, body = "{\"error\":\"backend unavailable\"}"))
        ) { uploader, requestCount ->
            assertFalse(uploader.uploadBatch(listOf(event("failed"))))
            assertEquals(1, requestCount.get())
            assertNull(uploader.retryAfterHintMs())
        }
    }

    /** 4xx JSON error codes surface for diagnostics while arbitrary message text stays excluded. */
    @Test
    fun `client error json code is logged without leaking body text`() {
        val warnings = mutableListOf<String>()
        val recordingLogger = object : UploaderLogger {
            override fun d(message: String) = Unit
            override fun w(message: String) {
                warnings += message
            }
            override fun e(message: String, throwable: Throwable?) = Unit
        }
        withRawHttpServer(
            responses = listOf(
                RawResponse(
                    status = HTTP_FORBIDDEN,
                    body = """{"code":"scope_mismatch","message":"secret-host-detail"}"""
                )
            ),
            createUploader = { endpoint -> HttpApmUploader(endpoint = endpoint, logger = recordingLogger) }
        ) { uploader, _ ->
            assertFalse(uploader.uploadBatch(listOf(event("forbidden"))))
        }

        val logged = warnings.single()
        assertTrue(logged.contains("HTTP 403"))
        assertTrue(logged.contains("code=scope_mismatch"))
        assertFalse(logged.contains("secret-host-detail"))
    }

    /** Huge Retry-After seconds saturate instead of overflowing into an immediate retry. */
    @Test
    fun `retry after seconds overflow saturates`() {
        withRawHttpServer(
            listOf(RawResponse(HTTP_RATE_LIMITED, mapOf("Retry-After" to Long.MAX_VALUE.toString())))
        ) { uploader, _ ->
            assertFalse(uploader.uploadBatch(listOf(event("limited-overflow"))))
            assertEquals(Long.MAX_VALUE, uploader.retryAfterHintMs())
        }
    }

    /** Dynamic headers are resolved for every request so token rotation takes effect immediately. */
    @Test
    fun `dynamic header provider refreshes authorization for every request`() {
        ServerSocket(0).use { server ->
            val authorizations = mutableListOf<String?>()
            val providerCalls = AtomicInteger(0)
            val serverThread = Thread {
                repeat(EXPECTED_DYNAMIC_REQUESTS) {
                    server.accept().use { socket ->
                        val input = BufferedInputStream(socket.getInputStream())
                        val requestHeaders = readHeaders(input)
                        val length = requestHeaders["content-length"]?.toInt() ?: 0
                        input.readNBytes(length)
                        authorizations += requestHeaders["authorization"]
                        socket.getOutputStream().use { output ->
                            output.write(SUCCESS_RESPONSE.toByteArray(Charsets.ISO_8859_1))
                            output.flush()
                        }
                    }
                }
            }.apply {
                name = "http-apm-dynamic-header-test"
                start()
            }
            val uploader = HttpApmUploader(
                endpoint = "http://127.0.0.1:${server.localPort}/events",
                headerProvider = HttpHeaderProvider {
                    mapOf("Authorization" to "Bearer token-${providerCalls.incrementAndGet()}")
                },
                logger = SILENT_LOGGER
            )

            assertTrue(uploader.uploadBatch(listOf(event("first"))))
            assertTrue(uploader.uploadBatch(listOf(event("second"))))
            serverThread.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS))

            assertEquals(EXPECTED_DYNAMIC_REQUESTS, providerCalls.get())
            assertEquals(listOf("Bearer token-1", "Bearer token-2"), authorizations)
        }
    }

    /** Unsafe provider output fails the upload without sending the injected value. */
    @Test
    fun `dynamic header provider rejects response splitting`() {
        val uploader = HttpApmUploader(
            endpoint = "http://127.0.0.1:1/events",
            headerProvider = HttpHeaderProvider {
                mapOf("Authorization" to "Bearer valid\r\nX-Injected: value")
            },
            logger = SILENT_LOGGER
        )

        assertFalse(uploader.uploadBatch(listOf(event("unsafe"))))
    }

    /** Endpoint providers are evaluated per request and valid HTTPS rotation is accepted. */
    @Test
    fun `dynamic endpoint provider resolves secure destination for every request`() {
        val providerCalls = AtomicInteger(0)
        val uploader = HttpApmUploader(
            endpoint = "https://bootstrap.example/v1/events",
            endpointProvider = HttpEndpointProvider {
                providerCalls.incrementAndGet()
                "https://collector.example/v1/events"
            },
            logger = SILENT_LOGGER
        )
        val resolver = HttpApmUploader::class.java.getDeclaredMethod("resolveRequestEndpoint")
        resolver.isAccessible = true

        assertEquals("https://collector.example/v1/events", resolver.invoke(uploader))
        assertEquals("https://collector.example/v1/events", resolver.invoke(uploader))
        assertEquals(EXPECTED_DYNAMIC_REQUESTS, providerCalls.get())
    }

    /** Insecure remote endpoint values retain the application-bundled destination. */
    @Test
    fun `dynamic endpoint rejects insecure override`() {
        val bootstrap = "https://bootstrap.example/v1/events"
        val uploader = HttpApmUploader(
            endpoint = bootstrap,
            endpointProvider = HttpEndpointProvider { "http://collector.example/v1/events" },
            logger = SILENT_LOGGER
        )
        val resolver = HttpApmUploader::class.java.getDeclaredMethod("resolveRequestEndpoint")
        resolver.isAccessible = true

        assertEquals(bootstrap, resolver.invoke(uploader))
    }

    /**
     * 单个预置 HTTP 响应的描述。
     *
     * @property status 响应状态码
     * @property headers 额外响应头
     * @property body 响应体文本
     */
    private data class RawResponse(val status: Int, val headers: Map<String, String> = emptyMap(), val body: String = "")

    /**
     * 启动一个按顺序回放预置响应的裸 socket HTTP 服务，运行测试体。
     * Android 单元测试的 boot classpath 没有 com.sun.net.httpserver，
     * 因此复用与 gzip 测试相同的 ServerSocket 方案。
     *
     * @param responses 依次回放的响应列表
     * @param createUploader 使用监听地址创建被测 uploader
     * @param requestHeaderSink 可选的请求头观察回调
     * @param block 测试体，接收 uploader 与已处理请求计数
     */
    private fun withRawHttpServer(
        responses: List<RawResponse>,
        createUploader: (String) -> HttpApmUploader = { endpoint ->
            HttpApmUploader(endpoint = endpoint, logger = SILENT_LOGGER)
        },
        requestHeaderSink: ((Map<String, String>) -> Unit)? = null,
        block: (HttpApmUploader, AtomicInteger) -> Unit
    ) {
        ServerSocket(0).use { server ->
            val requestCount = AtomicInteger(0)
            val serverThread = Thread {
                try {
                    // 依次处理每个预置响应对应的一次请求
                    for (response in responses) {
                        server.accept().use { socket ->
                            val input = BufferedInputStream(socket.getInputStream())
                            val headers = readHeaders(input)
                            requestHeaderSink?.invoke(headers)
                            // 读尽请求体，模拟真实服务端行为
                            val length = headers["content-length"]?.toInt() ?: 0
                            input.readNBytes(length)
                            requestCount.incrementAndGet()
                            val bodyBytes = response.body.toByteArray(Charsets.UTF_8)
                            val head = buildString {
                                append("HTTP/1.1 ${response.status} Status\r\n")
                                for ((key, value) in response.headers) {
                                    append("$key: $value\r\n")
                                }
                                append("Content-Length: ${bodyBytes.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            socket.getOutputStream().let { output ->
                                val headBytes = head.toByteArray(Charsets.ISO_8859_1)
                                val combined = ByteArray(headBytes.size + bodyBytes.size)
                                System.arraycopy(headBytes, 0, combined, 0, headBytes.size)
                                System.arraycopy(bodyBytes, 0, combined, headBytes.size, bodyBytes.size)
                                output.write(combined)
                                output.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                    // 测试提前结束时 accept 抛出，忽略
                }
            }.apply {
                name = "http-apm-raw-server"
                start()
            }
            try {
                val uploader = createUploader("http://127.0.0.1:${server.localPort}/events")
                block(uploader, requestCount)
            } finally {
                serverThread.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS))
            }
        }
    }

    /**
     * Reads HTTP request headers from a raw socket.
     *
     * @param input buffered socket input
     * @return lowercase header map
     */
    private fun readHeaders(input: BufferedInputStream): Map<String, String> {
        val headerBytes = ArrayList<Byte>()
        var matched = 0
        while (matched < HEADER_TERMINATOR.size) {
            val value = input.read()
            require(value >= 0) { "Unexpected end of HTTP headers" }
            val byte = value.toByte()
            headerBytes += byte
            matched = if (byte == HEADER_TERMINATOR[matched]) matched + 1 else 0
        }
        return headerBytes.toByteArray()
            .toString(Charsets.ISO_8859_1)
            .lineSequence()
            .drop(1)
            .mapNotNull { line ->
                val separator = line.indexOf(':')
                if (separator <= 0) {
                    null
                } else {
                    line.substring(0, separator).lowercase(Locale.US) to
                        line.substring(separator + 1).trim()
                }
            }
            .toMap()
    }

    /**
     * Creates a test event.
     *
     * @param name event name
     * @return event instance
     */
    private fun event(name: String): ApmEvent = ApmEvent(module = "test", name = name)

    /** Creates a versioned uploader with a caller-selected byte budget. */
    private fun versionedUploader(
        endpoint: String,
        maxBatchBytes: Int = HttpApmUploader.DEFAULT_MAX_BATCH_BYTES
    ): HttpApmUploader = HttpApmUploader(
        endpoint = endpoint,
        serializationFormat = SerializationFormat.PROTOBUF_ENVELOPE_V2,
        resourceContext = RESOURCE,
        maxBatchBytes = maxBatchBytes,
        logger = SILENT_LOGGER
    )

    /** Creates a schema-V3 uploader for occurrence-bound delivery tests. */
    private fun v3Uploader(endpoint: String): HttpApmUploader = HttpApmUploader(
        endpoint = endpoint,
        serializationFormat = SerializationFormat.PROTOBUF_ENVELOPE_V3,
        resourceContext = RESOURCE,
        logger = SILENT_LOGGER
    )

    companion object {
        /** CRLF sequence ending an HTTP header block. */
        private val HEADER_TERMINATOR = byteArrayOf(13, 10, 13, 10)

        /** Maximum wait for the local server. */
        private const val TEST_TIMEOUT_SECONDS = 5L

        /** Original unbounded implementation remains active beyond the regression deadline. */
        private const val STREAM_RESPONSE_SECONDS = 4L

        /** A continuous trickle stays below this per-read inactivity timeout. */
        private const val STREAM_READ_TIMEOUT_MS = 200

        /** Exceeds the server body pause, exposing ineffective post-connect timeout changes. */
        private const val LONG_STREAM_READ_TIMEOUT_MS = 5_000

        /** Continuous response cadence that never reaches the inactivity timeout. */
        private const val TRICKLE_INTERVAL_MS = 25L

        /** Large chunks reach the response-byte budget quickly. */
        private const val LARGE_RESPONSE_CHUNK_BYTES = 8 * 1024

        /** Leaves scheduling headroom above the one-second total drain deadline. */
        private const val MAX_DRAIN_TEST_MS = 2_500L

        /** HTTP 200 OK。 */
        private const val HTTP_OK = 200

        /** HTTP 403 Forbidden. */
        private const val HTTP_FORBIDDEN = 403

        /** HTTP 429 Too Many Requests。 */
        private const val HTTP_RATE_LIMITED = 429

        /** HTTP 500 Internal Server Error。 */
        private const val HTTP_SERVER_ERROR_CODE = 500

        /** 静默日志实现：JVM 单测环境不可调用 android.util.Log。 */
        private val SILENT_LOGGER = object : UploaderLogger {
            override fun d(message: String) = Unit
            override fun w(message: String) = Unit
            override fun e(message: String, throwable: Throwable?) = Unit
        }

        /** Number of requests used to prove per-request provider evaluation. */
        private const val EXPECTED_DYNAMIC_REQUESTS = 2

        /** Minimal successful HTTP response returned by the dynamic-header test server. */
        private const val SUCCESS_RESPONSE =
            "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

        /** Complete standard resource supplied by every versioned HTTP test. */
        private val RESOURCE = ApmResourceContext(
            serviceName = "wallet",
            serviceVersion = "1.0.0",
            deploymentEnvironment = "test",
            installationId = "install-http-test"
        )

        /** Complete occurrence-bound identity attached to every V3 fixture event. */
        private val OCCURRENCE = ApmOccurrenceContext(
            serviceVersion = "1.0.0",
            versionCode = "100",
            appBuild = "build-http-test",
            variant = "release",
            installationId = "install-http-test"
        )

        /** Header/value pairs that are numerically similar but not canonical protocol fields. */
        private val AMBIGUOUS_ACK_VALUES = listOf(
            ApmWireProtocol.HEADER_SCHEMA_VERSION to "02",
            ApmWireProtocol.HEADER_SCHEMA_VERSION to "+2",
            ApmWireProtocol.HEADER_EVENT_COUNT to "01",
            ApmWireProtocol.HEADER_EVENT_COUNT to "+1",
            ApmWireProtocol.HEADER_EVENT_COUNT to "2147483648",
            ApmWireProtocol.HEADER_BATCH_ID to "invalid-${'$'}{RESOURCE.serviceName}"
        )
    }
}
