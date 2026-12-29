package okcronet.download

import okcronet.Call
import okcronet.Callback
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.DownloadProgress
import okcronet.http.Request
import okcronet.http.Response
import org.chromium.net.CronetEngine
import org.chromium.net.UploadDataProvider
import org.chromium.net.UrlRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DownloadCallTest {
    private val bytes = ByteArray(3 * 65536 + 7) { it.toByte() }
    private val builder = Request.Builder().url("https://example.com/data")

    @Test
    fun cancelAll_reachesDeliveredBodiesButReleasesCompletedOnes() {
        val engine = TestEngine { FakeRequest(it, bytes) }
        val client = CronetClient.Builder(engine).build()
        val done = client.newCall(builder.build())
        done.execute().use { assertEquals(bytes.size, it.body!!.bytes().size) }
        val closed = client.newCall(builder.build())
        closed.execute().close()
        val sync = client.newCall(builder.build())
        val async = client.newCall(builder.build())
        val first = sync.execute()
        val second = async.awaitResponse()
        val control = second.downloadControl!!
        assertTrue(control.pause())
        client.cancelAll()
        assertFalse(done.isCanceled)
        assertFalse(closed.isCanceled)
        assertTrue(sync.isCanceled)
        assertTrue(async.isCanceled)
        assertFalse(control.isPaused)
        listOf(first, second).forEach {
            assertThrows(IOException::class.java) { it.body!!.source().readByte() }
            it.close()
        }
    }

    @Test
    fun callbacks_reportDeliveryInsteadOfPrefetchAndDoNotDoubleCountPeek() {
        val events = CopyOnWriteArrayList<DownloadProgress>()
        val first = CountDownLatch(1)
        val last = CountDownLatch(1)
        val engine = TestEngine { FakeRequest(it, bytes, Info(mapOf("content-length" to listOf(bytes.size.toString())))) }
        val client = CronetClient.Builder(engine)
            .addInterceptor { it.proceed(it.request().newBuilder().header("X-Test", "yes").build()) }
            .build()
        val request = builder.downloadProgress(Executor { it.run() }, 0) { _, event ->
            events += event
            first.countDown()
            if (event.bodyComplete) last.countDown()
        }.build()
        builder.downloadProgress(null)
        client.newCall(request).execute().use { response ->
            val control = response.downloadControl!!
            repeat(2) { response.peekBody(1).close() }
            assertTrue(first.await(3, TimeUnit.SECONDS))
            assertEquals(8192L, control.deliveredBytes)
            assertEquals(8192L, events.first().downloadedBytes)
            assertEquals(65536L, control.receivedBytes)
            val body = response.body!!.source()
            body.skip(65537)
            assertEquals(196608L, control.receivedBytes)
            assertEquals(73728L, control.deliveredBytes)
            assertFalse(events.any { it.bodyComplete })
            body.readByteArray()
        }
        assertTrue(last.await(3, TimeUnit.SECONDS))
        assertEquals(1, events.count { it.bodyComplete })
        assertTrue(events.all { it.totalBytes == bytes.size.toLong() })
        assertTrue(events.zipWithNext().all { (a, b) -> a.downloadedBytes <= b.downloadedBytes })
        assertEquals(bytes.size.toLong(), events.last().downloadedBytes)
    }

    @Test
    fun earlyClose_dropsPendingProgressAndDoesNotReportSuccess() {
        val events = AtomicInteger()
        val tasks = LinkedBlockingQueue<Runnable>()
        val request = builder.downloadProgress(Executor { tasks.add(it) }, 0) { _, _ ->
            events.incrementAndGet()
        }.build()
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, bytes) }).build()
        client.newCall(request).execute().use { it.body!!.source().readByte() }
        checkNotNull(tasks.poll(2, TimeUnit.SECONDS)).run()
        assertEquals(0, events.get())
    }

    @Test
    fun explicitCallDeadlineStillAppliesWhileResponsePaused() {
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, bytes) })
            .setCallTimeoutMillis(0).setReadTimeoutMillis(0).build()
        val call = client.newCall(builder.build())
        call.timeout().deadline(300, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            assertTrue(response.downloadControl!!.pause())
            assertThrows(CronetTimeoutException::class.java) { response.body!!.source().readByte() }
            assertTrue(call.isCanceled)
        }
    }

    @Test
    fun cancelAll_alsoCancelsQueuedRequestsBeforeTheyStart() {
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val networkCalls = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            networkCalls.incrementAndGet()
            FakeRequest(it, bytes)
        }).setCallbackExecutorService(executor).build()
        try {
            executor.execute { gate.await(3, TimeUnit.SECONDS) }
            val call = client.newCall(builder.build())
            val failure = CompletableFuture<IOException>()
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { failure.complete(e) }
                override fun onResponse(call: Call, response: Response) = error("Unexpected response")
            })
            client.cancelAll()
            gate.countDown()
            assertEquals("Request canceled", failure.get(2, TimeUnit.SECONDS).message)
            assertTrue(call.isCanceled)
            assertEquals(0, networkCalls.get())
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun headersTimeoutWithNoCallTimeout_cancelsBothExecutionModes() {
        val requests = CopyOnWriteArrayList<FakeRequest>()
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, bytes) {
                override fun start() = Unit
                override fun cancel() { cancels++ }
            }.also { requests.add(it) }
        }).setCallTimeoutMillis(0).setReadTimeoutMillis(80).build()
        assertThrows(CronetTimeoutException::class.java) { client.newCall(builder.build()).execute() }
        val failure = CompletableFuture<IOException>()
        client.newCall(builder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { failure.complete(e) }
            override fun onResponse(call: Call, response: Response) = error("unexpected response")
        })
        assertTrue(failure.get(2, TimeUnit.SECONDS) is CronetTimeoutException)
        assertEquals(listOf(1, 1), requests.map { it.cancels })
    }

    @Test
    fun interceptorFailureAfterProceed_releasesUndeliveredResponse() {
        val network = CompletableFuture<FakeRequest>()
        val engine = TestEngine { FakeRequest(it, bytes).also { request -> network.complete(request) } }
        val client = CronetClient.Builder(engine).addInterceptor {
            it.proceed(it.request())
            throw IOException("rejected response")
        }.build()
        val call = client.newCall(builder.build())
        assertThrows(IOException::class.java) { call.execute() }
        assertEquals(1, network.get(1, TimeUnit.SECONDS).cancels)
        client.cancelAll()
        assertFalse(call.isCanceled)
    }

    @Test
    fun callbackReadFailure_closesBodyWithoutCallingUserTwice() {
        val finished = CountDownLatch(1)
        val failures = AtomicInteger()
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, bytes) {
                override fun cancel() {
                    super.cancel()
                    finished.countDown()
                }
            }
        }).build()
        client.newCall(builder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { failures.incrementAndGet() }
            override fun onResponse(call: Call, response: Response) = throw IOException("user failure")
        })
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
    }

    private fun Call.awaitResponse(): Response {
        val result = CompletableFuture<Response>()
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { result.completeExceptionally(e) }
            override fun onResponse(call: Call, response: Response) { result.complete(response) }
        })
        return result.get(3, TimeUnit.SECONDS)
    }
}

