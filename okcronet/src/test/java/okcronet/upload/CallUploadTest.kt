package okcronet.upload

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.Interceptor
import okcronet.TimeoutPhase
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.executeOrEnqueue
import okcronet.http.ForwardingRequestBody
import okcronet.http.MultipartBody
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.ResponseBody
import okcronet.sse.EventSourceOptions
import okcronet.sse.eventSourceFlow
import okio.BufferedSink
import org.chromium.net.UploadDataSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class CallUploadTest {
    private val builder = Request.Builder().url("https://example.com/").header("Cookie", "id=1")

    @Test
    fun postReplaysBufferedBodyAndProgressUntil303DropsTheUpload() {
        val writes = AtomicInteger()
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = 3L
            override fun writeTo(sink: BufferedSink) {
                writes.incrementAndGet()
                sink.writeUtf8("abc")
            }
        }
        val completed = CompletableFuture<MutableList<Int>>()
        val attempts = mutableListOf<Int>()
        val request = builder.post(body).uploadProgress(Executor { it.run() }, 0) { _, event ->
            if (event.bodyComplete) {
                attempts += event.attempt
                if (attempts.size == 3) completed.complete(attempts)
            }
        }.build()
        val codes = listOf(307, 308, 303, 200).iterator()
        val engine = TestEngine { callback ->
            val status = codes.next()
            if (status == 200) {
                assertEquals("GET", method)
                assertNull(headers["Content-Length"])
                assertNull(headers["Content-Type"])
                assertNull(upload)
                FakeRequest(callback, byteArrayOf(), Info(address = url))
            } else {
                assertEquals("POST", method)
                val provider = checkNotNull(upload)
                object : FakeRequest(callback, byteArrayOf(), Info(status = status, address = url)) {
                    override fun start() {
                        assertEquals(3L, provider.length)
                        val bytes = ByteBuffer.allocate(3)
                        val sink = Sink()
                        provider.read(sink, bytes)
                        assertNull(sink.error)
                        assertEquals("abc", String(bytes.array()))
                        if (status == 307) provider.close()
                        callback.onRedirectReceived(this, info, "/$status")
                    }
                }
            }
        }
        CronetClient.Builder(engine).build().newCall(request).execute().use { assertEquals(200, it.code) }
        assertEquals(1, writes.get())
        assertEquals(listOf(1, 2, 3), completed.get(2, TimeUnit.SECONDS))
    }

    @Test
    fun managedRedirectsOnlyReplayOneShotStreamsBeforeFirstReadAndDropThemOn303() {
        for (code in listOf(307, 308, 303)) {
            for (readFirst in listOf(false, true)) {
                for (async in listOf(false, true)) {
                    checkOneShotRedirect(code, readFirst, async)
                }
            }
        }
    }

    private fun checkOneShotRedirect(code: Int, readFirst: Boolean, async: Boolean) {
        val writes = AtomicInteger()
        val body = object : ForwardingRequestBody("abc".toRequestBody()) {
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                writes.incrementAndGet()
                super.writeTo(sink)
            }
        }
        var hops = 0
        val engine = TestEngine { callback ->
            val first = ++hops == 1
            val provider = upload
            val drop = !first && code == 303
            assertEquals(if (drop) "GET" else "POST", method)
            assertEquals(drop, provider == null)
            val status = if (first) code else 200
            object : FakeRequest(callback, byteArrayOf(), Info(status = status, address = url)) {
                override fun start() {
                    if (provider != null && (!first || readFirst)) {
                        val target = ByteBuffer.allocate(if (first) 1 else 3)
                        val sink = Sink()
                        provider.read(sink, target)
                        assertNull(sink.error)
                        assertEquals(if (first) "a" else "abc", String(target.array()))
                    }
                    provider?.close()
                    if (first) callback.onRedirectReceived(this, info, "/next")
                    else callback.onResponseStarted(this, info)
                }
            }
        }
        val call = CronetClient.Builder(engine).build().newCall(builder.post(body).build())
        if (readFirst && code != 303) {
            val error = assertThrows(IOException::class.java) { call.executeOrEnqueue(async) }
            assertEquals("Cannot replay an unbuffered request body", error.message)
            assertEquals(1, hops)
        } else {
            call.executeOrEnqueue(async).use { assertEquals(200, it.code) }
            assertEquals(2, hops)
        }
        assertEquals(if (!readFirst && code == 303) 0 else 1, writes.get())
    }

    @Test
    fun nativeRewindReportsOneErrorAfterOneShotRead() {
        val body = object : ForwardingRequestBody("abc".toRequestBody()) {
            override fun isOneShot() = true
        }
        val results = mutableListOf<Exception?>()
        val sink = object : Sink() {
            override fun onRewindSucceeded() { results += null }
            override fun onRewindError(exception: Exception) { results += exception }
        }
        UploadReaderFactory.create(body, 1000).use { provider ->
            provider.rewind(sink)
            provider.read(sink, ByteBuffer.allocate(1))
            assertNull(sink.error)
            provider.rewind(sink)
            assertEquals(2, results.size)
            assertNull(results.first())
            assertTrue(results.last() is IOException)
            assertThrows(IOException::class.java) { provider.length }
        }
    }

    @Test
    fun uploadProgressRefreshesWriteBudgetBeforeHeaderWaitStarts() {
        val engine = TestEngine { callback ->
            val provider = checkNotNull(upload)
            object : FakeRequest(callback, byteArrayOf()) {
                override fun start() {
                    CompletableFuture.runAsync {
                        provider.use {
                            repeat(5) {
                                Thread.sleep(60)
                                provider.read(Sink(), ByteBuffer.allocate(1))
                            }
                        }
                        callback.onResponseStarted(this, info)
                    }
                }
            }
        }
        val client = CronetClient.Builder(engine).setWriteTimeoutMillis(200).setReadTimeoutMillis(100).build()
        client.newCall(builder.post("hello".toRequestBody()).build()).execute().use {
            assertEquals(200, it.code)
        }
    }

    @Test
    fun stalledProviderTimesOutEvenWhenCronetNeverRequestsBytes() {
        val engine = TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun start() = Unit
            }
        }
        val client = CronetClient.Builder(engine).setWriteTimeoutMillis(80).setReadTimeoutMillis(0).build()
        val call = client.newCall(builder.post("hello".toRequestBody()).build())
        assertThrows(CronetTimeoutException::class.java) { call.execute() }
    }

    @Test
    fun writeOverrideCoversWaitingForTheFirstReadAndForAReadAfterNativeRewind() {
        for (rewind in listOf(false, true)) {
            val engine = TestEngine { callback ->
                val provider = checkNotNull(upload)
                object : FakeRequest(callback, byteArrayOf()) {
                    override fun start() {
                        if (rewind) {
                            val sink = Sink()
                            provider.read(sink, ByteBuffer.allocate(1))
                            assertNull(sink.error)
                            provider.rewind(sink)
                        }
                    }
                }
            }
            val client = withWriteOverride(engine)
            val limited = client.newBuilder().setCallTimeoutMillis(50).build()
            for (async in listOf(false, true)) {
                val request = builder.post("a".toRequestBody()).build()
                val call = client.newCall(request)
                val write = assertThrows(CronetTimeoutException::class.java) { call.executeOrEnqueue(async) }
                assertEquals(TimeoutPhase.WRITE, write.phase)
                assertFalse(call.isCanceled)
                val shortCall = limited.newCall(request)
                val total = assertThrows(CronetTimeoutException::class.java) { shortCall.executeOrEnqueue(async) }
                assertEquals(TimeoutPhase.CALL, total.phase)
                assertTrue(shortCall.isCanceled)
            }
        }
    }

    @Test
    fun writeOverrideReachesPipeAndMultipartReadersInsideStart() {
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = -1L
            override fun writeTo(sink: BufferedSink) {
                CountDownLatch(1).await(2, TimeUnit.SECONDS)
            }
        }
        val multipart = MultipartBody.Builder().addPart(MultipartBody.Part.create(body)).build()
        for (uploadBody in listOf(body, multipart)) {
            val client = withWriteOverride(TestEngine { callback ->
                val provider = checkNotNull(upload)
                object : FakeRequest(callback, byteArrayOf()) {
                    override fun start() {
                        val sink = Sink()
                        if (uploadBody === multipart) provider.read(sink, ByteBuffer.allocate(1024))
                        provider.read(sink, ByteBuffer.allocate(1))
                        assertTrue(sink.error is CronetTimeoutException)
                    }
                }
            })
            for (async in listOf(false, true)) {
                val call = client.newCall(builder.post(uploadBody).build())
                val error = assertThrows(CronetTimeoutException::class.java) { call.executeOrEnqueue(async) }
                assertEquals("Upload timed out", error.message)
                assertEquals(TimeoutPhase.WRITE, error.phase)
                assertFalse(call.isCanceled)
            }
        }
    }

    @Test
    fun managed307RewindUsesWriteOverrideWhileReaderIsStillMakingProgress() {
        for (async in listOf(false, true)) {
            val writing = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val body = object : RequestBody() {
                override fun contentType() = null
                override fun length() = 1024L
                override fun writeTo(sink: BufferedSink) {
                    try {
                        // Keep the pipe active while a single buffered read holds the upload lease.
                        repeat(1024) {
                            sink.writeByte(1).flush()
                            writing.countDown()
                            Thread.sleep(10)
                        }
                    } finally {
                        stopped.countDown()
                    }
                }
            }
            val client = withWriteOverride(TestEngine { callback ->
                val provider = checkNotNull(upload)
                object : FakeRequest(callback, byteArrayOf(), Info(status = 307)) {
                    override fun start() {
                        CompletableFuture.runAsync { provider.read(Sink(), ByteBuffer.allocate(1)) }
                        assertTrue(writing.await(1, TimeUnit.SECONDS))
                        callback.onRedirectReceived(this, info, "/next")
                    }
                }
            })
            val call = client.newCall(builder.post(body).build())
            val error = assertThrows(CronetTimeoutException::class.java) { call.executeOrEnqueue(async) }
            assertEquals("Upload rewind timed out", error.message)
            assertFalse(call.isCanceled)
            assertTrue(stopped.await(1, TimeUnit.SECONDS))
        }
    }

    private fun withWriteOverride(engine: TestEngine) = CronetClient.Builder(engine)
        .setReadTimeoutMillis(0).setWriteTimeoutMillis(0).setCallTimeoutMillis(1500)
        .addInterceptor { it.withWriteTimeout(120, TimeUnit.MILLISECONDS).proceed(it.request()) }
        .build()

    @Test
    fun rewindWaitsForInFlightReadAndRetiredProviderCannotAdvanceTheReader() {
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closes = AtomicInteger()
        val reader = object : UploadReader {
            override val contentLength = 1L
            override fun read(target: ByteBuffer): Int {
                reading.countDown()
                resume.await()
                target.put(1)
                return 1
            }
            override fun rewind() { assertEquals(0L, resume.count) }
            override fun close() { closes.incrementAndGet() }
        }
        val upload = CallUpload(reader)
        val first = upload.provider()
        val old = Sink()
        val read = CompletableFuture.runAsync { first.read(old, ByteBuffer.allocate(1)) }
        try {
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            first.close()
            assertThrows(CronetTimeoutException::class.java) { upload.rewind(writeTimeoutMillis = 50) }
            assertThrows(CronetTimeoutException::class.java) {
                upload.rewind(deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50))
            }
            val rewind = CompletableFuture.runAsync { upload.rewind() }
            assertThrows(TimeoutException::class.java) { rewind.get(100, TimeUnit.MILLISECONDS) }
            resume.countDown()
            rewind.get(2, TimeUnit.SECONDS)
            read.get(2, TimeUnit.SECONDS)
            assertTrue(old.error is IOException)
            assertThrows(IOException::class.java) { first.length }
            upload.provider().use { assertEquals(1L, it.length) }
            assertEquals(0, closes.get())
        } finally {
            resume.countDown()
            upload.close()
            upload.cancel()
        }
        assertEquals(1, closes.get())
    }

    @Test
    fun cancellationDoesNotWaitForRewindIo() {
        val rewinding = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val upload = CallUpload(object : UploadReader {
            override val contentLength = 1L
            override fun read(target: ByteBuffer) = error("unexpected read")
            override fun rewind() {
                rewinding.countDown()
                assertTrue(closed.await(2, TimeUnit.SECONDS))
            }
            override fun close() = closed.countDown()
        })
        val rewind = CompletableFuture.runAsync { upload.rewind() }
        assertTrue(rewinding.await(2, TimeUnit.SECONDS))
        upload.cancel()
        rewind.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun cancelWhileRewindWaitsForAProducerWakesBothSides() {
        val writing = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        val redirect = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = null
            override fun length() = 1L
            override fun writeTo(sink: BufferedSink) {
                writing.countDown()
                try {
                    release.await()
                } finally {
                    stopped.countDown()
                }
            }
        }
        val read = CompletableFuture<Exception?>()
        val engine = TestEngine { callback ->
            val provider = checkNotNull(upload)
            object : FakeRequest(callback, byteArrayOf(), Info(status = 308)) {
                override fun start() {
                    CompletableFuture.runAsync {
                        val sink = Sink()
                        provider.read(sink, ByteBuffer.allocate(1))
                        read.complete(sink.error)
                    }
                    assertTrue(writing.await(2, TimeUnit.SECONDS))
                    callback.onRedirectReceived(this, info, "/next")
                    redirect.countDown()
                }
            }
        }
        val client = CronetClient.Builder(engine).setWriteTimeoutMillis(0).setCallTimeoutMillis(0).build()
        val call = client.newCall(builder.post(body).build())
        val result = CompletableFuture.supplyAsync { runCatching { call.execute().close() }.exceptionOrNull() }
        try {
            assertTrue(redirect.await(3, TimeUnit.SECONDS))
            call.cancel()
            assertEquals("Request canceled", result.get(2, TimeUnit.SECONDS)?.message)
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            assertTrue(read.get(2, TimeUnit.SECONDS) is IOException)
        } finally {
            call.cancel()
            release.countDown()
        }
    }

    @Test
    fun earlyStreamRejectionReleasesThePendingUploadEvenWithoutAWriteTimeout() {
        checkEarlyStreamResponse(401)
    }

    @Test
    fun earlyNoContentCompletesTheStreamAndReleasesThePendingUpload() {
        checkEarlyStreamResponse(204)
    }

    @Test
    fun sseIdleTimeoutReleasesThePendingUploadAfterResponseHeaders() {
        checkEarlyStreamResponse(200)
    }

    @Test
    fun interceptorClosingAndReplacingResponseReleasesPendingUpload() {
        for (async in listOf(false, true)) {
            checkEarlyStreamResponse(401, async = async) { chain ->
                chain.proceed(chain.request()).use { it.newBuilder().body(ResponseBody.EMPTY).build() }
            }
        }
    }

    @Test
    fun interceptorRetryDoesNotOrphanTheFirstUpload() {
        checkEarlyStreamResponse(204) { chain ->
            chain.proceed(chain.request()).close()
            chain.proceed(chain.request().newBuilder().get().removeHeader("Content-Type").build())
        }
    }

    @Test
    fun firstEventTimeoutReleasesPendingUpload() {
        checkEarlyStreamResponse(200, timeoutPhase = TimeoutPhase.FIRST_EVENT)
    }

    private fun checkEarlyStreamResponse(
        status: Int,
        timeoutPhase: TimeoutPhase = TimeoutPhase.READ,
        async: Boolean? = null,
        interceptor: Interceptor? = null
    ) {
        val writing = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        val read = CompletableFuture<Exception?>()
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = -1L
            override fun writeTo(sink: BufferedSink) {
                writing.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } finally {
                    stopped.countDown()
                }
            }
        }
        val engine = TestEngine { callback ->
            if (method == "GET") return@TestEngine FakeRequest(callback, byteArrayOf(), Info(status = 204))
            val provider = checkNotNull(upload)
            val headers = mapOf("Content-Type" to listOf("text/event-stream"))
            object : FakeRequest(callback, byteArrayOf(), Info(headers, status)) {
                override fun read(target: ByteBuffer) = Unit

                override fun start() {
                    CompletableFuture.runAsync {
                        val sink = Sink()
                        provider.read(sink, ByteBuffer.allocate(1))
                        read.complete(sink.error)
                    }
                    check(writing.await(2, TimeUnit.SECONDS))
                    super.start()
                }

                override fun cancel() {
                    provider.close()
                    super.cancel()
                }
            }
        }
        val clientBuilder = CronetClient.Builder(engine).setWriteTimeoutMillis(0)
        if (interceptor != null) clientBuilder.addInterceptor(interceptor)
        val client = clientBuilder.build()
        try {
            val options = EventSourceOptions.Builder().apply {
                if (timeoutPhase == TimeoutPhase.READ) idleTimeoutMillis(100)
                else firstEventTimeoutMillis(100)
            }.build()
            val request = builder.post(body).build()
            when {
                async != null -> client.newCall(request).executeOrEnqueue(async).use {
                    assertEquals(status, it.code)
                    assertFalse(it.body!!.source().request(1))
                }
                status == 200 -> {
                    val failure = assertThrows(CronetTimeoutException::class.java) {
                        runBlocking { client.eventSourceFlow(request, options).toList() }
                    }
                    assertEquals(timeoutPhase, failure.phase)
                }
                status == 204 -> assertTrue(runBlocking { client.eventSourceFlow(request, options).toList() }.isEmpty())
                else -> {
                    val failure = assertThrows(ProtocolException::class.java) {
                        runBlocking { client.eventSourceFlow(request, options).toList() }
                    }
                    assertTrue(failure.message!!.contains("401"))
                }
            }
            assertTrue("writer released", stopped.await(1, TimeUnit.SECONDS))
            assertTrue(read.get(1, TimeUnit.SECONDS) is IOException)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun finalHopEarlyResponseKeepsFullDuplexUploadAliveUntilProviderCloses() {
        val uploaded = ByteBuffer.allocate(5)
        val providerRef = CompletableFuture<org.chromium.net.UploadDataProvider>()
        val closes = AtomicInteger()
        val closed = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = 5L
            override fun writeTo(sink: BufferedSink) {
                sink.writeUtf8("hello")
            }
        }
        val engine = TestEngine { callback ->
            val provider = checkNotNull(upload)
            providerRef.complete(provider)
            object : FakeRequest(callback, "ok".toByteArray(), Info(address = url)) {
                override fun start() {
                    // Deliver response headers before reading upload bytes (HTTP/2 full-duplex).
                    callback.onResponseStarted(this, info)
                }
            }
        }
        val client = CronetClient.Builder(engine).build()
        client.newCall(builder.post(body).build()).execute().use { response ->
            assertEquals(200, response.code)
            val provider = providerRef.get(2, TimeUnit.SECONDS)
            assertEquals(5L, provider.length)
            val sink = Sink()
            provider.read(sink, uploaded)
            assertNull(sink.error)
            assertEquals("hello", String(uploaded.array()))
            provider.close()
            assertEquals("ok", response.body!!.string())
        }

        // Direct CallUpload close ownership check: reader closes only after final hop provider closes.
        val reader = object : UploadReader {
            override val contentLength = 1L
            override fun read(target: ByteBuffer): Int {
                target.put(7)
                return 1
            }
            override fun rewind() = Unit
            override fun close() {
                closes.incrementAndGet()
                closed.countDown()
            }
        }
        val directUpload = CallUpload(reader)
        val finalProvider = directUpload.provider()
        directUpload.transferToFinalHop()
        assertEquals(0, closes.get())
        val buf = ByteBuffer.allocate(1)
        val sink = Sink()
        finalProvider.read(sink, buf)
        assertNull(sink.error)
        assertEquals(7, buf.array()[0].toInt())
        finalProvider.close()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(1, closes.get())
    }

    private open class Sink : UploadDataSink() {
        var error: Exception? = null
        override fun onReadError(exception: Exception) { error = exception }
        override fun onReadSucceeded(finalChunk: Boolean) = Unit
        override fun onRewindError(exception: Exception) { throw AssertionError(exception) }
        override fun onRewindSucceeded() = Unit
    }
}
