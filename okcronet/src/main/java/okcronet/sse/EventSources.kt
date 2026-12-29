package okcronet.sse

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import okcronet.Call
import okcronet.http.Request
import java.util.concurrent.atomic.AtomicBoolean

object EventSources {
    @JvmStatic
    @JvmOverloads
    fun createFactory(
        client: Call.Factory,
        options: EventSourceOptions = EventSourceOptions.DEFAULT
    ): EventSource.Factory = EventSource.Factory { request, listener ->
        val session = SseSession(client, request.eventStreamRequest(), options)
        // Register and enqueue before returning the handle, even for immediate tag cancellation.
        CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            var dispatched = false
            try {
                session.collect { event ->
                    // A synchronous interceptor can complete awaitResponse on the calling thread.
                    if (!dispatched) {
                        yield()
                        dispatched = true
                    }
                    when (event) {
                        is SseEvent.Open -> listener.onOpen(session, event.response)
                        is SseEvent.Message -> listener.onEvent(session, event.id, event.type, event.data)
                        is SseEvent.Comment -> listener.onComment(session, event.comment)
                        is SseEvent.Retry -> listener.onRetry(session, event.retryMillis)
                        is SseEvent.Reconnecting -> listener.onReconnecting(session, event)
                        is SseEvent.Closed -> Unit
                    }
                }
            } catch (failure: Exception) {
                if (!dispatched) yield()
                listener.onFailure(session, failure, session.responseMetadata)
                return@launch
            }
            listener.onClosed(session)
        }
        session
    }
}

/** A cold flow of messages only. Each collection starts a fresh subscription. */
fun Call.Factory.eventSourceFlow(
    request: Request,
    options: EventSourceOptions = EventSourceOptions.DEFAULT
): Flow<ServerSentEvent> = eventSourceSessionFlow(request, options).transform { event ->
    if (event is SseEvent.Message) emit(event.event)
}

/** Includes connection metadata, heartbeats, retry hints and optional reconnect notifications. */
fun Call.Factory.eventSourceSessionFlow(
    request: Request,
    options: EventSourceOptions = EventSourceOptions.DEFAULT
): Flow<SseEvent> {
    val collected = if (request.body?.isOneShot() == true) AtomicBoolean() else null
    val streamRequest = request.eventStreamRequest()
    return flow {
        check(collected == null || collected.compareAndSet(false, true)) {
            "A one-shot request body cannot be collected twice"
        }
        SseSession(this@eventSourceSessionFlow, streamRequest, options).collect { emit(it) }
    }
}

private fun Request.eventStreamRequest(): Request {
    val builder = newBuilder().disableCache()
    if (header("Accept") == null) builder.header("Accept", "text/event-stream")
    return builder.build().streaming()
}
