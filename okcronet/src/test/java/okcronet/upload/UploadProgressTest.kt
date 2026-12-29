package okcronet.upload

import okcronet.Call
import okcronet.Callback
import okcronet.UploadProgress
import okcronet.http.ForwardingRequestBody
import okcronet.http.Request
import okcronet.http.RequestBody
import okio.BufferedSink
import okio.Timeout
import org.chromium.net.UploadDataSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class UploadProgressTest {
    private val call = object : Call {
        override val isCanceled = false
        override val isExecuted = true
        override fun request() = Request.Builder().url("https://example.com").build()
        override fun timeout() = Timeout.NONE
        override fun clone() = this
        override fun execute() = error("Unexpected request")
        override fun enqueue(responseCallback: Callback) = error("Unexpected request")
        override fun cancel() = Unit
    }
    private val tasks = LinkedBlockingQueue<Runnable>()
    private val events = mutableListOf<UploadProgress>()
    private var now = 0L
    private val dispatcher = UploadProgressDispatcher(
        call,
        UploadProgressConfig(Executor { tasks.add(it) }, 100) { owner, event ->
            check(call === owner)
            events += event
        }
    ) { now }

    private fun deliver() {
        checkNotNull(tasks.poll(3, TimeUnit.SECONDS)) { "Missing progress task" }.run()
    }

    @Test
    fun slowExecutor_coalescesUpdatesAndPreservesFinalAndResetOrder() {
        val first = dispatcher.begin(1000)
        dispatcher.record(first, 10, false)
        repeat(800) { dispatcher.record(first, 11L + it, false) }
        dispatcher.record(first, 1000, true)
        val second = dispatcher.begin(1000)
        dispatcher.record(first, 999, false)
        dispatcher.record(second, 1000, true)
        deliver()
        assertEquals(listOf(10L, 1000L, 0L, 1000L), events.map { it.uploadedBytes })
        assertEquals(listOf(1, 1, 2, 2), events.map { it.attempt })
        assertEquals(listOf(false, true, false, true), events.map { it.bodyComplete })
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun clock_throttlesIntermediateValuesAndKeepsUnknownLengthFinal() {
        val round = dispatcher.begin(-1)
        dispatcher.record(round, 1, false)
        deliver()
        now = TimeUnit.MILLISECONDS.toNanos(99)
        dispatcher.record(round, 2, false)
        now = TimeUnit.MILLISECONDS.toNanos(100)
        dispatcher.record(round, 3, false)
        dispatcher.record(round, 4, false)
        deliver()
        dispatcher.record(round, 4, true)
        deliver()
        assertEquals(listOf(1L, 4L, 4L), events.map { it.uploadedBytes })
        assertTrue(events.all { it.totalBytes == -1L })
        assertTrue(events.last().bodyComplete)
    }

    @Test
    fun failedAttempt_dropsQueuedEventsWithoutSuppressingTheNextAttempt() {
        val failed = dispatcher.begin(100)
        dispatcher.record(failed, 50, false)
        dispatcher.abort(failed)
        val retry = dispatcher.begin(100)
        dispatcher.abort(failed)
        dispatcher.record(retry, 100, true)
        deliver()
        assertEquals(listOf(2, 2), events.map { it.attempt })
        assertEquals(listOf(0L, 100L), events.map { it.uploadedBytes })
    }

    @Test
    fun cancellation_discardsQueuedNotifications() {
        dispatcher.record(dispatcher.begin(10), 3, false)
        dispatcher.cancel()
        deliver()
        assertTrue(events.isEmpty())
    }

    @Test
    fun emptyBody_completesOnceAndRejectsUnexpectedRead() {
        val body = object : ForwardingRequestBody(RequestBody.EMPTY) {
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = error("unexpected write")
        }
        val provider = UploadReaderFactory.create(body, 1000)
        provider.observe(dispatcher)
        provider.use {
            assertEquals(0L, it.length)
            assertTrue(tasks.isEmpty())
            it.onRequestStarted()
            assertEquals(0L, it.length)
            deliver()
            assertEquals(0L, events.single().uploadedBytes)
            assertEquals(0L, events.single().totalBytes)
            assertTrue(events.single().bodyComplete)
            val sink = ResultSink()
            it.rewind(sink)
            deliver()
            assertEquals(2, events.last().attempt)
            assertTrue(events.last().bodyComplete)
            it.read(sink, ByteBuffer.allocateDirect(8))
            assertEquals(1, sink.failures)
            assertEquals(0, sink.successes)
        }
    }

    @Test
    fun counter_crossesTwoGiBWithOneReusableTarget() {
        val block = 1024 * 1024
        val reader = object : UploadReader {
            override val contentLength = 2049L * block
            override fun read(target: ByteBuffer): Int {
                target.position(target.limit())
                return block
            }
            override fun rewind() = Unit
            override fun close() = Unit
        }
        val provider = ReaderUploadDataProvider(reader)
        provider.observe(dispatcher)
        val sink = ResultSink()
        provider.use {
            val target = ByteBuffer.allocateDirect(block)
            repeat(2049) {
                target.clear()
                provider.read(sink, target)
            }
        }
        deliver()
        assertEquals(2049, sink.successes)
        assertEquals(0, sink.failures)
        assertEquals(reader.contentLength, events.last().uploadedBytes)
        assertTrue(events.last().bodyComplete)
    }

    @Test
    fun rejectedOrThrowingListener_doesNotFailUploadOrBlockReader() {
        for (reject in listOf(true, false)) {
            val called = CountDownLatch(1)
            val executor = Executor {
                if (reject) {
                    called.countDown()
                    throw RejectedExecutionException()
                }
                it.run()
            }
            val caller = Thread.currentThread()
            val config = UploadProgressConfig(executor, 0) { _, _ ->
                check(Thread.currentThread() !== caller)
                called.countDown()
                error("observer failed")
            }
            val sink = ResultSink()
            ReaderUploadDataProvider(MemoryUploadReader(ByteBuffer.allocate(2))).use {
                it.observe(UploadProgressDispatcher(call, config))
                it.read(sink, ByteBuffer.allocateDirect(1))
                assertTrue(called.await(3, TimeUnit.SECONDS))
                it.read(sink, ByteBuffer.allocateDirect(1))
                assertEquals(2, sink.successes)
                assertEquals(0, sink.failures)
            }
        }
    }

    @Test
    fun reentrantCancellation_stopsDeliveryOfQueuedFinal() {
        var count = 0
        lateinit var progress: UploadProgressDispatcher
        val config = UploadProgressConfig(Executor { tasks.add(it) }, 0) { _, _ ->
            count++
            progress.cancel()
        }
        progress = UploadProgressDispatcher(call, config)
        val round = progress.begin(10)
        progress.record(round, 1, false)
        progress.record(round, 10, true)
        deliver()
        assertEquals(1, count)
    }

    @Test
    fun callbackFailure_doesNotTriggerSecondCallback() {
        val sink = object : ResultSink() {
            override fun onReadSucceeded(finalChunk: Boolean) = throw IllegalStateException("callback")
        }
        ReaderUploadDataProvider(MemoryUploadReader(ByteBuffer.allocate(1))).use { provider ->
            assertThrows(IllegalStateException::class.java) {
                provider.read(sink, ByteBuffer.allocateDirect(1))
            }
            assertEquals(0, sink.failures)
        }
    }

    private open class ResultSink : UploadDataSink() {
        var successes = 0
        var failures = 0

        override fun onReadSucceeded(finalChunk: Boolean) {
            assertFalse(finalChunk)
            successes++
        }
        override fun onReadError(exception: Exception) {
            assertTrue(exception is IOException)
            failures++
        }
        override fun onRewindError(exception: Exception) = throw AssertionError(exception)
        override fun onRewindSucceeded() = Unit
    }
}
