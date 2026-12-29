package okcronet.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okcronet.Call
import okcronet.CronetClient
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.ForwardingRequestBody
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class StreamingTest {
    private val request = Request.Builder().url("https://example.com/stream").build()

    @Test
    fun lineFlowIsColdAndPreservesEmptyAndFinalLines() = runBlocking {
        val calls = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            calls.incrementAndGet()
            FakeRequest(it, "a\r\n\n文\rb".toByteArray(), maxChunk = 1)
        }).build()
        val lines = client.lineFlow(request, 3)
        assertEquals(0, calls.get())
        repeat(2) { assertEquals(listOf("a", "", "文", "b"), lines.toList()) }
        assertEquals(2, calls.get())
    }

    @Test
    fun trailingCarriageReturnReadsEofOnce() {
        val source = object : ForwardingSource(Buffer().writeUtf8("line\r")) {
            var endReads = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                if (count == -1L) endReads++
                return count
            }
        }
        val reader = StreamLineReader(source.buffer(), 10)
        assertEquals("line", reader.nextLine())
        assertNull(reader.nextLine())
        assertEquals(1, source.endReads)
    }

    @Test
    fun byteFlowDeliversIndependentBoundedChunksAndRejectsErrors() {
        val bytes = ByteArray(15) { it.toByte() }
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, bytes) }).build()
        val chunks = runBlocking { client.byteFlow(request, 4).toList() }
        assertEquals(listOf(4, 4, 4, 3), chunks.map { it.size })
        assertArrayEquals(bytes, chunks.reduce { left, right -> left + right })
        assertThrows(ProtocolException::class.java) {
            runBlocking { client.lineFlow(request, 4).toList() }
        }
        val error = CronetClient.Builder(TestEngine { FakeRequest(it, bytes, Info(status = 404)) }).build()
        assertThrows(ProtocolException::class.java) {
            runBlocking { error.byteFlow(request).toList() }
        }
    }

    @Test
    fun oneShotFlowRejectsSecondCollection() {
        val body = object : ForwardingRequestBody("hello".toRequestBody()) {
            override fun isOneShot() = true
        }
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, byteArrayOf(1)) }).build()
        val flow = client.byteFlow(request.newBuilder().post(body).build())
        runBlocking { flow.toList() }
        assertThrows(IllegalStateException::class.java) { runBlocking { flow.toList() } }
    }

    @Test
    fun firstCancelsBeforeAnotherRead() = runBlocking {
        lateinit var network: FakeRequest
        val client = CronetClient.Builder(TestEngine {
            FakeRequest(it, "first\nsecond\n".toByteArray(), maxChunk = 6).also { network = it }
        }).build()
        assertEquals("first", client.lineFlow(request).first())
        assertEquals(1, network.reads)
        assertEquals(1, network.cancels)
    }

    @Test(timeout = 5000)
    fun coroutineCancellationInterruptsAnIndefiniteBodyWait() = runBlocking {
        lateinit var call: Call
        val reading = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun read(target: ByteBuffer) = reading.countDown()
                override fun cancel() {
                    super.cancel()
                    canceled.countDown()
                }
            }
        }).setReadTimeoutMillis(0).addInterceptor {
            call = it.call()
            it.proceed(it.request())
        }.build()
        val collection = launch(Dispatchers.Default) { client.lineFlow(request).toList() }
        assertTrue(reading.await(2, TimeUnit.SECONDS))
        withTimeout(1500) { collection.cancelAndJoin() }
        assertTrue(canceled.await(1, TimeUnit.SECONDS))
        assertTrue(call.isCanceled)
    }

    @Test(timeout = 5000)
    fun slowConsumerDoesNotQueueMessagesAndCancellationReachesTheCall() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        lateinit var network: FakeRequest
        val client = CronetClient.Builder(TestEngine {
            FakeRequest(it, "a\nb\n".toByteArray(), maxChunk = 2).also { network = it }
        }).build()
        val collection = launch {
            client.lineFlow(request).collect {
                entered.complete(Unit)
                resume.await()
            }
        }
        entered.await()
        assertEquals(1, network.reads)
        collection.cancelAndJoin()
        assertEquals(1, network.cancels)
        assertEquals(1, network.reads)
    }
}
