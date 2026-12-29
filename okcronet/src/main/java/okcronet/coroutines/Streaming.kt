package okcronet.coroutines

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Cold UTF-8 lines from a successful response. A final unterminated line is included. */
fun Call.Factory.lineFlow(request: Request, maxLineBytes: Int = 1024 * 1024): Flow<String> {
    require(maxLineBytes > 0)
    return streamFlow(request) { response, _, deliver ->
        val reader = StreamLineReader(successfulBody(response).source(), maxLineBytes)
        while (true) {
            val line = readStreamItem(reader::nextLine) ?: break
            deliver(line)
        }
    }
}

/** Cold stream of independently owned chunks, each containing at most [chunkSize] bytes. */
fun Call.Factory.byteFlow(request: Request, chunkSize: Int = 8192): Flow<ByteArray> {
    require(chunkSize > 0)
    return streamFlow(request) { response, _, deliver ->
        val source = successfulBody(response).source()
        while (true) {
            val chunk = readStreamItem {
                if (source.exhausted()) null
                else source.readByteArray(minOf(chunkSize.toLong(), source.buffer.size))
            }
            deliver(chunk ?: break)
        }
    }
}

internal fun <T : Any> Call.Factory.streamFlow(
    request: Request,
    consume: suspend Call.(Response, Long, suspend (T) -> Unit) -> Unit
): Flow<T> {
    val collected = if (request.body?.isOneShot() == true) AtomicBoolean() else null
    val streamRequest = request.streaming()
    return flow {
        check(collected == null || collected.compareAndSet(false, true)) {
            "A one-shot request body cannot be collected twice"
        }
        val started = System.nanoTime()
        val call = newCall(streamRequest)
        call.useResponse(call.awaitResponse()) { response -> call.consume(response, started) { emit(it) } }
    }
}

// Queue at a cancellable suspension point, before dispatching to a possibly full IO pool.
private const val MAX_READS = 64
private val readSlots = Semaphore(MAX_READS)
private val streamReads = Dispatchers.IO.limitedParallelism(MAX_READS)

internal suspend fun <T> Call.readStreamItem(next: () -> T): T {
    val realCall = this as? RealCall
    try {
        val item = coroutineScope {
            realCall?.streamReadJob = coroutineContext.job
            try {
                // Register first, then check for a cancellation that won the race.
                checkStreamActive()
                readSlots.withPermit { runInterruptible(streamReads) { next() } }
            } finally {
                realCall?.streamReadJob = null
            }
        }
        checkStreamActive()
        return item
    } catch (failure: CancellationException) {
        // External Call cancellation and deadlines are IO failures to an active collector.
        checkStreamActive()
        throw failure
    }
}

internal suspend fun Call.checkStreamActive() {
    currentCoroutineContext().ensureActive()
    if (this is RealCall) cancellationException()?.let { throw it }
    else if (isCanceled) throw IOException("Request canceled")
}
