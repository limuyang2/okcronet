package okcronet.sse

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.Dispatcher
import okcronet.TimeoutPhase
import okcronet.coroutines.awaitResponse
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okcronet.http.ResponseBody.Companion.asResponseBody
import okcronet.http.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class EventSourceTest {
    private val request = Request.Builder().url("https://example.com/sse").tag("screen").build()
    private val info = Info(mapOf("Content-Type" to listOf("TEXT/Event-Stream; charset=UTF-8")))
    private val data = "event: delta\ndata: 中文\n\ndata: [DONE]\n\n".toByteArray()

    @Test
    fun postPreservesHeadersTagAndServerPayload() = runBlocking {
        val post = request.newBuilder().post("{}".toRequestBody())
            .header("Authorization", "test").header("Last-Event-ID", "abc").build()
        val engine = TestEngine {
            assertEquals("POST", method)
            assertEquals("text/event-stream", headers["Accept"])
            assertEquals("test", headers["Authorization"])
            assertEquals("abc", headers["Last-Event-ID"])
            upload!!.close()
            FakeRequest(it, data, info, maxChunk = 1)
        }
        val client = CronetClient.Builder(engine).addInterceptor {
            assertTrue(it.request().disableCache)
            assertEquals("screen", it.request().tag())
            it.proceed(it.request())
        }.build()
        val events = client.eventSourceFlow(post).toList()
        assertEquals(listOf(
            ServerSentEvent("abc", "delta", "中文"),
            ServerSentEvent("abc", null, "[DONE]")
        ), events)
        assertNull(post.header("Accept"))
        assertFalse(post.disableCache)
    }

    @Test
    fun callbacksAreOrderedAndCannotConsumeTheEventBody() {
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, data, info) }).build()
        val order = CopyOnWriteArrayList<String>()
        val result = CompletableFuture<String>()
        EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                order += "open " + response.code + response.body!!.string()
            }

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                order += data
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                result.completeExceptionally(t!!)
            }

            override fun onClosed(eventSource: EventSource) {
                result.complete("closed")
            }
        })
        assertEquals("closed", result.get(3, TimeUnit.SECONDS))
        assertEquals(listOf("open 200", "中文", "[DONE]"), order)
    }

    @Test
    fun networkFailurePreservesCompleteEventsAndIsReportedWithoutReconnecting() {
        val lost = object : CronetException("connection lost", null) {}
        val calls = AtomicInteger()
        val engine = TestEngine { callback ->
            calls.incrementAndGet()
            object : FakeRequest(callback, "data: first\n\ndata: cut".toByteArray(), info) {
                override fun read(target: ByteBuffer) {
                    if (reads == 0) super.read(target) else callback.onFailed(this, info, lost)
                }
            }
        }
        val messages = mutableListOf<String>()
        val client = CronetClient.Builder(engine).build()
        val error = assertThrows(IOException::class.java) {
            runBlocking { client.eventSourceFlow(request).collect { messages += it.data } }
        }
        assertSame(lost, error)
        assertEquals(1, calls.get())
        assertEquals(listOf("first"), messages)
    }

    @Test
    fun acceptsWhitespaceAroundEventStreamParameters() = runBlocking {
        val mixed = Info(mapOf("content-type" to listOf("Text/Event-Stream \t; charset=utf-8 ")))
        val engine = TestEngine { FakeRequest(it, data, mixed) }
        val events = CronetClient.Builder(engine).build().eventSourceFlow(request).toList()
        assertEquals("中文", events.first().data)
    }

    @Test(timeout = 5000)
    fun headerTimeoutStillAppliesBeforeSseOpens() {
        val engine = TestEngine { callback ->
            object : FakeRequest(callback, data, info) {
                override fun start() = Unit
            }
        }
        val client = CronetClient.Builder(engine).setReadTimeoutMillis(100).build()
        val failure = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { client.eventSourceFlow(request).toList() }
        }
        assertEquals(TimeoutPhase.RESPONSE_HEADERS, failure.phase)
    }

    @Test
    fun rejectsWrongStatusOrTypeAndCompletesOn204() {
        for (invalid in listOf(Info(status = 401), Info(), Info(mapOf("Content-Type" to listOf("text/plain"))))) {
            lateinit var network: FakeRequest
            val client = CronetClient.Builder(TestEngine {
                FakeRequest(it, data, invalid).also { network = it }
            }).build()
            assertThrows(ProtocolException::class.java) {
                runBlocking { client.eventSourceFlow(request).toList() }
            }
            assertEquals(1, network.cancels)
        }
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, data, Info(status = 204)) }).build()
        assertTrue(runBlocking { client.eventSourceFlow(request).toList() }.isEmpty())
    }

    @Test(timeout = 5000)
    fun idleAndOverallTimeoutStillFailDuringBodyRead() {
        val engine = TestEngine { callback ->
            object : FakeRequest(callback, data, info) {
                override fun read(target: ByteBuffer) = Unit
            }
        }
        val options = EventSourceOptions.Builder().idleTimeoutMillis(100).build()
        val client = CronetClient.Builder(engine).build()
        val idle = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { client.eventSourceFlow(request, options).toList() }
        }
        assertEquals(TimeoutPhase.READ, idle.phase)
        val timed = client.newBuilder().setCallTimeoutMillis(150).build()
        val total = assertThrows(CronetTimeoutException::class.java) {
            runBlocking { timed.eventSourceFlow(request).toList() }
        }
        assertEquals(TimeoutPhase.CALL, total.phase)
    }

    @Test(timeout = 5000)
    fun idleStreamReleasesTheOnlyHostSlotAndTagCancelWakesReader() {
        val reading = CountDownLatch(1)
        val count = AtomicInteger()
        val engine = TestEngine { callback ->
            if (count.getAndIncrement() == 0) {
                object : FakeRequest(callback, data, info) {
                    override fun read(target: ByteBuffer) = reading.countDown()
                }
            } else FakeRequest(callback, "ok".toByteArray())
        }
        val dispatcher = Dispatcher().apply { maxRequestsPerHost = 1 }
        val client = CronetClient.Builder(engine).setDispatcher(dispatcher).setReadTimeoutMillis(150).build()
        val result = CompletableFuture<Throwable?>()
        EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                result.complete(t)
            }
        })
        try {
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            val regular = client.newCall(request.newBuilder().tag("other").build())
            runBlocking { regular.awaitResponse() }.use { assertEquals("ok", it.body!!.string()) }
            assertThrows(TimeoutException::class.java) { result.get(300, TimeUnit.MILLISECONDS) }
            client.newBuilder().build().cancelAll("screen")
            assertEquals("Request canceled", result.get(2, TimeUnit.SECONDS)?.message)
        } finally {
            client.cancelAll()
        }
    }

    @Test
    fun immediateTagCancellationReachesQueuedSubscription() {
        val dispatcher = Dispatcher().apply { maxRequests = 1 }
        val started = CountDownLatch(1)
        val client = CronetClient.Builder(TestEngine { callback ->
            object : FakeRequest(callback, data, info) {
                override fun start() = started.countDown()
            }
        }).setDispatcher(dispatcher).build()
        val blocker = client.newCall(request.newBuilder().tag("other").build())
        blocker.enqueue(okcronet.TestCallback(failure = {}))
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val terminal = CompletableFuture<Throwable?>()
            EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    terminal.complete(t)
                }
            })
            client.cancelAll("screen")
            assertEquals(0, dispatcher.queuedCallsCount())
            assertEquals("Request canceled", terminal.get(2, TimeUnit.SECONDS)?.message)
            assertFalse(blocker.isCanceled)
        } finally {
            blocker.cancel()
        }
    }

    @Test
    fun cancelInterruptsABlockingInterceptorSource() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    interrupted.countDown()
                    throw e
                }
                return -1
            }
        }
        val client = CronetClient.Builder(TestEngine { error("intercepted") }).addInterceptor {
            Response.Builder().requestParameter(it.request()).urlResponseInfo(info)
                .body(source.buffer().asResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        val terminal = CompletableFuture<Throwable?>()
        val events = EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                terminal.complete(t)
            }
        })
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            events.cancel()
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertTrue(terminal.get(2, TimeUnit.SECONDS) is IOException)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancelInsideListenerStopsAlreadyBufferedEvents() {
        val client = CronetClient.Builder(TestEngine { FakeRequest(it, data, info) }).build()
        assertCancelAfterFirstEvent(client)
    }

    @Test
    fun cancelInsideListenerAlsoStopsASyntheticInterceptorResponse() {
        val client = CronetClient.Builder(TestEngine { error("intercepted") }).addInterceptor {
            Response.Builder()
                .requestParameter(it.request())
                .urlResponseInfo(info)
                .body(data.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        assertCancelAfterFirstEvent(client)
    }

    private fun assertCancelAfterFirstEvent(client: CronetClient) {
        val messages = CopyOnWriteArrayList<String>()
        val result = CompletableFuture<Throwable?>()
        EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                messages += data
                eventSource.cancel()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                result.complete(t)
            }

            override fun onClosed(eventSource: EventSource) {
                result.complete(null)
            }
        })
        assertTrue(result.get(2, TimeUnit.SECONDS) is IOException)
        assertEquals(listOf("中文"), messages)
    }
}
