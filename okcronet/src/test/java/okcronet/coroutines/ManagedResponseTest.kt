package okcronet.coroutines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.HttpStatusException
import okcronet.TimeoutPhase
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Request
import okcronet.sse.eventSourceFlow
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ManagedResponseTest {
    private val request = Request.Builder().url("https://example.com/stream").build()
    private val errorInfo = Info(mapOf(
        "Retry-After" to listOf("15"),
        "X-Request-ID" to listOf("abc")
    ), status = 429)

    @Test
    fun managedCallAcceptsAllStatusesAndClosesUnreadResponseOnReturnAndFailure() {
        val calls = mutableListOf<FakeRequest>()
        val client = CronetClient.Builder(TestEngine {
            FakeRequest(it, "error".toByteArray(), errorInfo).also(calls::add)
        }).build()
        val caller = Thread.currentThread()
        val code = runBlocking {
            client.awaitResponse(request) {
                assertNotSame(caller, Thread.currentThread())
                it.code
            }
        }
        assertEquals(429, code)
        val failure = IllegalStateException("conversion")
        val conversion = client.newCall(request)
        val observed = assertThrows(IllegalStateException::class.java) {
            runBlocking { conversion.awaitResponse { throw failure } }
        }
        assertTrue(generateSequence<Throwable>(observed) { it.cause }.any { it === failure })
        assertEquals(listOf(1, 1), calls.map { it.cancels })
        assertFalse(conversion.isCanceled)
    }

    @Test
    fun shortcutsReadSuccessfulBodiesAndRespectDeclaredCharset() = runBlocking {
        val info = Info(mapOf("Content-Type" to listOf("text/plain; charset=iso-8859-1")))
        val bytes = "café".toByteArray(Charsets.ISO_8859_1)
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, bytes, info) }).build()
        assertEquals("café", client.newCall(request).awaitString())
        assertArrayEquals(bytes, client.newCall(request).awaitBytes())
        assertArrayEquals(bytes, client.newCall(request).awaitByteString().toByteArray())
    }

    @Test
    fun httpErrorsKeepHeadersAndOptInBoundedBytesForAllReaders() {
        val calls = mutableListOf<FakeRequest>()
        val client = CronetClient.Builder(TestEngine {
            FakeRequest(it, "too many".toByteArray(), errorInfo, maxChunk = 1).also(calls::add)
        }).build()
        val rejected = client.newCall(request)
        val noPreview = assertThrows(HttpStatusException::class.java) {
            runBlocking { rejected.awaitString() }
        }
        assertFalse(rejected.isCanceled)
        assertNull(noPreview.errorBodyPreview)
        assertEquals(0, calls.single().reads)
        val preview = request.newBuilder().errorBodyPreview(3).build()
        val disabled = preview.newBuilder().errorBodyPreview(0).build()
        val error = assertThrows(HttpStatusException::class.java) {
            runBlocking { client.newCall(disabled).awaitBytes() }
        }
        assertNull(error.errorBodyPreview)
        assertEquals(0, calls.last().reads)
        val operations = listOf<suspend () -> Any>(
            { client.newCall(preview).awaitString() },
            { client.newCall(preview).awaitBytes() },
            { client.newCall(preview).awaitByteString() },
            { client.eventSourceFlow(preview).toList() },
            { client.lineFlow(preview).toList() },
            { client.byteFlow(preview).toList() }
        )
        for (operation in operations) {
            val failure = assertThrows(HttpStatusException::class.java) { runBlocking<Any> { operation() } }
            assertEquals(429, failure.code)
            assertEquals(15000L, failure.retryAfterMillis)
            assertEquals("abc", failure.headers["x-request-id"])
            assertEquals("abc", failure.requestId)
            assertEquals("too".encodeUtf8(), failure.errorBodyPreview)
            assertEquals(3, calls.last().reads)
            assertEquals(1, calls.last().cancels)
        }
    }

    @Test(timeout = 5000)
    fun emptyReasonPhraseHasNoTrailingSpace() {
        val info = object : Info(status = 429) {
            override fun getHttpStatusText() = ""
        }
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, byteArrayOf(), info) }).build()
        val failure = assertThrows(HttpStatusException::class.java) {
            runBlocking { client.newCall(request).awaitString() }
        }
        assertEquals("HTTP 429", failure.message)
    }

    @Test(timeout = 5000)
    fun errorPreviewTimesOutOnStalledBodyAndKeepsOriginalStatusAndPrefix() {
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, "abc".toByteArray(), errorInfo) {
                override fun read(target: ByteBuffer) {
                    if (reads == 0) super.read(target)
                }
            }
        }).setReadTimeoutMillis(0).build()
        val preview = request.newBuilder().errorBodyPreview(64, 200).build()
        val failure = assertThrows(HttpStatusException::class.java) {
            runBlocking { client.newCall(preview).awaitString() }
        }
        assertEquals(429, failure.code)
        assertEquals("abc".encodeUtf8(), failure.errorBodyPreview)
    }

    @Test(timeout = 5000)
    fun overallTimeoutTakesPriorityOverAnErrorPreview() {
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf(), errorInfo) {
                override fun read(target: ByteBuffer) = Unit
            }
        }).setCallTimeoutMillis(200).setReadTimeoutMillis(0).build()
        val preview = request.newBuilder().errorBodyPreview(100, 2000).build()
        val failure = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { client.newCall(preview).awaitBytes() }
        }
        assertEquals(TimeoutPhase.CALL, failure.phase)
    }

    @Test(timeout = 5000)
    fun cancelManagedBlockInterruptsReadAndReleasesTheCall() = runBlocking {
        val started = CountDownLatch(1)
        lateinit var network: FakeRequest
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun read(target: ByteBuffer) = started.countDown()
            }.also { network = it }
        }).setReadTimeoutMillis(0).build()
        val call = client.newCall(request)
        val job = launch(Dispatchers.Default) { call.awaitResponse { it.body!!.string() } }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(call.isCanceled)
        assertEquals(1, network.cancels)
    }
}
