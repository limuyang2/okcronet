package okcronet.sse

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.TimeoutPhase
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Request
import okcronet.http.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class SessionFlowTest {
    private val request = Request.Builder().url("https://example.com/events").build()
    private val info = Info(mapOf("Content-Type" to listOf("text/event-stream")))

    @Test
    fun controlFramesPreserveAnUnfinishedMessageAndMetricsBelongToOneCollection() = runBlocking {
        val wire = "id: 1\nevent: delta\ndata: 你\n: ping\nretry: 0\ndata: 好\n\n" +
            "retry: invalid\nid:\ndata\n\n: tail\n"
        val client = CronetClient.Builder(TestEngine {
            FakeRequest(it, wire.toByteArray(), info, maxChunk = 1)
        }).build()
        val flow = client.eventSourceSessionFlow(request)
        repeat(2) {
            val events = flow.toList()
            assertEquals(7, events.size)
            val open = events.first() as SseEvent.Open
            assertEquals("", open.response.body!!.string())
            assertNull(open.metrics.firstEventDurationMillis)
            assertEquals("h2", open.metrics.negotiatedProtocol)
            assertEquals("ping", (events[1] as SseEvent.Comment).comment)
            assertEquals(0L, (events[2] as SseEvent.Retry).retryMillis)
            val first = events[3] as SseEvent.Message
            assertEquals(ServerSentEvent("1", "delta", "你\n好", 0), first.event)
            assertEquals("1", first.metrics.lastEventId)
            assertTrue(first.metrics.firstEventDurationMillis!! >= open.metrics.responseHeadersDurationMillis)
            assertEquals("", (events[4] as SseEvent.Message).data)
            assertEquals("tail", (events[5] as SseEvent.Comment).comment)
            val closed = events.last() as SseEvent.Closed
            assertEquals(2L, closed.metrics.eventCount)
            assertNull(closed.metrics.lastEventId)
            assertEquals(wire.toByteArray().size.toLong(), closed.metrics.receivedBytes)
            assertEquals(first.metrics.firstEventDurationMillis, closed.metrics.firstEventDurationMillis)
            assertTrue(events.zipWithNext().all { (a, b) -> a.metrics.durationMillis <= b.metrics.durationMillis })
        }
        assertEquals(listOf("你\n好", ""), client.eventSourceFlow(request).toList().map { it.data })
    }

    @Test
    fun openIsDeliveredBeforeFirstReadAnd204OnlyCloses() = runBlocking {
        lateinit var network: FakeRequest
        val client = CronetClient.Builder(TestEngine {
            FakeRequest(it, byteArrayOf(), info).also { network = it }
        }).build()
        assertTrue(client.eventSourceSessionFlow(request).first() is SseEvent.Open)
        assertEquals(0, network.reads)
        assertEquals(1, network.cancels)
        val empty = CronetClient.Builder(TestEngine { FakeRequest(it, byteArrayOf(), Info(status = 204)) }).build()
        assertTrue(empty.eventSourceSessionFlow(request).toList().single() is SseEvent.Closed)
    }

    @Test(timeout = 5000)
    fun eofAfterCommentCompletesWithoutAFirstMessage() = runBlocking {
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, ": ping\n".toByteArray(), info) }).build()
        val options = EventSourceOptions.Builder().firstEventTimeoutMillis(1000).build()
        val events = client.eventSourceSessionFlow(request, options).toList()
        assertTrue(events.first() is SseEvent.Open)
        assertTrue(events[1] is SseEvent.Comment)
        assertTrue(events.last() is SseEvent.Closed)
        assertNull(events.last().metrics.firstEventDurationMillis)
    }

    @Test(timeout = 5000)
    fun heartbeatsAndRetryDoNotExtendTheFirstEventDeadline() {
        val wire = ": heartbeat\nretry: 3000\n"
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf(), info) {
                override fun read(target: ByteBuffer) {
                    Thread.sleep(15)
                    target.put(wire.toByteArray())
                    callback.onReadCompleted(this, info, target)
                }
            }
        }).build()
        val options = EventSourceOptions.Builder().firstEventTimeoutMillis(250).idleTimeoutMillis(1000).build()
        val seen = mutableListOf<SseEvent>()
        val failure = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { client.eventSourceSessionFlow(request, options).collect { seen += it } }
        }
        assertEquals(TimeoutPhase.FIRST_EVENT, failure.phase)
        assertTrue(seen.count { it is SseEvent.Comment } > 1)
        assertTrue(seen.none { it is SseEvent.Closed || it is SseEvent.Message })
    }

    @Test(timeout = 5000)
    fun shorterCallDeadlineWinsWhileWaitingForFirstMessage() {
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf(), info) {
                override fun read(target: ByteBuffer) = Unit
            }
        }).setCallTimeoutMillis(150).build()
        val options = EventSourceOptions.Builder().firstEventTimeoutMillis(2000).build()
        val failure = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { client.eventSourceFlow(request, options).toList() }
        }
        assertEquals(TimeoutPhase.CALL, failure.phase)
    }

    @Test(timeout = 5000)
    fun stalledFirstEventFailsCallbacksAndAFirstMessageDisarmsTheLimit() {
        fun client(prefix: String) = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, prefix.toByteArray(), info) {
                override fun read(target: ByteBuffer) {
                    if (reads == 0) super.read(target)
                }
            }
        }).build()
        val options = EventSourceOptions.Builder().firstEventTimeoutMillis(150).idleTimeoutMillis(500).build()
        val result = CompletableFuture<Throwable?>()
        val controls = mutableListOf<String>()
        val factory = EventSources.createFactory(client(": ping\nretry: 1\n"), options)
        factory.newEventSource(request, object : EventSourceListener() {
            override fun onComment(eventSource: EventSource, comment: String) { controls += comment }
            override fun onRetry(eventSource: EventSource, retryMillis: Long) { controls += retryMillis.toString() }
            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                result.complete(t)
            }
        })
        assertEquals(TimeoutPhase.FIRST_EVENT, (result.get(2, TimeUnit.SECONDS) as CronetTimeoutException).phase)
        assertEquals(listOf("ping", "1"), controls)
        val error = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { client("data: hello\n\n").eventSourceFlow(request, options).toList() }
        }
        assertEquals(TimeoutPhase.READ, error.phase)
    }
}
