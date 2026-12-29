package okcronet.sse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okcronet.Call
import okcronet.Callback
import okcronet.coroutines.consumeStream
import okcronet.coroutines.streamFlow
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.ResponseBody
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
        val call = client.newCall(request.eventStreamRequest())
        RealEventSource(call, listener, options).also { call.enqueue(it) }
    }
}

/** A cold, single-connection flow. HTTP 204 completes without emitting any events. */
fun Call.Factory.eventSourceFlow(
    request: Request,
    options: EventSourceOptions = EventSourceOptions.DEFAULT
): Flow<ServerSentEvent> = streamFlow(request.eventStreamRequest()) { response ->
    response.eventReader(options)
}

private fun Request.eventStreamRequest(): Request {
    val builder = newBuilder().disableCache()
    if (header("Accept") == null) builder.header("Accept", "text/event-stream")
    return builder.build()
}

private fun Response.eventReader(options: EventSourceOptions): (() -> ServerSentEvent?)? {
    if (code == 204) return null
    if (code != 200) throw ProtocolException("HTTP $code $message")
    val body = body ?: throw ProtocolException("Missing event stream body")
    val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
        ?: header("Content-Type")?.substringBefore(';')?.trim(' ', '\t')
    if (!mime.equals("text/event-stream", ignoreCase = true)) {
        throw ProtocolException("Expected text/event-stream but received $mime")
    }
    val source = body.source()
    source.timeout().timeout(options.idleTimeoutMillis, TimeUnit.MILLISECONDS)
    val lastId = request.header("Last-Event-ID")?.takeIf { it.isNotEmpty() }
    return ServerSentEventReader(source, options.maxEventBytes, lastId)::nextEvent
}

private class RealEventSource(
    private val call: Call,
    private val listener: EventSourceListener,
    private val options: EventSourceOptions
) : EventSource, Callback {
    @Volatile private var canceled = false
    @Volatile private var reader: Job? = null

    override fun request() = call.request()

    override fun cancel() {
        canceled = true
        // A synthetic interceptor response can outlive its already-finished Call.
        // Once the reader owns the body its cancellation also cancels the Call.
        reader?.cancel() ?: call.cancel()
    }

    override fun onFailure(call: Call, e: IOException) {
        CoroutineScope(Dispatchers.IO).launch {
            listener.onFailure(this@RealEventSource, e, null)
        }
    }

    override fun onResponse(call: Call, response: Response) {
        // Return the dispatcher's host slot even when the stream never ends.
        CoroutineScope(Dispatchers.IO).launch {
            val metadata = response.newBuilder().body(ResponseBody.EMPTY).build()
            reader = coroutineContext.job
            if (canceled) coroutineContext.job.cancel()
            try {
                call.consumeStream(response, { stream ->
                    val next = stream.eventReader(options)
                    if (next != null) listener.onOpen(this@RealEventSource, metadata)
                    next
                }) { event ->
                    listener.onEvent(this@RealEventSource, event.id, event.type, event.data)
                }
            } catch (failure: Exception) {
                val error = if (canceled && failure is CancellationException) {
                    IOException("Request canceled", failure)
                } else failure
                listener.onFailure(this@RealEventSource, error, metadata)
                return@launch
            } finally {
                reader = null
            }
            listener.onClosed(this@RealEventSource)
        }
    }
}
