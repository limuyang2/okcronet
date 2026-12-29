package okcronet.upload

import okcronet.CronetClient
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Request
import okcronet.http.RequestBody
import okio.BufferedSink
import org.chromium.net.UploadDataSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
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
    fun postReplaysOneShotBodyAndProgressUntil303DropsTheUpload() {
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
    fun cancelWhileRewindWaitsForAProducerWakesBothSides() {
        val writing = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        val redirect = CountDownLatch(1)
        val body = object : RequestBody() {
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
            assertTrue(result.get(2, TimeUnit.SECONDS) is IOException)
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            assertTrue(read.get(2, TimeUnit.SECONDS) is IOException)
        } finally {
            call.cancel()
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

    private class Sink : UploadDataSink() {
        var error: Exception? = null
        override fun onReadError(exception: Exception) { error = exception }
        override fun onReadSucceeded(finalChunk: Boolean) = Unit
        override fun onRewindError(exception: Exception) = throw AssertionError(exception)
        override fun onRewindSucceeded() = Unit
    }
}
