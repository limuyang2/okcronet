package io.github.limuyang2.okcronet

import okcronet.Call
import okcronet.Callback
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.Response
import okio.BufferedSink
import org.chromium.net.CronetEngine
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import org.chromium.net.UrlRequest
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UploadCancellationTest {
    @Test
    fun execute_cancelBeforeFirstByte_releasesUpload() {
        checkCancellation(async = false)
    }

    @Test
    fun enqueue_cancelBeforeFirstByte_releasesUpload() {
        checkCancellation(async = true)
    }

    @Test
    fun cancelFourBlockedUploads_releasesWorkersForNextUpload() {
        val started = CountDownLatch(4)
        val stopped = CountDownLatch(4)
        val release = CountDownLatch(1)
        val running = mutableListOf<Call>()
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = 1L
            override fun writeTo(sink: BufferedSink) {
                started.countDown()
                try {
                    release.await()
                } finally {
                    stopped.countDown()
                }
            }
        }
        val request = Request.Builder().url("https://example.com").post(body).build()
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = error("Unexpected response")
        }
        val executor = Executors.newFixedThreadPool(5)
        fun call(engine: DeferredCloseEngine, req: Request): Call =
            CronetClient.Builder(engine).setCallbackExecutorService(executor)
                .setCallTimeoutMillis(0).setWriteTimeoutMillis(0).build().newCall(req)
        try {
            val engines = List(4) { DeferredCloseEngine() }
            for (engine in engines) {
                val upload = call(engine, request)
                running.add(upload)
                upload.enqueue(callback)
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val nextEngine = DeferredCloseEngine()
            val next = call(nextEngine, request.newBuilder().post(object : RequestBody() {
                override fun contentType() = null
                override fun length() = 1L
                override fun writeTo(sink: BufferedSink) {
                    sink.writeByte(1)
                }
            }).build())
            next.enqueue(callback)
            running.forEach { it.cancel() }
            running.add(next)
            assertTrue(stopped.await(3, TimeUnit.SECONDS))
            engines.forEach { assertTrue(it.readResult.get(3, TimeUnit.SECONDS) is IOException) }
            assertEquals(null, nextEngine.readResult.get(3, TimeUnit.SECONDS))
        } finally {
            running.forEach { it.cancel() }
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun slowFixedBody_timesOutOnBothCallPaths() {
        for (async in listOf(false, true)) {
            checkCancellation(async, length = 1L, timeoutMillis = 300)
        }
    }

    @Test
    fun smallFixedBody_cancelBeforeFirstByte_releasesUpload() {
        checkCancellation(async = false, length = 1L)
        checkCancellation(async = true, length = 1L)
    }

    private fun checkCancellation(async: Boolean, length: Long = -1L, timeoutMillis: Long = 0) {
        val engine = DeferredCloseEngine()
        val executor = Executors.newSingleThreadExecutor()
        val client = CronetClient.Builder(engine)
            .setCallbackExecutorService(executor)
            .setCallTimeoutMillis(0)
            .setWriteTimeoutMillis(timeoutMillis)
            .build()
        val writing = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = length
            override fun writeTo(sink: BufferedSink) {
                try {
                    writing.countDown()
                    release.await()
                } finally {
                    stopped.countDown()
                }
            }
        }
        val call = client.newCall(Request.Builder().url("https://example.com").post(body).build())
        val result = CompletableFuture<Throwable?>()
        try {
            if (async) {
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        result.complete(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                        result.complete(null)
                    }
                })
            } else {
                executor.execute {
                    result.complete(runCatching { call.execute().close() }.exceptionOrNull())
                }
            }

            assertTrue("Writer never started", writing.await(3, TimeUnit.SECONDS))
            if (timeoutMillis > 0) {
                // The engine never reports a transport failure after an upload read error.
                val error = result.get(3, TimeUnit.SECONDS)
                assertTrue(error is CronetTimeoutException && error.cause is TimeoutException)
                assertTrue(engine.readResult.get(3, TimeUnit.SECONDS)?.cause is TimeoutException)
            } else {
                call.cancel()
                assertEquals("Request canceled", result.get(3, TimeUnit.SECONDS)?.message)
            }
            assertTrue("Writer still waiting", stopped.await(3, TimeUnit.SECONDS))
            assertTrue(engine.readResult.get(3, TimeUnit.SECONDS) is IOException)
        } finally {
            release.countDown()
            call.cancel()
            executor.shutdownNow()
        }
    }

    // Model Cronet delivering onCanceled() while deferring provider.close() until the
    // outstanding read returns. Closing it in cancel() would mask a stuck producer.
    private class DeferredCloseEngine : CronetEngine() {
        val readResult = CompletableFuture<Exception?>()

        override fun newUrlRequestBuilder(
            url: String,
            callback: UrlRequest.Callback,
            executor: Executor
        ): UrlRequest.Builder = object : UrlRequest.Builder() {
            private lateinit var provider: UploadDataProvider
            private lateinit var uploadExecutor: Executor

            override fun setUploadDataProvider(provider: UploadDataProvider, executor: Executor) = apply {
                this.provider = provider
                uploadExecutor = executor
            }

            override fun build(): UrlRequest = object : UrlRequest() {
                override fun start() {
                    uploadExecutor.execute {
                        provider.use { it.read(uploadSink, ByteBuffer.allocateDirect(32)) }
                    }
                }

                override fun cancel() {
                    executor.execute { callback.onCanceled(this, null) }
                }

                override fun isDone() = readResult.isDone
                override fun followRedirect() = error("Unexpected redirect")
                override fun read(buffer: ByteBuffer) = error("Unexpected response")
                override fun getStatus(listener: StatusListener) = error("Unexpected status query")
            }

            override fun addHeader(name: String, value: String) = this
            override fun allowDirectExecutor() = this
            override fun disableCache() = this
            override fun setHttpMethod(method: String) = this
            override fun setPriority(priority: Int) = this
        }

        private val uploadSink = object : UploadDataSink() {
            override fun onReadError(exception: Exception) {
                readResult.complete(exception)
            }

            override fun onReadSucceeded(finalChunk: Boolean) {
                readResult.complete(null)
            }

            override fun onRewindError(exception: Exception) = error("Unexpected rewind")
            override fun onRewindSucceeded() = error("Unexpected rewind")
        }

        override fun getVersionString() = "test"
        override fun shutdown() = Unit
        override fun startNetLogToFile(fileName: String, logAll: Boolean) = Unit
        override fun stopNetLog() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getGlobalMetricsDeltas() = byteArrayOf()
        override fun openConnection(url: URL) = error("Unexpected connection")
        override fun createURLStreamHandlerFactory() = error("Unexpected URL handler")
    }
}
