package okcronet.coroutines

import kotlinx.coroutines.suspendCancellableCoroutine
import okcronet.Call
import okcronet.Callback
import okcronet.CronetTimeoutException
import okcronet.http.Response
import java.io.IOException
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
suspend fun Call.executeAsync(): Response {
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
