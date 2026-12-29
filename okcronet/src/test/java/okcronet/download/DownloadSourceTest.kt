package okcronet.download

import okcronet.ResponseCallback
import okcronet.SourceCallback
import okcronet.CronetTimeoutException
import okcronet.http.Cookie
import okcronet.http.CookieJar
import okcronet.http.HttpUrl
import okcronet.SourceCallback.Companion.writeTo
import okcronet.http.Request
import okio.Buffer
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.chromium.net.CronetException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DownloadSourceTest {
    private val request = Request.Builder().url("https://example.com/data").build()

    @Test
    fun zeroReadDoesNotTouchCronetAndSmallReadsKeepTheRemainder() {
        val bytes = ByteArray(131073) { it.toByte() }
        val callback = SourceCallback(1000)
        val network = FakeRequest(callback, bytes)
        network.start()
        val buffer = Buffer()
        val source = callback.source
        assertEquals(0L, source.read(buffer, 0))
        assertEquals(0, network.reads)
        assertEquals(1L, source.read(buffer, 1))
        assertEquals(1, network.reads)
        assertEquals(65535L, source.read(buffer, Long.MAX_VALUE))
        assertEquals(1, network.reads)
        while (source.read(buffer, 1023) != -1L) {
            assertTrue(network.reads <= 4)
        }
        assertEquals(-1L, source.read(buffer, 1))
        assertArrayEquals(bytes, buffer.readByteArray())
        assertEquals(4, network.reads)
        assertEquals(2, network.buffers.size)
    }

    @Test
    fun decodedResponseHasUnknownLengthAndRetainsRawHeaders() {
        val callback = ResponseCallback(request, 1000, null, true)
        val bytes = ByteArray(4096) { 42 }
        val headers = mapOf("Content-Encoding" to listOf("gzip"), "Content-Length" to listOf("37"))
        FakeRequest(callback, bytes, Info(headers)).start()
        callback.response.use {
            assertEquals(-1L, it.body!!.contentLength())
            assertEquals("37", it.headers["Content-Length"])
            assertArrayEquals(bytes, it.body!!.bytes())
        }
    }

    @Test
    fun repeatedResponseAndPeekShareOneBuffer() {
        val callback = ResponseCallback(request, 1000, null, true)
        val bytes = "hello world".toByteArray()
        FakeRequest(callback, bytes, maxChunk = 3).start()
        val response = callback.response
        assertEquals("hello", response.peekBody(5).string())
        assertEquals("hello", callback.response.peekBody(5).string())
        assertSame(response.body!!.source(), callback.response.body!!.source())
        assertEquals("hello world", response.body!!.string())
    }

    @Test
    fun noReadBeforeDemand_andWriteToReusesTheSameSource() {
        val callback = SourceCallback(1000)
        val data = ByteArray(96 * 1024) { it.toByte() }
        val network = FakeRequest(callback, data, maxChunk = 16384)
        network.start()
        assertSame(callback.sourceFuture.get(), callback.source)
        assertEquals(0, network.reads)
        val output = ByteArrayOutputStream()
        callback.writeTo(output)
        assertArrayEquals(data, output.toByteArray())
        assertEquals(0, network.cancels)
        callback.source.close()
        assertEquals(0, network.cancels)
    }

    @Test
    fun cookiesAreSavedAwayFromNetworkEvenWhenBodyIsNotRead() {
        val caller = Thread.currentThread()
        val saved = CountDownLatch(1)
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            override fun save(url: HttpUrl, cookies: List<Cookie>) {
                if (Thread.currentThread() !== caller && cookies.single().name == "sample") {
                    saved.countDown()
                }
            }
        }
        val callback = ResponseCallback(request, 2000, jar, true)
        val network = FakeRequest(callback, byteArrayOf(), Info(mapOf("set-cookie" to listOf("sample=ok"))))
        network.start()
        callback.response.close()
        assertTrue(saved.await(2, TimeUnit.SECONDS))
        assertEquals(0, network.reads)
    }

    @Test
    fun writeToAfterPeek_includesTheBufferedPrefix() {
        val callback = ResponseCallback(request, 1000, null, true)
        val bytes = ByteArray(32768) { it.toByte() }
        FakeRequest(callback, bytes).start()
        callback.response.peekBody(7).close()
        val output = ByteArrayOutputStream()
        callback.writeTo(output)
        assertArrayEquals(bytes, output.toByteArray())
    }

    @Test
    fun singleInFlightRead_andNoThirdBufferAtAnyTime() {
        val callback = SourceCallback(1000)
        val data = ByteArray(1024 * 1024 + 7) { it.toByte() }
        val network = FakeRequest(callback, data)
        network.start()
        val out = Buffer()
        val control = callback.downloadControl!!
        while (callback.source.read(out, 997) >= 0L) {
            assertTrue(control.receivedBytes - control.deliveredBytes <= 131072L)
            assertTrue(network.buffers.size <= 2)
        }
        assertEquals(2, network.buffers.size)
        assertArrayEquals(data, out.readByteArray())
    }

    @Test
    fun bodyReadTimeout_isConfigurableThroughOkio() {
        val callback = SourceCallback(0)
        val network = HeldRequest(callback)
        network.start()
        callback.source.timeout().timeout(30, TimeUnit.MILLISECONDS)
        assertThrows(CronetTimeoutException::class.java) { callback.source.read(Buffer(), 1) }
        assertEquals(1, network.cancels)
    }

    @Test
    fun closeWithoutReading_cancelsOnce() {
        val callback = ResponseCallback(request, 1000, null, true)
        val network = FakeRequest(callback, ByteArray(32))
        network.start()
        callback.response.close()
        callback.response.close()
        assertEquals(0, network.reads)
        assertEquals(1, network.cancels)
    }

    @Test
    fun headAndNotModifiedDoNotExposeResourceLengthAsBodyLength() {
        for (code in listOf(200, 304)) {
            val req = if (code == 200) request.newBuilder().head().build() else request
            val callback = ResponseCallback(req, 500, null, true)
            val info = Info(mapOf("Content-Length" to listOf("4000")), code)
            FakeRequest(callback, byteArrayOf(), info).start()
            assertEquals(0L, callback.response.body!!.contentLength())
            assertEquals(0, callback.response.body!!.bytes().size)
        }
    }

    @Test
    fun cancelAfterNetworkEof_discardsPrefetchedTailAndReleasesOnce() {
        val callback = SourceCallback(0)
        val network = FakeRequest(callback, ByteArray(65540))
        var ended = 0
        callback.onBodyEnd = { ended++ }
        network.start()
        val source = callback.source
        val sink = Buffer()
        assertEquals(65536L, source.read(sink, 65536))
        assertEquals(1L, source.read(sink, 1))
        assertEquals(3, network.reads)
        assertEquals(0, ended)
        assertTrue(callback.downloadControl!!.pause())
        callback.abort(IOException("canceled"))
        assertThrows(IOException::class.java) { source.read(sink, 1) }
        source.close()
        callback.onCanceled(network, network.info)
        assertEquals(1, ended)
        assertEquals(65537L, sink.size)
        assertEquals(0, network.cancels)
    }

    @Test
    fun uploadTimeIsSeparateFromResponseHeaderTimeout() {
        val callback = SourceCallback(100)
        val supplied = callback.waitForUpload(0)
        val waiting = CountDownLatch(1)
        val task = FutureTask {
            waiting.countDown()
            runCatching { callback.urlResponseInfo }.exceptionOrNull()
        }
        Thread(task).start()
        assertTrue(waiting.await(2, TimeUnit.SECONDS))
        try {
            assertThrows(TimeoutException::class.java) { task.get(200, TimeUnit.MILLISECONDS) }
        } finally {
            supplied(true)
        }
        assertTrue(task.get(2, TimeUnit.SECONDS) is CronetTimeoutException)
        assertTrue(callback.sourceFuture.isDone)
    }

    @Test
    fun lateHeadersAfterTimeout_areCanceledAndBothFuturesFail() {
        val callback = SourceCallback(35)
        val network = FakeRequest(callback, byteArrayOf(1))
        assertThrows(CronetTimeoutException::class.java) { callback.source }
        network.start()
        assertThrows(CronetTimeoutException::class.java) { callback.urlResponseInfo }
        assertEquals(1, network.cancels)
        assertEquals(0, network.reads)
    }

    @Test
    fun inlinePrefetchFailure_isDeliveredOnlyAfterTheCompletePrefix() {
        val callback = SourceCallback(300)
        val bytes = ByteArray(131072) { it.toByte() }
        val cause = object : CronetException("transport", null) {}
        val network = object : FakeRequest(callback, bytes) {
            override fun read(target: ByteBuffer) {
                if (reads == 2) callback.onFailed(this, info, cause) else super.read(target)
            }
        }
        network.start()
        val buffer = Buffer()
        assertEquals(65536L, callback.source.read(buffer, Long.MAX_VALUE))
        assertEquals(1L, callback.source.read(buffer, 1))
        assertEquals(65535L, callback.source.read(buffer, Long.MAX_VALUE))
        assertArrayEquals(bytes, buffer.readByteArray())
        repeat(2) {
            assertSame(cause, assertThrows(IOException::class.java) { callback.source.read(buffer, 1) })
        }
        assertEquals(0, network.cancels)
    }

    @Test
    fun inlinePrefetchSuccess_keepsFrontUntilConsumed() {
        val callback = SourceCallback(300)
        val network = FakeRequest(callback, ByteArray(65540))
        network.start()
        val out = Buffer()
        callback.source.read(out, 65536)
        assertEquals(1L, callback.source.read(out, 1))
        assertEquals(3, network.reads)
        assertEquals(3L, callback.source.read(out, 10))
        assertEquals(-1L, callback.source.read(out, 10))
        assertEquals(-1L, callback.source.read(out, 10))
        assertEquals(65540L, out.size)
    }

    @Test
    fun pauseWithReadInFlight_freezesIdleBudgetAndDoesNotIssueAnotherRead() {
        val callback = SourceCallback(120)
        val network = HeldRequest(callback)
        network.start()
        val control = callback.downloadControl!!
        val buffer = Buffer()
        val result = FutureTask { callback.source.read(buffer, 4) }
        Thread(result).start()
        assertTrue(network.submitted.await(2, TimeUnit.SECONDS))
        assertTrue(control.pause())
        assertFalse(control.pause())
        network.complete()
        assertThrows(TimeoutException::class.java) { result.get(230, TimeUnit.MILLISECONDS) }
        assertEquals(4L, control.receivedBytes)
        assertEquals(0L, control.deliveredBytes)
        assertEquals(1, network.reads)
        assertTrue(control.resume())
        assertEquals(4L, result.get(2, TimeUnit.SECONDS))
        assertEquals("data", buffer.readUtf8())
        assertEquals(4L, control.deliveredBytes)
        callback.source.close()
    }

    @Test
    fun absoluteDeadline_expiresWhilePaused() {
        val callback = SourceCallback(0)
        val network = HeldRequest(callback)
        network.start()
        callback.downloadControl!!.pause()
        callback.source.timeout().deadline(40, TimeUnit.MILLISECONDS)
        assertThrows(CronetTimeoutException::class.java) { callback.source.read(Buffer(), 1) }
        assertEquals(0, network.reads)
        assertEquals(1, network.cancels)
    }

    @Test
    fun failureWhilePaused_wakesReadAndPreservesError() {
        val callback = SourceCallback(0)
        val network = HeldRequest(callback)
        network.start()
        val read = FutureTask { runCatching { callback.source.read(Buffer(), 4) }.exceptionOrNull() }
        Thread(read).start()
        assertTrue(network.submitted.await(2, TimeUnit.SECONDS))
        callback.downloadControl!!.pause()
        val failure = object : CronetException("connection lost", null) {}
        callback.onFailed(network, network.info, failure)
        assertSame(failure, read.get(2, TimeUnit.SECONDS))
        assertFalse(callback.downloadControl!!.isPaused)
    }

    @Test
    fun timeoutAndLateCallback_doNotRecycleOrDeliverPendingBuffer() {
        val callback = SourceCallback(50)
        val network = HeldRequest(callback)
        network.start()
        val source = callback.source
        val timeout = assertThrows(CronetTimeoutException::class.java) { source.read(Buffer(), 5) }
        network.complete()
        assertSame(timeout, assertThrows(IOException::class.java) { source.read(Buffer(), 5) })
        assertEquals(0L, callback.downloadControl!!.receivedBytes)
        assertEquals(1, network.cancels)
    }

    @Test
    fun interruptionIsDistinctFromTimeout() {
        val callback = SourceCallback(0)
        val network = HeldRequest(callback)
        network.start()
        val task = FutureTask {
            val e = runCatching { callback.source.read(Buffer(), 8) }.exceptionOrNull()
            e?.javaClass == InterruptedIOException::class.java && Thread.currentThread().isInterrupted
        }
        val thread = Thread(task).apply { start() }
        assertTrue(network.submitted.await(2, TimeUnit.SECONDS))
        thread.interrupt()
        assertTrue(task.get(2, TimeUnit.SECONDS))
        assertEquals(1, network.cancels)
    }

    @Test
    fun closeDuringRead_wakesWithoutWaitingForACronetCallback() {
        val callback = SourceCallback(0)
        val network = HeldRequest(callback)
        network.start()
        val source = callback.source
        val task = FutureTask { runCatching { source.read(Buffer(), 8) }.exceptionOrNull() }
        Thread(task).start()
        assertTrue(network.submitted.await(2, TimeUnit.SECONDS))
        source.close()
        assertTrue(task.get(2, TimeUnit.SECONDS) is IOException)
        network.complete()
        source.close()
        assertEquals(1, network.cancels)
    }

    @Test
    fun disabledRedirectPublishesHeadersAndEmptyBody() {
        val callback = ResponseCallback(request, 100, null, false)
        val network = FakeRequest(callback, byteArrayOf())
        callback.onRedirectReceived(network, Info(mapOf("Content-Length" to listOf("17")), 302), "https://example.com/b")
        assertTrue(callback.sourceFuture.isDone)
        assertEquals(302, callback.response.code)
        assertEquals(0, callback.response.body!!.bytes().size)
        assertEquals(1, network.cancels)
        assertEquals(0, network.reads)
    }
}

