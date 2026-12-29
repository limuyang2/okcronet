package okcronet.coroutines

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okcronet.Call
import okcronet.RealCall
import okcronet.http.Request
import okcronet.http.Response
import okio.BufferedSource
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.atomic.AtomicBoolean

/** Cold UTF-8 lines from a successful response. A final unterminated line is included. */
fun Call.Factory.lineFlow(request: Request, maxLineBytes: Int = 1024 * 1024): Flow<String> {
    require(maxLineBytes > 0)
    return streamFlow(request) { response ->
        val reader = StreamLineReader(response.successfulSource(), maxLineBytes)
        reader::nextLine
    }
}

/** Cold stream of independently owned chunks, each containing at most [chunkSize] bytes. */
fun Call.Factory.byteFlow(request: Request, chunkSize: Int = 8192): Flow<ByteArray> {
    require(chunkSize > 0)
    return streamFlow(request) { response ->
        val source = response.successfulSource()
        val next: () -> ByteArray? = {
            if (source.exhausted()) null
            else source.readByteArray(minOf(chunkSize.toLong(), source.buffer.size))
        }
        next
    }
}

private fun Response.successfulSource(): BufferedSource {
    if (!isSuccessful) throw ProtocolException("HTTP $code $message")
    return body?.source() ?: throw ProtocolException("Missing response body")
}

internal fun <T : Any> Call.Factory.streamFlow(
    request: Request,
    prepare: (Response) -> (() -> T?)?
): Flow<T> {
    val collected = if (request.body?.isOneShot() == true) AtomicBoolean() else null
    return flow {
        check(collected == null || collected.compareAndSet(false, true)) {
            "A one-shot request body cannot be collected twice"
        }
        val call = newCall(request)
        call.consumeStream(call.executeAsync(), prepare) { emit(it) }
    }
}

// Queue at a cancellable suspension point, before dispatching to a possibly full IO pool.
private const val MAX_READS = 64
private val readSlots = Semaphore(MAX_READS)
private val streamReads = Dispatchers.IO.limitedParallelism(MAX_READS)

internal suspend fun <T : Any> Call.consumeStream(
    response: Response,
    prepare: (Response) -> (() -> T?)?,
    deliver: suspend (T) -> Unit
) {
    // A child job receives cancellation even while the collector or a blocking source
    // is busy. Waiting for the collector's completion here would leave the read stuck.
    val cancellation = Job(currentCoroutineContext()[Job])
    cancellation.invokeOnCompletion { cause -> if (cause != null) cancel() }
    try {
        checkStreamActive()
        val next = prepare(response) ?: return
        while (true) {
            val item = readStreamItem(next)
            checkStreamActive()
            deliver(item ?: return)
        }
    } catch (failure: Throwable) {
        // A rejected response or failing consumer can leave a POST writer blocked
        // before its first byte. Stop the Call before closing its last response.
        cancel()
        currentCoroutineContext().ensureActive()
        throw failure
    } finally {
        cancellation.complete()
        response.body?.close()
    }
}

private suspend fun <T> Call.readStreamItem(next: () -> T?): T? {
    val realCall = this as? RealCall
    try {
        return coroutineScope {
            realCall?.streamReadJob = coroutineContext.job
            try {
                // Register first, then check for a cancellation that won the race.
                checkStreamActive()
                readSlots.withPermit { runInterruptible(streamReads) { next() } }
            } finally {
                realCall?.streamReadJob = null
            }
        }
    } catch (failure: CancellationException) {
        // External Call cancellation and deadlines are IO failures to an active collector.
        checkStreamActive()
        throw failure
    }
}

private suspend fun Call.checkStreamActive() {
    currentCoroutineContext().ensureActive()
    if (this is RealCall) cancellationException()?.let { throw it }
    else if (isCanceled) throw IOException("Request canceled")
}
