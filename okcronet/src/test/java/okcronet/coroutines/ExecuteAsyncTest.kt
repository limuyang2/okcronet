package okcronet.coroutines

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okcronet.Call
import okcronet.Callback
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.Dispatcher
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.ResponseBody
import okio.Buffer
import org.chromium.net.CronetEngine
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Modifier
import java.net.URL
import kotlin.coroutines.Continuation
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

@OptIn(ExperimentalCoroutinesApi::class)
class ExecuteAsyncTest {
    private val request = Request.Builder().url("https://example.com/").build()
    private val tasks = ArrayDeque<Runnable>()
    private val executor = object : ExecutorService by Executors.newSingleThreadExecutor() {
        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }
    }
    private val dispatcher = Dispatcher(executor).apply { maxRequests = 1 }

    @Test
    fun successfulAndErrorResponsesTransferOwnershipToCaller() = runTest {
        for (code in listOf(200, 404)) {
            val body = CountingBody()
            val response = response(body, code)
            val call = call { response }
            val result = async { call.awaitResponse() }
            runCurrent()
            tasks.removeFirst().run()
            result.await().use {
                assertSame(response, it)
                assertEquals(0, body.closes)
                assertEquals(code, it.code)
            }
            assertEquals(1, body.closes)
            assertEquals(0, call.cancels)
        }
    }

    @Test
    fun deprecatedExecuteAsyncDelegatesToAwaitResponse() = runTest {
        val body = CountingBody()
        val response = response(body, 200)
        val call = call { response }
        @Suppress("DEPRECATION")
        val result = async { call.executeAsync() }
        runCurrent()
        tasks.removeFirst().run()
        result.await().use {
            assertSame(response, it)
            assertEquals(0, body.closes)
        }
        assertEquals(1, body.closes)
    }

    @Test
    fun deprecatedExecuteAsyncKeepsBinaryFacadeSignature() {
        val facade = Class.forName("okcronet.coroutines.ExecuteAsyncKt")
        val method = facade.getDeclaredMethod("executeAsync", Call::class.java, Continuation::class.java)
        assertTrue(Modifier.isPublic(method.modifiers))
        assertTrue(Modifier.isStatic(method.modifiers))
        assertTrue(Modifier.isFinal(method.modifiers))
        assertEquals(Any::class.java, method.returnType)
    }

    @Test
    fun preCanceledCoroutineCancelsUnusedCallWithoutEnqueueing() = runTest {
        val call = call { error("unexpected execution") }
        val job = launch {
            cancel()
            call.awaitResponse()
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(call.isCanceled)
        assertEquals(1, call.cancels)
        assertFalse(call.isExecuted)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun cancellationRemovesQueuedCallAndToleratesLateFailureFromRunningCall() = runTest {
        val running = call { error("canceled") }
        val queued = call { error("canceled") }
        val first = launch { running.awaitResponse() }
        val second = launch { queued.awaitResponse() }
        runCurrent()
        assertEquals(1, dispatcher.queuedCallsCount())
        second.cancelAndJoin()
        assertEquals(0, dispatcher.queuedCallsCount())
        assertTrue(queued.isCanceled)
        assertEquals(1, queued.cancels)
        first.cancelAndJoin()
        assertTrue(running.isCanceled)
        assertEquals(1, running.cancels)
        tasks.removeFirst().run()
        assertEquals(1, running.failures)
        assertEquals(0, dispatcher.runningCallsCount())
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun cancellationBetweenResponseAndDispatchClosesOnlyUndeliveredBodies() = runTest {
        for (body in listOf(null, CountingBody(), CountingBody(IOException("close")))) {
            val call = PendingCall(call { error("unexpected request") })
            val result = launch(StandardTestDispatcher(testScheduler)) {
                call.awaitResponse()
                error("response delivered")
            }
            runCurrent()
            call.respond(response(body))
            assertEquals(0, body?.closes ?: 0)
            val cause = CancellationException("canceled before dispatch")
            result.cancel(cause)
            runCurrent()
            assertTrue(result.isCancelled)
            assertTrue(call.isCanceled)
            if (body != null) assertEquals(1, body.closes)
            assertEquals(listOfNotNull(body?.failure), cause.suppressed.toList())
        }
    }

    @Test
    fun cancellationBeforeLateResponseClosesItOnce() = runTest {
        val body = CountingBody()
        val call = PendingCall(call { error("unexpected request") })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { call.awaitResponse() }
        job.cancelAndJoin()
        call.respond(response(body))
        assertEquals(1, body.closes)
        assertTrue(call.isCanceled)
    }

    @Test
    fun ioFailureTimeoutAndExternalCancellationReachTheAwaiter() = runTest {
        val failure = IOException("network")
        val failed = call { throw failure }
        val result = async { runCatching { failed.awaitResponse() } }
        runCurrent()
        tasks.removeFirst().run()
        val network = result.await().exceptionOrNull()
        assertTrue(network is IOException)
        assertEquals(failure.message, network?.message)

        val timed = call { error("expired") }
        timed.timeout().deadlineNanoTime(System.nanoTime() - 1)
        val timeout = async { runCatching { timed.awaitResponse() } }
        runCurrent()
        tasks.removeFirstOrNull()?.run()
        assertTrue(timeout.await().exceptionOrNull() is CronetTimeoutException)
        assertTrue(timed.isCanceled)

        val canceled = call { error("canceled") }
        val external = async { runCatching { canceled.awaitResponse() } }
        runCurrent()
        canceled.cancel()
        tasks.removeFirst().run()
        val error = external.await().exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("Request canceled", error?.message)
    }

    @Test
    fun repeatedExecutionFailsBeforeRegisteringCancellation() = runTest {
        val call = call { response(CountingBody()) }
        val result = async { call.awaitResponse() }
        runCurrent()
        val failure = runCatching { call.awaitResponse() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Already Executed", failure?.message)
        assertEquals(0, call.cancels)
        tasks.removeFirst().run()
        result.await().close()
    }

    @Test
    fun executorRejectionPropagatesAsIoFailure() = runTest {
        val rejected = Dispatcher(Executors.newSingleThreadExecutor().apply { shutdown() })
        val call = call(rejected) { error("rejected") }
        val error = runCatching { call.awaitResponse() }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(generateSequence(error) { it.cause }.any { it is RejectedExecutionException })
        assertEquals(1, call.failures)
        assertEquals(0, rejected.runningCallsCount())
    }

    @Test
    fun unconfinedConsumerFailureClosesOnceAndDoesNotBecomeASecondCallback() = runTest {
        for (failure in listOf(IOException("read"), RuntimeException("consume"))) {
            val body = CountingBody()
            val call = call { response(body) }
            supervisorScope {
                val result = async(Dispatchers.Unconfined) {
                    call.awaitResponse().use { throw failure }
                }
                tasks.removeFirst().run()
                val error = runCatching { result.await() }.exceptionOrNull()
                assertTrue(generateSequence(error) { it.cause }.any { it === failure })
            }
            assertEquals(1, body.closes)
            assertEquals(1, call.responses)
            assertEquals(0, call.failures)
        }
    }

    private fun call(dispatcher: Dispatcher = this.dispatcher, result: () -> Response): RecordingCall {
        val client = CronetClient.Builder(engine).setDispatcher(dispatcher)
            .addInterceptor { result() }.build()
        return RecordingCall(client.newCall(request))
    }

    private class PendingCall(call: Call) : Call by call {
        private lateinit var callback: Callback
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        fun respond(response: Response) = callback.onResponse(this, response)
    }

    private class RecordingCall(private val call: Call) : Call by call {
        var responses = 0
        var failures = 0
        var cancels = 0

        override fun cancel() {
            cancels++
            call.cancel()
        }

        override fun enqueue(responseCallback: Callback) {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    failures++
                    responseCallback.onFailure(call, e)
                }

                override fun onResponse(call: Call, response: Response) {
                    responses++
                    responseCallback.onResponse(call, response)
                }
            })
        }
    }

    private class CountingBody(val failure: Throwable? = null) : ResponseBody() {
        var closes = 0
        override fun contentType() = null
        override fun contentLength() = 0L
        override fun source() = Buffer()
        override fun close() {
            closes++
            failure?.let { throw it }
        }
    }

    private fun response(body: ResponseBody?, status: Int = 200) = Response.Builder()
        .requestParameter(request).body(body).urlResponseInfo(object : UrlResponseInfo() {
            override fun getHttpStatusCode() = status
            override fun getUrl() = request.url.toString()
            override fun getUrlChain() = listOf(url)
            override fun getHttpStatusText() = ""
            override fun getNegotiatedProtocol() = "h2"
            override fun getProxyServer() = ""
            override fun getReceivedByteCount() = 0L
            override fun getAllHeadersAsList() = emptyList<MutableMap.MutableEntry<String, String>>()
            override fun getAllHeaders() = emptyMap<String, List<String>>()
            override fun wasCached() = false
        }).build()

    private val engine = object : CronetEngine() {
        override fun newUrlRequestBuilder(url: String, callback: UrlRequest.Callback, executor: Executor) =
            error("unexpected request")
        override fun getVersionString() = "test"
        override fun shutdown() = Unit
        override fun startNetLogToFile(fileName: String, logAll: Boolean) = Unit
        override fun stopNetLog() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getGlobalMetricsDeltas() = byteArrayOf()
        override fun openConnection(url: URL) = error("unexpected connection")
        override fun createURLStreamHandlerFactory() = error("unexpected handler")
    }
}
