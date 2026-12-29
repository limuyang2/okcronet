package okcronet.sse

import okcronet.http.Request
import okcronet.http.Response

/** A single subscription. Cancel it when the listener no longer needs events. */
interface EventSource {
    fun request(): Request
    fun cancel()

    /** Latest session snapshot, including the final counts in onClosed and onFailure. */
    val metrics: SseMetrics? get() = null

    fun interface Factory {
        fun newEventSource(request: Request, listener: EventSourceListener): EventSource
    }
}

/** Callbacks are serial on background threads. Response metadata has an empty body. */
abstract class EventSourceListener {
    open fun onOpen(eventSource: EventSource, response: Response) = Unit
    open fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) = Unit
    open fun onComment(eventSource: EventSource, comment: String) = Unit
    open fun onRetry(eventSource: EventSource, retryMillis: Long) = Unit

    /** Called after releasing the previous response and before waiting for another request. */
    open fun onReconnecting(eventSource: EventSource, event: SseEvent.Reconnecting) = Unit
    open fun onClosed(eventSource: EventSource) = Unit
    open fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) = Unit
}

/** [retryMillis] is the latest valid server hint, including hints from earlier connections. */
data class ServerSentEvent(
    val id: String?,
    val type: String?,
    val data: String,
    val retryMillis: Long? = null
)

class EventSourceOptions private constructor(
    val idleTimeoutMillis: Long,
    val firstEventTimeoutMillis: Long,
    val maxEventBytes: Int,
    val reconnectPolicy: SseReconnectPolicy?,
    val sessionTimeoutMillis: Long
) {
    class Builder {
        private var idleTimeoutMillis = 0L
        private var firstEventTimeoutMillis = 0L
        private var maxEventBytes = 1024 * 1024
        private var reconnectPolicy: SseReconnectPolicy? = null
        private var sessionTimeoutMillis = 0L

        /** Disabled by default. Only a GET without a body can be replayed. */
        fun reconnectPolicy(policy: SseReconnectPolicy?) = apply { reconnectPolicy = policy }

        /** Overall subscription lifetime including backoff. Zero disables this additional limit. */
        fun sessionTimeoutMillis(value: Long) = apply {
            require(value >= 0) { "sessionTimeoutMillis must be non-negative" }
            sessionTimeoutMillis = value
        }

        /** Idle wait for body bytes after opening. Zero disables the idle timeout. */
        fun idleTimeoutMillis(value: Long) = apply {
            require(value >= 0) { "idleTimeoutMillis must be non-negative" }
            idleTimeoutMillis = value
        }

        /** Time from accepting headers to the first data event. Heartbeats never reset it. */
        fun firstEventTimeoutMillis(value: Long) = apply {
            require(value >= 0) { "firstEventTimeoutMillis must be non-negative" }
            firstEventTimeoutMillis = value
        }

        /** Limits both a raw line and the UTF-8 data of one event, including joining LFs. */
        fun maxEventBytes(value: Int) = apply {
            require(value > 0) { "maxEventBytes must be positive" }
            maxEventBytes = value
        }

        fun build() = EventSourceOptions(
            idleTimeoutMillis, firstEventTimeoutMillis, maxEventBytes, reconnectPolicy, sessionTimeoutMillis
        )
    }

    internal companion object {
        val DEFAULT = Builder().build()
    }
}
