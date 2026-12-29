package okcronet.sse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.Dispatcher
import okcronet.HttpStatusException
import okcronet.TimeoutPhase
import okcronet.coroutines.awaitString
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okio.BufferedSink
import org.chromium.net.CronetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SseReconnectTest {
    private val request = Request.Builder().url("https://example.com/sse").tag("news").tag<Int>(7).build()
    private val info = Info(mapOf("Content-Type" to listOf("text/event-stream")))
    private val stop = Info(status = 204)
    private val wire = "id: 3\ndata: first\n\n".toByteArray()
    private val options = options()

    private fun options(
        retries: Int = 3,
        wait: Long = 0,
        session: Long = 0,
        first: Long = 0,
        retryHttp: Boolean = false
    ) = EventSourceOptions.Builder().sessionTimeoutMillis(session).firstEventTimeoutMillis(first)
        .reconnectPolicy(
            SseReconnectPolicy.Builder().maxRetries(retries).initialDelayMillis(wait)
                .jitter(0.0).retryOnHttp429(retryHttp).retryOnHttp503(retryHttp).build()
        ).build()

    @Test
    fun policyValidatesBudgetsAndBoundsExponentialDelaysAndJitter() {
        val b = SseReconnectPolicy.Builder()
        assertThrows(IllegalArgumentException::class.java) { b.maxRetries(-1) }
        assertThrows(IllegalArgumentException::class.java) { b.initialDelayMillis(-1) }
        assertThrows(IllegalArgumentException::class.java) { b.maxDelayMillis(-1) }
        assertThrows(IllegalArgumentException::class.java) { b.multiplier(0.9) }
        assertThrows(IllegalArgumentException::class.java) { b.multiplier(Double.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { b.jitter(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { b.jitter(1.1) }
        assertThrows(IllegalArgumentException::class.java) { b.maxDelayMillis(10).build() }
        assertThrows(IllegalArgumentException::class.java) { EventSourceOptions.Builder().sessionTimeoutMillis(-1) }
        val policy = b.initialDelayMillis(3).jitter(0.0).build()
        assertEquals(listOf(3L, 6L, 10L, 10L), listOf(1, 2, 3, Int.MAX_VALUE).map {
            policy.delayMillis(it, null, null)
        })
        assertEquals(10L, policy.delayMillis(1, Long.MAX_VALUE, null))
        assertEquals(0L, policy.delayMillis(Int.MAX_VALUE, 0, null))
        assertEquals(37_000L, policy.delayMillis(3, 2L, 37_000L))
        val random = SseReconnectPolicy.Builder().build()
        repeat(100) {
            assertTrue(random.delayMillis(1, null, null) in 800L..1200L)
            assertTrue(random.delayMillis(2, 200L, null) in 320L..480L)
            assertTrue(random.delayMillis(20, null, null) in 24000L..30000L)
        }
    }

    @Test(timeout = 5000)
    fun resumesOnlyCommittedIdsAndRetainsServerHintsAndMetricsAcrossConnections() = runBlocking {
        val subscribed = request.newBuilder().header("Last-Event-ID", "seed").header("Authorization", "test").build()
        val ids = mutableListOf<String?>()
        val bodies = listOf(
            "retry: 2\nid: 3\ndata: first\n\nid: pending\ndata: unfinished",
            "data: second\n\nid:\n\n",
            "id: 7\n\n",
            ""
        )
        val client = CronetClient.Builder(TestEngine {
            val index = ids.size
            ids += headers["Last-Event-ID"]
            assertEquals("test", headers["Authorization"])
            FakeRequest(it, bodies[index].toByteArray(), if (index == 3) stop else info, maxChunk = 1)
        }).build()
        val events = client.eventSourceSessionFlow(subscribed, options(session = 3500)).toList()
        assertEquals(listOf("seed", "3", null, "7"), ids)
        assertEquals("seed", subscribed.header("Last-Event-ID"))
        assertEquals(listOf(2L, 4L, 8L), events.filterIsInstance<SseEvent.Reconnecting>().map { it.delayMillis })
        assertTrue(events.filterIsInstance<SseEvent.Reconnecting>().all { it.cause == null })
        assertEquals(listOf(0, 1, 2), events.filterIsInstance<SseEvent.Open>().map { it.metrics.reconnectCount })
        val messages = events.filterIsInstance<SseEvent.Message>()
        assertEquals(listOf("first", "second"), messages.map { it.data })
        assertEquals("3", messages.last().id)
        assertEquals(2L, messages.last().retryMillis)
        val final = events.filterIsInstance<SseEvent.Closed>().single().metrics
        assertEquals(3, final.reconnectCount)
        assertEquals("7", final.lastEventId)
        assertEquals(2L, final.eventCount)
        assertEquals(bodies.sumOf { it.toByteArray().size.toLong() }, final.receivedBytes)
        assertEquals(messages.first().metrics.firstEventDurationMillis, final.firstEventDurationMillis)
        assertTrue(events.zipWithNext().all { (a, b) -> a.metrics.durationMillis <= b.metrics.durationMillis })
    }

    @Test
    fun reconnectsAfterNetworkFailureAndIgnoresPartialData() = runBlocking {
        val lost = object : CronetException("lost", null) {}
        val ids = mutableListOf<String?>()
        val client = CronetClient.Builder(TestEngine { callback ->
            ids += headers["Last-Event-ID"]
            if (ids.size == 1) {
                val partial = "id: 1\ndata: one\n\nid: 2\n\nid: 3\ndata: cut".toByteArray()
                object : FakeRequest(callback, partial, info) {
                    override fun read(target: ByteBuffer) {
                        if (reads == 0) super.read(target) else callback.onFailed(this, info, lost)
                    }
                }
            } else FakeRequest(callback, "data: resumed\n\n".toByteArray(), info)
        }).build()
        val events = client.eventSourceSessionFlow(request, options(retries = 1)).toList()
        assertEquals(listOf(null, "2"), ids)
        assertSame(lost, events.filterIsInstance<SseEvent.Reconnecting>().single().cause)
        assertEquals(listOf("one", "resumed"), events.filterIsInstance<SseEvent.Message>().map { it.data })
        assertTrue(events.last() is SseEvent.Closed)
    }

    @Test
    fun attemptsAreBoundedPerCollectionAndEarlyCompletionNeverRestarts() = runBlocking {
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            count.incrementAndGet()
            FakeRequest(it, wire, info)
        }).build()
        val flow = client.eventSourceFlow(request, options(retries = 2))
        repeat(2) { assertEquals(3, flow.toList().size) }
        assertEquals("first", flow.first().data)
        assertEquals(7, count.get())
        assertEquals(1, client.eventSourceFlow(request, options(retries = 0)).toList().size)
        assertEquals(8, count.get())
    }

    @Test
    fun retryableHttpStatusesRequireOptInAndRespectRetryAfter() = runBlocking {
        for (status in listOf(429, 503)) {
            val limited = Info(mapOf("Retry-After" to listOf("60")), status)
            val count = AtomicInteger()
            val client = CronetClient.Builder(TestEngine {
                val index = count.incrementAndGet()
                FakeRequest(it, wire, when (index) {
                    1 -> limited
                    2 -> Info(status = status)
                    else -> stop
                })
            }).build()
            val retry = client.eventSourceSessionFlow(request, options(retryHttp = true)).first() as SseEvent.Reconnecting
            assertEquals(60_000L, retry.delayMillis)
            assertEquals(status, (retry.cause as HttpStatusException).code)
            val events = client.eventSourceSessionFlow(request, options(retryHttp = true)).toList()
            assertEquals(1, events.filterIsInstance<SseEvent.Reconnecting>().size)
            assertTrue(events.last() is SseEvent.Closed)
            assertEquals(3, count.get())
        }
    }

    @Test
    fun permanentErrorsNeverRetryAndRetryableErrorsPropagateAtExhaustion() {
        for (status in listOf(401, 403, 404, 429, 500, 503)) {
            val calls = AtomicInteger()
            val client = CronetClient.Builder(TestEngine {
                calls.incrementAndGet()
                FakeRequest(it, wire, Info(status = status))
            }).build()
            val error = assertThrows(HttpStatusException::class.java) {
                runBlocking { client.eventSourceFlow(request, options).toList() }
            }
            assertEquals(status, error.code)
            assertEquals(1, calls.get())
        }
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            count.incrementAndGet()
            FakeRequest(it, wire, Info(status = 503))
        }).build()
        val seen = mutableListOf<SseEvent>()
        assertThrows(HttpStatusException::class.java) {
            runBlocking { client.eventSourceSessionFlow(request, options(retryHttp = true)).collect { seen += it } }
        }
        assertEquals(4, count.get())
        assertEquals(listOf(1, 2, 3), seen.map { (it as SseEvent.Reconnecting).attempt })
    }

    @Test
    fun protocolErrorsAndDownstreamIoExceptionsAreTerminal() {
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            when (count.incrementAndGet()) {
                1 -> FakeRequest(it, wire, Info())
                2 -> FakeRequest(it, "id: unsafe\u0001\n\n".toByteArray(), info)
                else -> FakeRequest(it, wire, info)
            }
        }).build()
        repeat(2) {
            assertThrows(ProtocolException::class.java) {
                runBlocking { client.eventSourceSessionFlow(request, options).toList() }
            }
        }
        val failure = IOException("consumer")
        val caught = assertThrows(IOException::class.java) {
            runBlocking { client.eventSourceFlow(request, options).collect { throw failure } }
        }
        assertEquals(3, count.get())
        // Coroutine stack trace recovery may copy standard exceptions across scope boundaries.
        assertTrue(caught === failure || caught.cause === failure)
    }

    @Test
    fun neverReplaysPostOrRecollectsOneShotFlows() {
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            count.incrementAndGet()
            upload!!.close()
            FakeRequest(it, wire, info)
        }).build()
        val oneShot = object : RequestBody() {
            override fun contentType() = null
            override fun length() = 1L
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.writeByte(1) }
        }
        for (body in listOf("{}".toRequestBody(), oneShot)) {
            val post = request.newBuilder().post(body).build()
            val flow = client.eventSourceFlow(post, options)
            assertEquals(1, runBlocking { flow.toList() }.size)
            if (body.isOneShot()) {
                assertThrows(IllegalStateException::class.java) { runBlocking { flow.toList() } }
            }
        }
        assertEquals(2, count.get())
    }

    @Test(timeout = 8000)
    fun cancelDuringBackoffReleasesSlotsAndNeverSendsAnotherRequest() = runBlocking {
        for (method in 0..3) {
            val count = AtomicInteger()
            val dispatcher = Dispatcher().apply { maxRequests = 1 }
            val client = CronetClient.Builder(TestEngine {
                count.incrementAndGet()
                FakeRequest(it, wire, info)
            }).setDispatcher(dispatcher).build()
            val waiting = CompletableDeferred<Unit>()
            var failure: IOException? = null
            val child = launch {
                try {
                    client.eventSourceSessionFlow(request, options(wait = 30_000, session = 5000)).collect {
                        if (it is SseEvent.Reconnecting) waiting.complete(Unit)
                    }
                } catch (e: IOException) {
                    failure = e
                }
            }
            withTimeout(1500) {
                waiting.await()
                val sibling = client.newBuilder().build()
                sibling.cancelAll("unrelated")
                assertTrue(child.isActive)
                assertEquals(String(wire), sibling.newCall(request).awaitString())
                when (method) {
                    0 -> sibling.cancelAll("news")
                    1 -> sibling.cancelAll<Int>()
                    2 -> sibling.cancelAll()
                    3 -> child.cancelAndJoin()
                }
                child.join()
                if (method == 3) assertNull(failure) else assertEquals("Request canceled", failure?.message)
                assertFalse(child.isActive)
                assertEquals(2, count.get())
            }
        }
    }

    @Test(timeout = 5000)
    fun interceptorRewritingGetToPostCannotTriggerReplayEvenBeforeHeaders() {
        val calls = AtomicInteger()
        val failure = object : CronetException("lost before headers", null) {}
        val client = CronetClient.Builder(TestEngine { callback ->
            assertEquals("POST", method)
            upload!!.close()
            if (calls.incrementAndGet() == 1) {
                object : FakeRequest(callback, wire, info) {
                    override fun start() = callback.onFailed(this, null, failure)
                }
            } else FakeRequest(callback, wire, info)
        }).addInterceptor {
            it.proceed(it.request().newBuilder().post("{}".toRequestBody()).build())
        }.build()
        assertSame(failure, assertThrows(IOException::class.java) {
            runBlocking { client.eventSourceFlow(request, options).toList() }
        })
        assertEquals(1, calls.get())
        assertEquals(1, runBlocking { client.eventSourceFlow(request, options).toList() }.size)
        assertEquals(2, calls.get())
    }

    @Test(timeout = 5000)
    fun callTimeoutStopsRetriesWhileHeaderTimeoutCanRecover() = runBlocking {
        val calls = AtomicInteger()
        val engine = TestEngine { callback ->
            if (calls.incrementAndGet() == 2) FakeRequest(callback, byteArrayOf(), stop)
            else object : FakeRequest(callback, wire, info) { override fun start() = Unit }
        }
        val client = CronetClient.Builder(engine).setReadTimeoutMillis(150).build()
        val events = client.eventSourceSessionFlow(request, options).toList()
        val retry = events.filterIsInstance<SseEvent.Reconnecting>().single()
        assertEquals(TimeoutPhase.RESPONSE_HEADERS, (retry.cause as CronetTimeoutException).phase)
        val timed = client.newBuilder().setReadTimeoutMillis(0).setCallTimeoutMillis(150).build()
        try {
            timed.eventSourceFlow(request, options).toList()
            throw AssertionError("Expected Call timeout")
        } catch (e: CronetTimeoutException) {
            assertEquals(TimeoutPhase.CALL, e.phase)
        }
        assertEquals(3, calls.get())
    }

    @Test(timeout = 5000)
    fun sessionDeadlineCancelsAnActiveReadWithoutReconnecting() = runBlocking {
        val calls = AtomicInteger()
        lateinit var network: FakeRequest
        val client = CronetClient.Builder(TestEngine { callback ->
            calls.incrementAndGet()
            object : FakeRequest(callback, wire, info) {
                override fun read(target: ByteBuffer) = Unit
            }.also { network = it }
        }).build()
        try {
            client.eventSourceFlow(request, options(session = 250)).toList()
            throw AssertionError("Expected session timeout")
        } catch (e: CronetTimeoutException) {
            assertEquals(TimeoutPhase.SSE_SESSION, e.phase)
        }
        assertEquals(1, calls.get())
        assertEquals(1, network.cancels)
    }

    @Test(timeout = 5000)
    fun sessionDeadlineCoversBackoffAndDoesNotCancelTheParent() = runBlocking {
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            count.incrementAndGet()
            FakeRequest(it, wire, info)
        }).build()
        try {
            client.eventSourceFlow(request, options(wait = 30_000, session = 250)).toList()
            throw AssertionError("Expected session timeout")
        } catch (e: CronetTimeoutException) {
            assertEquals(TimeoutPhase.SSE_SESSION, e.phase)
        }
        assertEquals(1, count.get())
    }

    @Test(timeout = 5000)
    fun firstEventDeadlineRestartsForEveryConnection() = runBlocking {
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine { callback ->
            when (count.incrementAndGet()) {
                1 -> FakeRequest(callback, wire, info)
                2 -> object : FakeRequest(callback, wire, info) {
                    override fun read(target: ByteBuffer) = Unit
                }
                else -> FakeRequest(callback, wire, stop)
            }
        }).build()
        val events = client.eventSourceSessionFlow(request, options(first = 200)).toList()
        val retries = events.filterIsInstance<SseEvent.Reconnecting>()
        assertNull(retries[0].cause)
        assertEquals(TimeoutPhase.FIRST_EVENT, (retries[1].cause as CronetTimeoutException).phase)
        assertEquals(3, count.get())
    }

    @Test(timeout = 5000)
    fun listenerCancellationInsideReconnectingIsTerminalEvenWithZeroDelay() {
        val count = AtomicInteger()
        val client = CronetClient.Builder(TestEngine {
            count.incrementAndGet()
            FakeRequest(it, wire, info)
        }).build()
        val terminal = CompletableFuture<Throwable?>()
        EventSources.createFactory(client, options).newEventSource(request, object : EventSourceListener() {
            override fun onReconnecting(eventSource: EventSource, event: SseEvent.Reconnecting) {
                eventSource.cancel()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                terminal.complete(t)
            }

            override fun onClosed(eventSource: EventSource) { terminal.complete(null) }
        })
        assertEquals("Request canceled", terminal.get(2, TimeUnit.SECONDS)?.message)
        assertEquals(1, count.get())
    }
}
