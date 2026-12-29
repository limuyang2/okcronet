package okcronet.sse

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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StreamSaturationTest {
    private val info = Info(mapOf("Content-Type" to listOf("text/event-stream")))
    private val request = Request.Builder().url("https://example.com/events").tag("target").build()

    @Test(timeout = 15000)
    fun queuedReadCanEndByTimeoutTagOrHandleAnd204SkipsTheReader() {
        val reading = CountDownLatch(64)
        val closed = CountDownLatch(64)
        val engine = TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf(), info) {
                override fun read(target: ByteBuffer) = reading.countDown()
            }
        }
        val busy = CronetClient.Builder(engine).build()
        val listener = object : EventSourceListener() {
            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                closed.countDown()
            }
        }
        val factory = EventSources.createFactory(busy)
        try {
            repeat(64) { factory.newEventSource(request, listener) }
            assertTrue(reading.await(5, TimeUnit.SECONDS))

            val client = CronetClient.Builder(engine).build()
            val timed = client.newBuilder().setCallTimeoutMillis(250).build()
            val failure = CompletableFuture.supplyAsync {
                runCatching { runBlocking { timed.eventSourceFlow(request).toList() } }.exceptionOrNull()
            }
            assertTrue(failure.get(2, TimeUnit.SECONDS) is CronetTimeoutException)

            val options = EventSourceOptions.Builder().firstEventTimeoutMillis(150).build()
            val firstTimeout = CompletableFuture.supplyAsync {
                runCatching { runBlocking { client.eventSourceFlow(request, options).toList() } }.exceptionOrNull()
            }
            val firstError = firstTimeout.get(2, TimeUnit.SECONDS) as CronetTimeoutException
            assertEquals(TimeoutPhase.FIRST_EVENT, firstError.phase)

            for (byTag in listOf(true, false)) {
                val waiting = Probe()
                val source = EventSources.createFactory(client).newEventSource(request, waiting)
                assertTrue(waiting.opened.await(2, TimeUnit.SECONDS))
                if (byTag) client.cancelAll("target") else source.cancel()
                assertEquals("Request canceled", waiting.terminal.get(2, TimeUnit.SECONDS))
            }

            val empty = CronetClient.Builder(TestEngine {
                FakeRequest(it, byteArrayOf(), Info(status = 204))
            }).build()
            val probe = Probe()
            EventSources.createFactory(empty).newEventSource(request, probe)
            assertEquals("closed", probe.terminal.get(2, TimeUnit.SECONDS))
            assertEquals(1L, probe.opened.count)
        } finally {
            busy.cancelAll()
            assertTrue(closed.await(5, TimeUnit.SECONDS))
        }
    }

    private class Probe : EventSourceListener() {
        val opened = CountDownLatch(1)
        val terminal = CompletableFuture<String>()

        override fun onOpen(eventSource: EventSource, response: Response) = opened.countDown()

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            terminal.complete(t?.message)
        }

        override fun onClosed(eventSource: EventSource) {
            terminal.complete("closed")
        }
    }
}