internal class TestEngine(private val create: Builder.(UrlRequest.Callback) -> UrlRequest) : CronetEngine() {
    override fun newUrlRequestBuilder(
        url: String,
        callback: UrlRequest.Callback,
        executor: Executor
    ) = Builder(url, callback)

    inner class Builder(val url: String, private val listener: UrlRequest.Callback) : UrlRequest.Builder() {
        val headers = okcronet.http.Headers.Builder()
        var method = ""
        var upload: UploadDataProvider? = null
        var trafficStatsTag: Int? = null

        override fun build() = create(listener)
        override fun addHeader(name: String, value: String) = apply { headers.add(name, value) }
        override fun allowDirectExecutor() = this
        override fun disableCache() = this
        override fun setHttpMethod(method: String) = apply { this.method = method }
        override fun setPriority(priority: Int) = this
        override fun setTrafficStatsTag(tag: Int) = apply { trafficStatsTag = tag }
        override fun setUploadDataProvider(provider: UploadDataProvider, executor: Executor) = apply {
            upload = provider
        }
    }

    override fun getVersionString() = "test"
    override fun shutdown() = Unit
    override fun startNetLogToFile(fileName: String, logAll: Boolean) = Unit
    override fun stopNetLog() = Unit
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getGlobalMetricsDeltas() = byteArrayOf()
    override fun openConnection(url: URL) = error("unexpected connection")
    override fun createURLStreamHandlerFactory() = error("unexpected handler")
}
