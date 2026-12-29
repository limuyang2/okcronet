package okcronet.sse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import okcronet.Call
import okcronet.CronetTimeoutException
import okcronet.HttpStatusException
import okcronet.RealCall
import okcronet.TimeoutPhase
import okcronet.coroutines.awaitResponse
import okcronet.coroutines.checkStreamActive
import okcronet.coroutines.readStreamItem
import okcronet.coroutines.useResponse
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.ResponseBody
import okcronet.sse.ServerSentEventReader.Frame
import okcronet.throwHttpStatus
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

/** One collection or listener. Only cancel() can run concurrently with the session loop. */
internal class SseSession(
    private val client: Call.Factory,
    private val original: Request,
    private val options: EventSourceOptions
) : EventSource {
    private val policy = options.reconnectPolicy?.takeIf { original.method == "GET" && original.body == null }
    private val started = System.nanoTime()
    private var lastId = original.header(LAST_ID)?.takeIf { it.isNotEmpty() }
    private var retryMillis: Long? = null
    private var reconnectCount = 0
    private var headersMillis: Long? = null
    private var firstMillis: Long? = null
    private var eventCount = 0L
    private var receivedBytes = 0L
    private var protocol: String? = null

    var responseMetadata: Response? = null
        private set

    @Volatile
    override var metrics: SseMetrics? = null
        private set

    @Volatile private var job: Job? = null

    override fun request() = original

    override fun cancel() {
        job?.cancel(SubscriptionCanceled())
    }

    suspend fun collect(deliver: suspend (SseEvent) -> Unit) {
        try {
            coroutineScope {
                val first = client.newCall(original)
                job = coroutineContext.job
                val dispatcher = (first as? RealCall)?.client?.dispatcher
                val cancelSubscription = { this@SseSession.cancel() }
                dispatcher?.trackSubscription(original, cancelSubscription)
                try {
                    if (options.sessionTimeoutMillis == 0L) {
                        runAttempts(first, deliver)
                    } else {
                        withTimeoutOrNull(options.sessionTimeoutMillis.milliseconds) { runAttempts(first, deliver) }
                            ?: throw CronetTimeoutException("SSE session timed out", TimeoutPhase.SSE_SESSION)
                    }
                } finally {
                    dispatcher?.releaseSubscription(cancelSubscription)
                    job = null
                    snapshot()
                }
            }
        } catch (canceled: SubscriptionCanceled) {
            currentCoroutineContext().ensureActive()
            throw IOException("Request canceled", canceled)
        }
        deliver(SseEvent.Closed(checkNotNull(metrics)))
    }

    private suspend fun runAttempts(first: Call, deliver: suspend (SseEvent) -> Unit) {
        var call = first
        while (true) {
            responseMetadata = null
            var downstreamFailed = false
            val failure = try {
                call.useResponse(call.awaitResponse()) { response ->
                    responseMetadata = response.newBuilder().body(ResponseBody.EMPTY).build()
                    if (headersMillis == null) headersMillis = elapsed()
                    protocol = response.negotiatedProtocol
                    if (response.code != 204) {
                        call.readEvents(response) { event ->
                            // Never interpret an IOException thrown by a collector/listener as network loss.
                            try {
                                deliver(event)
                            } catch (e: IOException) {
                                downstreamFailed = true
                                throw e
                            }
                        }
                    }
                }
                if (responseMetadata?.code == 204) return
                null
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (downstreamFailed || call.isCanceled || policy?.canRetry(e) != true) throw e
                e
            }

            // The original request may have been rewritten, even on a failure before headers.
            val replayable = (responseMetadata?.request ?: call.request()).method == "GET" &&
                (call as? RealCall)?.hasNonGetExchange != true
            if (policy == null || reconnectCount >= policy.maxRetries || !replayable) {
                if (failure != null) throw failure
                return
            }
            val next = resumeRequest()
            val attempt = reconnectCount + 1
            val wait = policy.delayMillis(attempt, retryMillis, (failure as? HttpStatusException)?.retryAfterMillis)
            deliver(SseEvent.Reconnecting(attempt, wait, failure, snapshot()))
            delay(wait.milliseconds)
            currentCoroutineContext().ensureActive()
            reconnectCount = attempt
            call = client.newCall(next)
        }
    }

    private fun resumeRequest(): Request {
        val headers = original.headers.newBuilder().removeAll(LAST_ID)
        lastId?.let { id ->
            // HTTP field values cannot preserve leading/trailing whitespace or control bytes.
            if (id.trim() != id || id.any { (it < ' ' && it != '\t') || it == '\u007f' }) {
                throw ProtocolException("Invalid Last-Event-ID header value")
            }
            headers.addUnsafeNonAscii(LAST_ID, id)
        }
        return original.newBuilder().headers(headers.build()).build()
    }

    private suspend fun Call.readEvents(response: Response, deliver: suspend (SseEvent) -> Unit) {
        val opened = System.nanoTime()
        if (response.code != 200) throwHttpStatus(response)
        val body = response.body ?: throw ProtocolException("Missing event stream body")
        val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
            ?: response.header("Content-Type")?.substringBefore(';')?.trim(' ', '\t')
        if (!mime.equals("text/event-stream", ignoreCase = true)) {
            throw ProtocolException("Expected text/event-stream but received $mime")
        }
        val source = body.source()
        source.timeout().timeout(options.idleTimeoutMillis, TimeUnit.MILLISECONDS)
        if (reconnectCount == 0) lastId = response.request.header(LAST_ID)?.takeIf { it.isNotEmpty() }
        val reader = ServerSentEventReader(source, options.maxEventBytes, lastId, retryMillis)
        var waitingForFirst = options.firstEventTimeoutMillis > 0L
        val previousBytes = receivedBytes
        deliver(SseEvent.Open(checkNotNull(responseMetadata), snapshot()))
        while (true) {
            val frame = try {
                if (waitingForFirst) readBeforeFirstEvent(reader, opened, options.firstEventTimeoutMillis)
                else readStreamItem(reader::nextFrame)
            } finally {
                // An id-only block can commit before an I/O failure without returning a frame.
                lastId = reader.lastId
                receivedBytes = previousBytes + (response.downloadControl?.receivedBytes ?: reader.consumedBytes)
            }
            when (frame) {
                null -> return
                is Frame.Message -> {
                    waitingForFirst = false
                    if (firstMillis == null) firstMillis = elapsed()
                    eventCount++
                    deliver(SseEvent.Message(frame.event, snapshot()))
                }
                is Frame.Comment -> deliver(SseEvent.Comment(frame.comment, snapshot()))
                is Frame.Retry -> {
                    retryMillis = frame.millis
                    deliver(SseEvent.Retry(frame.millis, snapshot()))
                }
            }
        }
    }

    private fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

    private fun snapshot() = SseMetrics(
        responseHeadersDurationMillis = headersMillis ?: 0L,
        firstEventDurationMillis = firstMillis,
        eventCount = eventCount,
        receivedBytes = receivedBytes,
        lastEventId = lastId,
        durationMillis = elapsed(),
        negotiatedProtocol = protocol,
        reconnectCount = reconnectCount
    ).also { metrics = it }

    private class SubscriptionCanceled : CancellationException("Request canceled")

    private companion object {
        const val LAST_ID = "Last-Event-ID"
    }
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
    val completed = withTimeoutOrNull(remaining.milliseconds) {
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
