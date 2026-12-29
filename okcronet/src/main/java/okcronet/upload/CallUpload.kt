package okcronet.upload

import okcronet.CronetTimeoutException
import okcronet.TimeoutPhase
import okcronet.remainingNanos
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Holds one UploadReader across managed redirects, handing off final-hop close to Cronet. */
internal class CallUpload(private val reader: UploadReader) : Closeable {
    private val closed = AtomicBoolean()
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var inFlight = 0
    private var finalOwned = false
    private var activeLease: Lease? = null

    var onClosed: (() -> Unit)? = null

    fun provider(): ReaderUploadDataProvider {
        val lease = Lease()
        lock.withLock { activeLease = lease }
        return ReaderUploadDataProvider(lease, reader is MemoryUploadReader)
    }

    /** Hands close ownership to the final hop's provider, closing now if Cronet already released it. */
    fun transferToFinalHop() {
        val closeNow = lock.withLock {
            finalOwned = true
            activeLease?.isReleased != false && inFlight == 0
        }
        if (closeNow) closeAsync()
    }

    fun rewind(writeTimeoutMillis: Long = 0, deadlineNanos: Long? = null) {
        val start = System.nanoTime()
        lock.withLock {
            while (true) {
                if (closed.get()) throw IOException("Upload closed")
                val remaining = remainingNanos(writeTimeoutMillis, deadlineNanos, start)
                if (remaining <= 0L) throw CronetTimeoutException("Upload rewind timed out", TimeoutPhase.WRITE)
                if (inFlight == 0) break
                try {
                    idle.awaitNanos(remaining)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Upload rewind interrupted").apply { initCause(e) }
                }
            }
        }
        // File I/O must never hold the lock used to cancel and wake a stalled upload.
        reader.rewind()
    }

    private inner class Lease : UploadReader {
        override val contentLength = reader.contentLength
        @Volatile
        var isReleased = false
            private set

        private inline fun <T> access(block: () -> T): T {
            lock.withLock {
                if (isReleased || closed.get()) throw IOException("Upload closed")
                inFlight++
            }
            return try {
                block()
            } finally {
                val closeNow = lock.withLock {
                    inFlight--
                    if (inFlight == 0) idle.signalAll()
                    finalOwned && isReleased && activeLease === this && inFlight == 0
                }
                if (closeNow) closeAsync()
            }
        }

        override fun prepare() = access { reader.prepare() }
        override fun read(target: ByteBuffer) = access { reader.read(target) }
        override fun rewind() = access { reader.rewind() }

        override fun close() {
            val closeNow = lock.withLock {
                isReleased = true
                finalOwned && activeLease === this && inFlight == 0
            }
            if (closeNow) closeAsync()
        }
    }

    fun cancel() {
        // Closing the reader must wake a blocked pipe even if every upload worker is busy.
        closeAsync()
    }

    fun closeAfterFailure(failure: Throwable) {
        if (!markClosed()) return
        try {
            reader.close()
        } catch (e: Exception) {
            if (failure !== e) failure.addSuppressed(e)
        } finally {
            onClosed?.invoke()
        }
    }

    override fun close() {
        if (!markClosed()) return
        try {
            reader.close()
        } finally {
            onClosed?.invoke()
        }
    }

    private fun closeAsync() {
        if (!markClosed()) return
        cleanupExecutor.execute {
            try {
                reader.close()
            } catch (_: IOException) {
                // Async completion or cancellation already owns the result.
            } finally {
                onClosed?.invoke()
            }
        }
    }

    private fun markClosed(): Boolean = lock.withLock {
        if (!closed.compareAndSet(false, true)) return false
        idle.signalAll()
        true
    }

    private companion object {
        val cleanupExecutor = Executors.newCachedThreadPool()
    }
}
