package okcronet.sse

import okcronet.CronetTimeoutException
import okcronet.HttpStatusException
import okcronet.TimeoutPhase
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.math.pow
import kotlin.random.Random

/** Opt-in, bounded retries for bodyless GET subscriptions. The budget spans the whole session. */
class SseReconnectPolicy private constructor(
    val maxRetries: Int,
    val initialDelayMillis: Long,
    val maxDelayMillis: Long,
    val multiplier: Double,
    val jitter: Double,
    val retryOnHttp429: Boolean,
    val retryOnHttp503: Boolean
) {
    class Builder {
        private var maxRetries = 5
        private var initialDelayMillis = 1_000L
        private var maxDelayMillis = 30_000L
        private var multiplier = 2.0
        private var jitter = 0.2
        private var retryOnHttp429 = false
        private var retryOnHttp503 = false

        /** Number of additional requests after the first one. Zero disables retries. */
        fun maxRetries(value: Int) = apply {
            require(value >= 0) { "maxRetries must be non-negative" }
            maxRetries = value
        }

        fun initialDelayMillis(value: Long) = apply {
            require(value >= 0) { "initialDelayMillis must be non-negative" }
            initialDelayMillis = value
        }

        /** Caps local backoff and SSE retry hints. HTTP Retry-After is always a lower bound. */
        fun maxDelayMillis(value: Long) = apply {
            require(value >= 0) { "maxDelayMillis must be non-negative" }
            maxDelayMillis = value
        }

        fun multiplier(value: Double) = apply {
            require(value.isFinite() && value >= 1.0) { "multiplier must be finite and at least 1" }
            multiplier = value
        }

        /** Fractional variation around the exponential delay, from 0 (disabled) to 1. */
        fun jitter(value: Double) = apply {
            require(value in 0.0..1.0) { "jitter must be between 0 and 1" }
            jitter = value
        }

        fun retryOnHttp429(enabled: Boolean) = apply { retryOnHttp429 = enabled }

        fun retryOnHttp503(enabled: Boolean) = apply { retryOnHttp503 = enabled }

        fun build(): SseReconnectPolicy {
            require(maxDelayMillis >= initialDelayMillis) { "maxDelayMillis must be at least initialDelayMillis" }
            return SseReconnectPolicy(
                maxRetries, initialDelayMillis, maxDelayMillis, multiplier, jitter, retryOnHttp429, retryOnHttp503
            )
        }
    }

    internal fun canRetry(failure: IOException): Boolean = when (failure) {
        is HttpStatusException -> when (failure.code) {
            429 -> retryOnHttp429
            503 -> retryOnHttp503
            else -> false
        }
        is CronetTimeoutException -> when (failure.phase) {
            TimeoutPhase.READ, TimeoutPhase.RESPONSE_HEADERS, TimeoutPhase.FIRST_EVENT -> true
            else -> false
        }
        is SocketTimeoutException -> true
        is ProtocolException, is SSLHandshakeException, is SSLPeerUnverifiedException, is InterruptedIOException -> false
        else -> failure.cause !is RuntimeException
    }

    internal fun delayMillis(attempt: Int, retryMillis: Long?, retryAfterMillis: Long?): Long {
        val base = minOf(retryMillis ?: initialDelayMillis, maxDelayMillis)
        val scaled = if (base == 0L) 0.0 else minOf(maxDelayMillis.toDouble(), base * multiplier.pow(attempt - 1))
        val factor = if (jitter == 0.0) 1.0 else 1.0 + jitter * (2 * Random.nextDouble() - 1)
        val local = (scaled * factor).toLong().coerceIn(if (retryMillis == null) 0L else base, maxDelayMillis)
        return maxOf(local, retryAfterMillis ?: 0L)
    }
}
