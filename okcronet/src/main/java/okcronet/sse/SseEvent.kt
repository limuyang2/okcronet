package okcronet.sse

import okcronet.http.Response

/** A snapshot since collection began. Byte counts include decoded body prefetch when available. */
data class SseMetrics(
    val responseHeadersDurationMillis: Long,
    val firstEventDurationMillis: Long?,
    val eventCount: Long,
    val receivedBytes: Long,
    val lastEventId: String?,
    val durationMillis: Long,
    val negotiatedProtocol: String?
)

/** Ordered session notifications. Failures are propagated as exceptions, never as Closed. */
sealed interface SseEvent {
    val metrics: SseMetrics

    /** Contains response metadata and an empty body. */
    data class Open(val response: Response, override val metrics: SseMetrics) : SseEvent

    data class Message(val event: ServerSentEvent, override val metrics: SseMetrics) : SseEvent {
        val id get() = event.id
        val type get() = event.type
        val data get() = event.data
        val retryMillis get() = event.retryMillis
    }

    data class Comment(val comment: String, override val metrics: SseMetrics) : SseEvent
    data class Retry(val retryMillis: Long, override val metrics: SseMetrics) : SseEvent
    data class Closed(override val metrics: SseMetrics) : SseEvent
}
