package io.github.limuyang2.okcronet

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import io.github.limuyang2.okcronet.demo.DemoViewModel
import io.github.limuyang2.okcronet.demo.RequestLogEntry
import io.github.limuyang2.okcronet.demo.TransferStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.Dispatcher
import okcronet.HttpStatusException
import okcronet.TimeoutPhase
import okcronet.coroutines.awaitString
import okcronet.coroutines.awaitResponse
import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okcronet.sse.EventSource
import okcronet.sse.EventSourceListener
import okcronet.sse.EventSourceOptions
import okcronet.sse.EventSources
import okcronet.sse.ServerSentEvent
import okcronet.sse.SseEvent
import okcronet.sse.SseReconnectPolicy
import okcronet.sse.eventSourceFlow
import okcronet.sse.eventSourceSessionFlow
import okio.buffer
import okio.source
import org.chromium.net.CronetEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Uses the opt-in localhost policy and real Cronet, including the Demo logging interceptor. */
class EventStreamLoopbackTest {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
        soTimeout = 8000
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val engine = CronetEngine.Builder(InstrumentationRegistry.getInstrumentation().targetContext).build()
    private val client = CronetClient.Builder(engine)
        .setDispatcher(Dispatcher().apply { maxRequestsPerHost = 1 })
        .addInterceptor(LogInterceptor())
        .setCallTimeoutMillis(7000)
        .build()
    private val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/events")
        .tag("sse").build()

    @After
    fun close() {
        client.cancelAll()
        server.close()
        worker.shutdownNow()
        engine.shutdown()
    }

