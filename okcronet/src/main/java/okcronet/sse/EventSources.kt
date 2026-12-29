package okcronet.sse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okcronet.Call
import okcronet.Callback
import okcronet.CronetTimeoutException
import okcronet.TimeoutPhase
import okcronet.coroutines.checkStreamActive
import okcronet.coroutines.readStreamItem
import okcronet.coroutines.streamFlow
import okcronet.coroutines.useResponse
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.ResponseBody
import okcronet.sse.ServerSentEventReader.Frame
import okcronet.throwHttpStatus
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit

object EventSources {
    @JvmStatic
    @JvmOverloads
    fun createFactory(
        client: Call.Factory,
        options: EventSourceOptions = EventSourceOptions.DEFAULT
    ): EventSource.Factory = EventSource.Factory { request, listener ->
        val call = client.newCall(request.eventStreamRequest().streaming())
        RealEventSource(call, listener, options).also { call.enqueue(it) }
    }
}

/** A cold, single-connection flow. HTTP 204 completes without emitting any events. */
fun Call.Factory.eventSourceFlow(
    request: Request,
    options: EventSourceOptions = EventSourceOptions.DEFAULT
): Flow<ServerSentEvent> = eventSourceSessionFlow(request, options).transform { event ->
    if (event is SseEvent.Message) emit(event.event)
}

/** Includes connection metadata, heartbeats and retry hints. HTTP 204 emits only Closed. */
fun Call.Factory.eventSourceSessionFlow(
    request: Request,
    options: EventSourceOptions = EventSourceOptions.DEFAULT
): Flow<SseEvent> = streamFlow(request.eventStreamRequest()) { response, started, deliver ->
    readEvents(response, started, options, deliver)
}

private fun Request.eventStreamRequest(): Request {
    val builder = newBuilder().disableCache()
    if (header("Accept") == null) builder.header("Accept", "text/event-stream")
    return builder.build()
}

private fun Response.metadata() = newBuilder().body(ResponseBody.EMPTY).build()

private suspend fun Call.readEvents(
    response: Response,
    started: Long,
    options: EventSourceOptions,
    deliver: suspend (SseEvent) -> Unit
) {
    val opened = System.nanoTime()
    val headersMillis = TimeUnit.NANOSECONDS.toMillis(opened - started)
    val protocol = response.negotiatedProtocol
    val initialId = response.request.header("Last-Event-ID")?.takeIf { it.isNotEmpty() }
    if (response.code == 204) {
        deliver(SseEvent.Closed(SseMetrics(headersMillis, null, 0, 0, initialId, headersMillis, protocol)))
        return
    }
    if (response.code != 200) throwHttpStatus(response)
    val body = response.body ?: throw ProtocolException("Missing event stream body")
    val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
        ?: response.header("Content-Type")?.substringBefore(';')?.trim(' ', '\t')
    if (!mime.equals("text/event-stream", ignoreCase = true)) {
        throw ProtocolException("Expected text/event-stream but received $mime")
    }
    val source = body.source()
    source.timeout().timeout(options.idleTimeoutMillis, TimeUnit.MILLISECONDS)
    val reader = ServerSentEventReader(source, options.maxEventBytes, initialId)
    var count = 0L
    var firstMillis: Long? = null

    fun metrics() = SseMetrics(
        responseHeadersDurationMillis = headersMillis,
        firstEventDurationMillis = firstMillis,
        eventCount = count,
        receivedBytes = response.downloadControl?.receivedBytes ?: reader.consumedBytes,
        lastEventId = reader.lastId,
        durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
        negotiatedProtocol = protocol
    )

    deliver(SseEvent.Open(response.metadata(), metrics()))
    while (true) {
        val frame = if (firstMillis == null && options.firstEventTimeoutMillis > 0) {
            readBeforeFirstEvent(reader, opened, options.firstEventTimeoutMillis)
        } else {
            readStreamItem(reader::nextFrame)
        }
        when (frame) {
            null -> break
            is Frame.Message -> {
                if (firstMillis == null) firstMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                count++
                deliver(SseEvent.Message(frame.event, metrics()))
            }
            is Frame.Comment -> deliver(SseEvent.Comment(frame.comment, metrics()))
            is Frame.Retry -> deliver(SseEvent.Retry(frame.millis, metrics()))
        }
    }
    deliver(SseEvent.Closed(metrics()))
}

// Each control frame shares the same deadline. A real EOF must remain distinct from timeout.
private suspend fun Call.readBeforeFirstEvent(
    reader: ServerSentEventReader,
    opened: Long,
    timeoutMillis: Long
): Frame? {
    checkStreamActive()
    val remaining = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - opened)
    var frame: Frame? = null
    val completed = withTimeoutOrNull(remaining) {
        try {
            frame = readStreamItem(reader::nextFrame)
            true
        } catch (failure: IOException) {
            // An interrupted Cronet read reports InterruptedIOException.
            currentCoroutineContext().ensureActive()
            throw failure
        }
    }
    checkStreamActive()
    if (completed == null) {
        throw CronetTimeoutException("First SSE event timed out", TimeoutPhase.FIRST_EVENT)
    }
    return frame
}

private class RealEventSource(
    private val call: Call,
    private val listener: EventSourceListener,
    private val options: EventSourceOptions
) : EventSource, Callback {
    private val started = System.nanoTime()
    @Volatile private var canceled = false
    @Volatile private var reader: Job? = null

    override fun request() = call.request()

    override fun cancel() {
        canceled = true
        // An interceptor may supply its own body after the network Call has finished.
        reader?.cancel() ?: call.cancel()
    }

    override fun onFailure(call: Call, e: IOException) {
        CoroutineScope(Dispatchers.IO).launch {
            listener.onFailure(this@RealEventSource, e, null)
        }
    }

    override fun onResponse(call: Call, response: Response) {
        CoroutineScope(Dispatchers.IO).launch {
            reader = coroutineContext.job
            if (canceled) coroutineContext.job.cancel()
            try {
                call.useResponse(response) {
                    call.readEvents(response, started, options, ::dispatch)
                }
            } catch (failure: Exception) {
                val error = if (canceled && failure is CancellationException) {
                    IOException("Request canceled", failure)
                } else failure
                listener.onFailure(this@RealEventSource, error, response.metadata())
                return@launch
            } finally {
                reader = null
            }
            listener.onClosed(this@RealEventSource)
        }
    }

    private fun dispatch(event: SseEvent) {
        when (event) {
            is SseEvent.Open -> listener.onOpen(this, event.response)
            is SseEvent.Message -> listener.onEvent(this, event.id, event.type, event.data)
            is SseEvent.Comment -> listener.onComment(this, event.comment)
            is SseEvent.Retry -> listener.onRetry(this, event.retryMillis)
            is SseEvent.Closed -> Unit // Notify after resource cleanup.
        }
    }
}
