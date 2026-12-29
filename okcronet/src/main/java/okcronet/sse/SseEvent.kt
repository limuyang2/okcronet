package okcronet.sse

import okcronet.http.Response
import java.io.IOException

/**
 * A snapshot since collection began, across all attempts. The first headers duration is zero
 * until a response arrives. Byte counts include decoded body prefetch when available.
 */
data class SseMetrics @JvmOverloads constructor(
    val responseHeadersDurationMillis: Long,
    val firstEventDurationMillis: Long?,
    val eventCount: Long,
    val receivedBytes: Long,
    val lastEventId: String?,
    val durationMillis: Long,
    val negotiatedProtocol: String?,
    /** Number of additional connections started, excluding the first request. */
    val reconnectCount: Int = 0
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

    /** [attempt] is one-based. A null [cause] means the previous stream reached normal EOF. */
    data class Reconnecting(
        val attempt: Int,
        val delayMillis: Long,
        val cause: IOException?,
        override val metrics: SseMetrics
    ) : SseEvent

    data class Closed(override val metrics: SseMetrics) : SseEvent
}