    @Test
    fun firstEventArrivesBeforeEofAndStoppingCollectionDisconnects() {
        val finished = worker.submit {
            server.accept().use { socket ->
                socket.receive("GET")
                socket.sendEvents("id: 9\rdata: 第一条\r\r")
                socket.awaitDisconnect()
            }
        }
        val event = runBlocking { withTimeout(5000) { client.eventSourceFlow(request).first() } }
        assertEquals(ServerSentEvent("9", null, "第一条"), event)
        finished.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun reconnectsWithLastEventIdAndStopsOn204() {
        val finished = worker.submit {
            server.accept().use { socket ->
                socket.receive("GET")
                socket.sendEvents("retry: 10\nid: 42\ndata: first\n\nid: 43\ndata: partial")
            }
            server.accept().use { socket ->
                val headers = socket.receive("GET")
                assertTrue(headers.any { it.equals("Last-Event-ID: 42", ignoreCase = true) })
                socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
            }
        }
        val options = EventSourceOptions.Builder()
            .reconnectPolicy(SseReconnectPolicy.Builder().maxRetries(2).jitter(0.0).build())
            .build()
        val events = runBlocking { withTimeout(5000) { client.eventSourceSessionFlow(request, options).toList() } }
        finished.get(5, TimeUnit.SECONDS)
        assertEquals("first", events.filterIsInstance<SseEvent.Message>().single().data)
        assertEquals(10L, events.filterIsInstance<SseEvent.Reconnecting>().single().delayMillis)
        val closed = events.filterIsInstance<SseEvent.Closed>().single()
        assertEquals(1, closed.metrics.reconnectCount)
        assertEquals("42", closed.metrics.lastEventId)
    }

    @Test
    fun demoShowsLiveEventsAndStopsAnOpenPost() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = DemoViewModel(context.applicationContext as Application)
        val json = """{"stream":true}"""
        val finished = worker.submit {
            server.accept().use { socket ->
                socket.receive("POST", json)
                socket.sendEvents(": ping\nretry: 1234\nid: 12\nevent: delta\ndata: 你好\n\n")
                socket.awaitDisconnect()
            }
        }
        runBlocking {
            withContext(Dispatchers.Main) {
                model.editEvents(request.url.toString(), true, json)
                model.startEvents()
                try {
                    val state = withTimeout(5000) { model.events.first { it.eventCount == 1L } }
                    assertEquals(TransferStatus.Running, state.status)
                    assertTrue(state.messages.single().contains("你好"))
                    assertEquals(1L, state.commentCount)
                    assertEquals(1234L, state.retryMillis)
                    val metrics = checkNotNull(state.metrics)
                    assertEquals("12", metrics.lastEventId)
                    assertTrue(metrics.receivedBytes > 0)
                    assertTrue(metrics.firstEventDurationMillis!! >= metrics.responseHeadersDurationMillis)
                    assertTrue(model.logs.value.single().bodyPreview.contains("已跳过正文预览"))
                } finally {
                    model.stopEvents()
                }
                assertEquals(TransferStatus.Canceled, model.events.value.status)
            }
        }
        finished.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun heartbeatOnlyConnectionTimesOutAndLogsHideCredentials() {
        val finished = worker.submit {
            server.accept().use { socket ->
                socket.receive("GET")
                socket.sendEvents(": ping\nretry: 10\n")
                socket.awaitDisconnect()
            }
        }
        val captured = CompletableFuture<RequestLogEntry>()
        val logClient = CronetClient.Builder(engine).addInterceptor(
            LogInterceptor(onCaptured = { captured.complete(it) })
        ).build()
        val authenticated = request.newBuilder().header("Authorization", "Bearer private")
            .header("X-Api-Key", "private").build()
        val options = EventSourceOptions.Builder().firstEventTimeoutMillis(700).build()
        val seen = mutableListOf<SseEvent>()
        val error = assertThrows(CronetTimeoutException::class.java) {
            runBlocking {
                withTimeout(5000) {
                    logClient.eventSourceSessionFlow(authenticated, options).collect { seen += it }
                }
            }
        }
        assertEquals(TimeoutPhase.FIRST_EVENT, error.phase)
        assertTrue(seen.first() is SseEvent.Open)
        assertEquals("ping", (seen[1] as SseEvent.Comment).comment)
        assertEquals(10L, (seen.last() as SseEvent.Retry).retryMillis)
        assertFalse(captured.get(1, TimeUnit.SECONDS).requestHeaders.any { "private" in it.value })
        finished.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun managedHttpFailureCapturesOnlyTheRequestedPrefixAndRedactsResponseLogs() {
        val finished = worker.submit {
            server.accept().use { socket ->
                socket.receive("GET", stream = false)
                socket.getOutputStream().write(
                    ("HTTP/1.1 429 Too Many Requests\r\nContent-Type: text/plain\r\n" +
                        "Retry-After: 10\r\nX-Request-ID: abc\r\nSet-Cookie: token=private\r\n" +
                        "Connection: close\r\n\r\nlimited").toByteArray()
                )
                socket.awaitDisconnect()
            }
        }
        val captured = CompletableFuture<RequestLogEntry>()
        val logClient = CronetClient.Builder(engine).addInterceptor(
            LogInterceptor(onCaptured = { captured.complete(it) })
        ).build()
        val call = logClient.newCall(request.newBuilder().errorBodyPreview(3, 1000).build())
        val failure = assertThrows(HttpStatusException::class.java) {
            runBlocking { withTimeout(5000) { call.awaitString() } }
        }
        assertEquals(429, failure.code)
        assertEquals("abc", failure.requestId)
        assertEquals(10000L, failure.retryAfterMillis)
        assertEquals("lim", failure.errorBodyPreview?.utf8())
        val headers = captured.get(1, TimeUnit.SECONDS).responseHeaders
        assertEquals("██", headers.first { it.name.equals("Set-Cookie", true) }.value)
        finished.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun postReceivesMultilineDataAndDropsIncompleteEventAtEof() {
        val json = """{"stream":true}"""
        val finished = worker.submit {
            server.accept().use { socket ->
                socket.receive("POST", json)
                socket.sendEvents("\uFEFF: ping\r\nid: p\nevent: delta\ndata: 你\ndata: 好\n\ndata: incomplete\n")
            }
        }
        val post = request.newBuilder().post(json.toRequestBody("application/json".toMediaType())).build()
        val events = runBlocking { withTimeout(5000) { client.eventSourceFlow(post).toList() } }
        finished.get(5, TimeUnit.SECONDS)
        assertEquals(listOf(ServerSentEvent("p", "delta", "你\n好")), events)
    }

    @Test
    fun sameHostStillServesRegularRequestsAndTagCancelClosesIdleSubscription() {
        val finished = worker.submit {
            server.accept().use { stream ->
                stream.receive("GET")
                stream.sendEvents("data: ready\n\n")
                server.accept().use { ordinary ->
                    ordinary.receive("GET", stream = false)
                    ordinary.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray()
                    )
                }
                stream.awaitDisconnect()
            }
        }
        val ready = CompletableFuture<String>()
        val failure = CompletableFuture<Throwable?>()
        EventSources.createFactory(client).newEventSource(request, object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                ready.complete(data)
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                ready.completeExceptionally(t ?: IOException("Subscription failed"))
                failure.complete(t)
            }
        })
        assertEquals("ready", ready.get(4, TimeUnit.SECONDS))
        val other = client.newCall(request.newBuilder().tag("other").build())
        val text = runBlocking { withTimeout(3000) { other.awaitResponse { it.body!!.string() } } }
        assertEquals("ok", text)
        client.cancelAll("sse")
        assertEquals("Request canceled", failure.get(3, TimeUnit.SECONDS)?.message)
        finished.get(4, TimeUnit.SECONDS)
    }

    private fun Socket.receive(method: String, body: String = "", stream: Boolean = true): List<String> {
        soTimeout = 7000
        val input = source().buffer()
        assertTrue(input.readUtf8LineStrict().startsWith("$method /events "))
        val headers = generateSequence { input.readUtf8LineStrict() }.takeWhile { it.isNotEmpty() }.toList()
        if (stream) assertTrue(headers.any { it.equals("Accept: text/event-stream", ignoreCase = true) })
        if (body.isNotEmpty()) assertEquals(body, input.readUtf8(body.toByteArray().size.toLong()))
        return headers
    }

    private fun Socket.sendEvents(events: String) {
        val out = getOutputStream()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n" +
            "Connection: close\r\n\r\n").toByteArray())
        for (byte in events.toByteArray()) out.write(byte.toInt())
        out.flush()
    }

    private fun Socket.awaitDisconnect() {
        try {
            assertEquals(-1, getInputStream().read())
        } catch (_: SocketException) {
            // Cronet may reset the socket instead of sending FIN.
        }
    }
}
