package okcronet.coroutines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import okcronet.Call
import okcronet.Callback
import okcronet.CronetTimeoutException
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.ResponseBody
import okcronet.throwHttpStatus
import okio.ByteString
import java.io.IOException
import java.net.ProtocolException
import kotlin.coroutines.resumeWithException

/**
 * Enqueues this call once and suspends until a response arrives, including non-2xx responses.
 * Cancellation while waiting cancels the call and closes any undelivered body.
 * After return the caller owns the response. Use `use` and read the body on `Dispatchers.IO`.
 *
 * @throws IllegalStateException if this call has already been executed.
 * @throws CronetTimeoutException if the request times out while waiting.
 * @throws IOException if the call fails or is canceled externally.
 */
suspend fun Call.awaitResponse(): Response {
    check(!isExecuted) { "Already Executed" }
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine

        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { cause, value, _ ->
                    try {
                        value.body?.close()
                    } catch (failure: Throwable) {
                        if (failure !== cause) cause.addSuppressed(failure)
                    }
                }
            }
        })
    }
}

@Deprecated(
    message = "Use awaitResponse() instead",
    replaceWith = ReplaceWith("awaitResponse()", "okcronet.coroutines.awaitResponse")
)
suspend fun Call.executeAsync(): Response = awaitResponse()

/**
 * Runs [block] on `Dispatchers.IO` for any HTTP status and closes the body on return, failure, or
 * cancellation (interrupting blocking reads). Consume the body inside [block]; do not leak objects
 * backed by the response body outside it.
 */
suspend fun <T> Call.awaitResponse(block: (Response) -> T): T =
    useResponse(awaitResponse()) { response ->
        runInterruptible(Dispatchers.IO) { block(response) }
    }

/**
 * Creates a new call for [request], runs [block] on `Dispatchers.IO` for any HTTP status, and
 * closes the body on return, failure, or cancellation (interrupting blocking reads). Do not leak
 * objects backed by the response body outside [block].
 */
suspend fun <T> Call.Factory.awaitResponse(request: Request, block: (Response) -> T): T =
    newCall(request).awaitResponse(block)

/** Read the entire successful body. Non-2xx statuses throw [okcronet.HttpStatusException]. */
suspend fun Call.awaitString(): String = awaitBody(ResponseBody::string)

suspend fun Call.awaitBytes(): ByteArray = awaitBody(ResponseBody::bytes)

suspend fun Call.awaitByteString(): ByteString = awaitBody(ResponseBody::byteString)

private suspend fun <T> Call.awaitBody(read: (ResponseBody) -> T): T =
    useResponse(awaitResponse()) { response ->
        val body = successfulBody(response)
        runInterruptible(Dispatchers.IO) { read(body) }
    }

internal suspend fun Call.successfulBody(response: Response): ResponseBody {
    if (!response.isSuccessful) throwHttpStatus(response)
    return response.body ?: throw ProtocolException("Missing response body")
}

internal suspend fun <T> Call.useResponse(response: Response, consume: suspend (Response) -> T): T {
    // The child receives cancellation even while the collector or a blocking read is busy.
    val cancellation = Job(currentCoroutineContext()[Job])
    cancellation.invokeOnCompletion { cause -> if (cause != null) cancel() }
    try {
        return response.body.use {
            checkStreamActive()
            val result = consume(response)
            checkStreamActive()
            result
        }
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        throw failure
    } finally {
        // Closing the response releases its upload. Only parent cancellation cancels the Call.
        cancellation.complete()
    }
}