private class HeldRequest(callback: SourceCallback) : FakeRequest(callback, byteArrayOf()) {
    val submitted = CountDownLatch(1)
    private lateinit var held: ByteBuffer
    override fun read(target: ByteBuffer) {
        reads++
        held = target
        submitted.countDown()
    }
    fun complete() {
        held.put("data".toByteArray())
        callback.onReadCompleted(this, info, held)
    }
    override fun cancel() {
        cancels++
    }
}

internal open class Info(
    private val headers: Map<String, List<String>> = emptyMap(),
    private val status: Int = 200,
    private val address: String = "https://example.com/data",
    private val cached: Boolean = false,
    var received: Long = 0
) : UrlResponseInfo() {
    override fun getHttpStatusCode() = status
    override fun getUrl() = address
    override fun getHttpStatusText() = "OK"
    override fun getNegotiatedProtocol() = "h2"
    override fun getProxyServer() = ""
    override fun getReceivedByteCount() = received
    override fun getAllHeadersAsList() = headers.flatMap { (name, values) ->
        values.map { java.util.AbstractMap.SimpleEntry(name, it) as MutableMap.MutableEntry<String, String> }
    }
    override fun getUrlChain() = listOf(url)
    override fun getAllHeaders() = headers
    override fun wasCached() = cached
}

internal open class FakeRequest(
    val callback: UrlRequest.Callback,
    private val bytes: ByteArray,
    val info: Info = Info(),
    private val maxChunk: Int = Int.MAX_VALUE
) : UrlRequest() {
    private var offset = 0
    var reads = 0
    var cancels = 0
    val buffers = mutableListOf<ByteBuffer>()
    override fun start() = callback.onResponseStarted(this, info)
    override fun followRedirect(): Unit = error("Unexpected redirect")
    override fun getStatus(listener: StatusListener) = Unit
    override fun isDone() = cancels > 0
    override fun read(target: ByteBuffer) {
        check(target.isDirect && target.hasRemaining())
        if (buffers.none { it === target }) buffers += target
        reads++
        if (offset == bytes.size) {
            callback.onSucceeded(this, info)
        } else {
            val n = minOf(target.remaining(), bytes.size - offset, maxChunk)
            target.put(bytes, offset, n)
            offset += n
            callback.onReadCompleted(this, info, target)
        }
    }
    override fun cancel() {
        cancels++
        callback.onCanceled(this, info)
    }
}
