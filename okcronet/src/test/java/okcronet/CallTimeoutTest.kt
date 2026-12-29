package okcronet

import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okcronet.http.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CallTimeoutTest {
    private val request = Request.Builder().url("https://example.com").build()
    private val engine = TestEngine { FakeRequest(it, byteArrayOf(1)) }

    @Test
    fun defaultUnlimitedAndExpiredDeadlineOrPreCancellationSkipTheChain() {
        val client = CronetClient.Builder(TestEngine { error("unexpected network") }).build()
        assertEquals(0L, client.callTimeoutMillis)
        for (canceled in listOf(true, false)) {
            for (async in listOf(true, false)) {
                val call = client.newCall(request)
                if (canceled) call.cancel() else call.timeout().deadlineNanoTime(System.nanoTime() - 1)
                val failure = call.failure(async)
                if (canceled) assertEquals("Request canceled", failure.message)
                else assertTrue(failure is CronetTimeoutException)
                assertTrue(call.isCanceled)
                assertTrue(call.isExecuted)
                assertThrows(IllegalStateException::class.java) { call.execute() }
            }
        }
    }

    @Test
    fun earlierBudgetWinsOverAnOverflowingDurationOrDistantDeadline() {
        for (explicit in listOf(true, false)) {
            val timeout = if (explicit) Long.MAX_VALUE else 150L
            val client = CronetClient.Builder(engine).setReadTimeoutMillis(0).setCallTimeoutMillis(timeout).build()
            val call = client.newCall(request)
            call.timeout().deadline(if (explicit) 150 else 5000, TimeUnit.MILLISECONDS)
            call.execute().use {
                assertTrue(it.downloadControl!!.pause())
                assertThrows(CronetTimeoutException::class.java) { it.body!!.bytes() }
                assertTrue(call.isCanceled)
            }
        }
    }

    @Test
    fun earlyCloseAndEofEndTheWatchdogAndLateCancelIsIgnored() {
        val client = CronetClient.Builder(engine).setCallTimeoutMillis(100).build()
        val closed = client.newCall(request)
        closed.execute().close()
        val consumed = client.newCall(request)
        consumed.execute().use { it.body!!.bytes() }
        Thread.sleep(160)
        for (call in listOf(closed, consumed)) {
            call.cancel()
            assertFalse(call.isCanceled)
        }
    }

    @Test
    fun closingAnEarlierProceedDoesNotDisarmTheFinalBodyTimeout() {
        val client = CronetClient.Builder(engine).setCallTimeoutMillis(150).addInterceptor {
            it.proceed(it.request()).close()
            it.proceed(it.request())
        }.build()
        val call = client.newCall(request)
        call.execute().use {
            assertTrue(it.downloadControl!!.pause())
            assertThrows(CronetTimeoutException::class.java) { it.body!!.bytes() }
        }
        assertTrue(call.isCanceled)
    }

    @Test
    fun managedRedirectKeepsTheOriginalDeadlineUntilTheNextHopCompletes() {
        val hops = AtomicInteger()
        val redirect = TestEngine { callback ->
            val first = hops.incrementAndGet() == 1
            object : FakeRequest(callback, byteArrayOf(), Info(status = if (first) 307 else 200)) {
                override fun start() {
                    if (first) callback.onRedirectReceived(this, info, "/next")
                }
            }
        }
        val client = CronetClient.Builder(redirect).setCallTimeoutMillis(150).setReadTimeoutMillis(0).build()
        val call = client.newCall(request.newBuilder().header("Cookie", "a=b").build())
        assertTrue(call.failure(async = true) is CronetTimeoutException)
        assertEquals(2, hops.get())
        assertTrue(call.isCanceled)
    }

    @Test
    fun shortCircuitAndSwallowedCancellationAreCheckedBeforeDelivery() {
        for (timeout in listOf(true, false)) {
            val client = CronetClient.Builder(engine).setCallTimeoutMillis(if (timeout) 50L else 0L)
                .addInterceptor {
                    if (timeout) {
                        Thread.sleep(120)
                    } else {
                        it.call().cancel()
                        assertThrows(IOException::class.java) { it.proceed(it.request()) }
                    }
                    Response.Builder().requestParameter(request).urlResponseInfo(Info())
                        .body("replacement".toResponseBody()).build()
                }.build()
            val failure = client.newCall(request).failure(async = !timeout)
            if (timeout) assertTrue(failure is CronetTimeoutException)
            else assertEquals("Request canceled", failure.message)
        }
    }

    @Test
    fun prefetchingNetworkEofDoesNotFinishCallOrTriggerAnotherCallback() {
        val data = ByteArray(65536 + 12000)
        val network = CompletableFuture<FakeRequest>()
        val client = CronetClient.Builder(TestEngine { callback ->
            FakeRequest(callback, data).also { network.complete(it) }
        }).setCallTimeoutMillis(200).build()
        val call = client.newCall(request)
        val delivered = CompletableFuture<Response>()
        val failures = AtomicInteger()
        call.enqueue(TestCallback(failure = { failures.incrementAndGet() }, success = { delivered.complete(it) }))
        delivered.get(2, TimeUnit.SECONDS).use {
            val source = it.body!!.source()
            source.skip(65537)
            assertEquals(3, network.get().reads)
            assertTrue(it.downloadControl!!.pause())
            assertThrows(CronetTimeoutException::class.java) { source.readByteArray() }
            assertTrue(call.isCanceled)
            assertEquals(0, network.get().cancels)
        }
        assertEquals(0, failures.get())
    }

    @Test
    fun waitingForHeadersOrUploadHonorsCallTimeoutWithIdleLimitsDisabled() {
        val stalled = TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun start() = Unit
            }
        }
        val client = CronetClient.Builder(stalled).setCallTimeoutMillis(100)
            .setReadTimeoutMillis(0).setWriteTimeoutMillis(0).build()
        for (req in listOf(request, request.newBuilder().post("body".toRequestBody()).build())) {
            for (async in listOf(true, false)) {
                val call = client.newCall(req)
                assertTrue(call.failure(async) is CronetTimeoutException)
                assertTrue(call.isCanceled)
            }
        }
    }

    @Test
    fun interruptingHeaderWaitPreservesFlagAndCause() {
        val entered = CountDownLatch(1)
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun start() = entered.countDown()
            }
        }).setCallTimeoutMillis(5000).build()
        val call = client.newCall(request)
        val result = CompletableFuture<Pair<Throwable?, Boolean>>()
        val worker = Thread {
            val error = runCatching { call.execute().close() }.exceptionOrNull()
            result.complete(error to Thread.currentThread().isInterrupted)
        }.apply { start() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        val (error, interrupted) = result.get(2, TimeUnit.SECONDS)
        assertEquals(InterruptedIOException::class.java, error?.javaClass)
        assertTrue(interrupted)
        assertFalse(call.isCanceled)
    }

    private fun Call.failure(async: Boolean): IOException =
        assertThrows(IOException::class.java) { executeOrEnqueue(async).close() }
}

internal fun Call.executeOrEnqueue(async: Boolean): Response {
    if (!async) return execute()
    val result = CompletableFuture<Result<Response>>()
    enqueue(TestCallback(
        failure = { result.complete(Result.failure(it)) },
        success = { result.complete(Result.success(it)) }
    ))
    return result.get(3, TimeUnit.SECONDS).getOrThrow()
}
