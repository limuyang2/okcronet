package okcronet

import okcronet.download.FakeRequest
import okcronet.download.TestEngine
import okcronet.http.Request
import okcronet.http.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DispatcherTest {
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    private val executor = object : ExecutorService by Executors.newSingleThreadExecutor() {
        override fun execute(command: Runnable) {
            tasks.add(command)
        }
    }
    private val dispatcher = Dispatcher(executor).apply { maxRequests = 1 }
    private val engine = TestEngine { FakeRequest(it, byteArrayOf()) }
    private val client = CronetClient.Builder(engine).setDispatcher(dispatcher).build()

    private fun enqueue(host: String, callback: Callback = TestCallback()): Call =
        client.newCall(request(host)).also { it.enqueue(callback) }

    private fun request(host: String) = Request.Builder().url("https://$host/").build()

    @Test
    fun tagCancellationReachesQueuedRunningAndDeliveredCallsOnlyOnSharedDispatcher() {
        val tagged = request("a.test").newBuilder().tag("screen").build()
        val open = client.newCall(tagged)
        val other = client.newCall(tagged.newBuilder().tag("other").build())
        val isolated = client.newBuilder().setDispatcher(Dispatcher()).build().newCall(tagged)
        val failures = CountDownLatch(2)
        val callback = TestCallback(failure = { failures.countDown() })
        open.execute().use {
            other.execute().use {
                isolated.execute().use {
                    val running = client.newCall(tagged).also { it.enqueue(callback) }
                    val queued = client.newCall(tagged).also { it.enqueue(callback) }
                    val survivor = enqueue("a.test")
                    client.newBuilder().build().cancelAll("screen")
                    assertTrue(listOf(open, running, queued).all { it.isCanceled })
                    assertFalse(listOf(other, survivor, isolated).any { it.isCanceled })
                    assertEquals(listOf(survivor), dispatcher.queuedCalls())
                    repeat(2) { tasks.remove().run() }
                    assertTrue(failures.await(2, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test
    fun classObjectsCanBeUntypedTags() {
        val request = request("a.test")
        val plain = client.newCall(request.newBuilder().tag(String::class.java).build())
        val keyed = client.newCall(request.newBuilder().tag(String::class, "value").build())
        plain.execute().use {
            keyed.execute().use {
                client.cancelAll(String::class.java)
                assertTrue(plain.isCanceled)
                assertFalse(keyed.isCanceled)
                client.cancelAllByType(String::class)
                assertTrue(keyed.isCanceled)
            }
        }
    }

    @Test
    fun typedCancellationMatchesTheKeyAndKeepsUntypedTagDistinct() {
        val base = request("a.test")
        val keyed = client.newCall(base.newBuilder().tag<String>("group").build())
        val plain = client.newCall(base.newBuilder().tag("group").build())
        keyed.execute().use {
            plain.execute().use {
                client.cancelAll<String>()
                assertTrue(keyed.isCanceled)
                assertFalse(plain.isCanceled)
                client.cancelAll("group")
                assertTrue(plain.isCanceled)
            }
        }
    }

    @Test
    fun defaultsAndExecutorPrecedence() {
        val defaults = CronetClient.Builder(engine).build().dispatcher
        assertEquals(64, defaults.maxRequests)
        assertEquals(16, defaults.maxRequestsPerHost)
        assertThrows(IllegalArgumentException::class.java) { defaults.maxRequests = 0 }
        assertThrows(IllegalArgumentException::class.java) { defaults.maxRequestsPerHost = -1 }
        val pool = defaults.executorService as ThreadPoolExecutor
        assertEquals(0, pool.corePoolSize)
        assertEquals(Int.MAX_VALUE, pool.maximumPoolSize)
        assertEquals(60L, pool.getKeepAliveTime(TimeUnit.SECONDS))
        assertTrue(pool.queue is SynchronousQueue)
        val worker = pool.submit<Thread> { Thread.currentThread() }.get(2, TimeUnit.SECONDS)
        assertTrue(worker.isDaemon && worker.name.startsWith("OkCronet Dispatcher-"))
        val builder = CronetClient.Builder(engine).setCallbackExecutorService(pool)
        assertSame(pool, builder.build().responseCallbackExecutor)
        assertSame(executor, builder.setDispatcher(dispatcher).setCallbackExecutorService(pool)
            .build().responseCallbackExecutor)
    }

    @Test
    fun fifoSkipsSaturatedOriginalHostsAndNewLimitsApplyImmediately() {
        dispatcher.maxRequestsPerHost = 1
        val first = enqueue("a.test")
        val second = enqueue("a.test:8443")
        val third = enqueue("a.test")
        val other = enqueue("b.test")
        val snapshot = dispatcher.queuedCalls()
        dispatcher.maxRequests = 3
        assertEquals(listOf(first, other), dispatcher.runningCalls())
        assertEquals(listOf(second, third), dispatcher.queuedCalls())
        dispatcher.maxRequestsPerHost = 2
        assertEquals(listOf(first, other, second), dispatcher.runningCalls())
        assertEquals(listOf(second, third, other), snapshot)
        dispatcher.maxRequests = 1
        repeat(2) { tasks.remove().run() }
        assertEquals(listOf(second), dispatcher.runningCalls())
        tasks.remove().run()
        assertEquals(listOf(third), dispatcher.runningCalls())
        tasks.remove().run()
        assertEquals(0, dispatcher.runningCallsCount())
    }

    @Test
    fun syncBypassesLimitsAndIdleWaitsForCallbackAndPromotion() {
        val idle = AtomicInteger()
        dispatcher.idleCallback = Runnable {
            if (!Thread.holdsLock(dispatcher)) idle.incrementAndGet()
            error("idle callback")
        }
        val response = CompletableFuture<Response>()
        val first = enqueue("a.test", TestCallback(success = {
            assertEquals(1, dispatcher.runningCallsCount())
            assertEquals(1, dispatcher.queuedCallsCount())
            response.complete(it)
        }))
        enqueue("a.test")
        val sync = CronetClient.Builder(engine).setDispatcher(dispatcher).addInterceptor {
            assertEquals(setOf(first, it.call()), dispatcher.runningCalls().toSet())
            it.proceed(it.request())
        }.build()
        sync.newCall(request("a.test")).execute().close()
        tasks.remove().run()
        assertEquals(0, idle.get())
        tasks.remove().run()
        assertEquals(1, idle.get())
        assertEquals(0, dispatcher.runningCallsCount())
        dispatcher.cancelAll()
        assertTrue(first.isCanceled)
        response.get(2, TimeUnit.SECONDS).close()
    }

    @Test
    fun cancelAllWakesRunningSyncCallsOnASharedDispatcher() {
        val started = CountDownLatch(1)
        val blocked = TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun start() = started.countDown()
            }
        }
        val call = CronetClient.Builder(blocked).setDispatcher(dispatcher).build().newCall(request("a.test"))
        val result = CompletableFuture.supplyAsync { runCatching { call.execute().close() }.exceptionOrNull() }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        client.cancelAll()
        assertEquals("Request canceled", result.get(2, TimeUnit.SECONDS)?.message)
        assertEquals(0, dispatcher.runningCallsCount())
    }

    @Test
    fun cancelAllDetachesQueueAndBoundsFailureWorkers() {
        val failures = CountDownLatch(65)
        val workers = ConcurrentLinkedQueue<Thread>()
        val callback = TestCallback(failure = {
            if (it.message == "Request canceled") failures.countDown()
            workers.add(Thread.currentThread())
        })
        enqueue("a.test", callback)
        repeat(64) { enqueue("a.test", callback) }
        dispatcher.cancelAll()
        assertEquals(0, dispatcher.queuedCallsCount())
        tasks.remove().run()
        assertTrue(failures.await(3, TimeUnit.SECONDS))
        assertTrue(tasks.isEmpty())
        assertTrue(workers.filter { it !== Thread.currentThread() }.toSet().size <= 2)
        assertEquals(0, dispatcher.runningCallsCount())
    }

    @Test
    fun cancelRacingPromotionHasOneOwner() {
        repeat(50) {
            enqueue("a.test")
            val count = AtomicInteger()
            val done = CountDownLatch(1)
            fun record() {
                count.incrementAndGet()
                done.countDown()
            }
            val next = enqueue("a.test", TestCallback(failure = { record() }, success = {
                it.close()
                record()
            }))
            val cancel = CompletableFuture.runAsync { next.cancel() }
            tasks.remove().run()
            cancel.get(2, TimeUnit.SECONDS)
            tasks.poll()?.run()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(1, count.get())
            assertEquals(0, dispatcher.runningCallsCount())
            assertEquals(0, dispatcher.queuedCallsCount())
        }
    }

    @Test
    fun blockedAndThrowingQueuedCallbacksCannotStallTheWatchdog() {
        enqueue("a.test")
        val blocked = CompletableFuture<Thread>()
        val release = CountDownLatch(1)
        val timed = CronetClient.Builder(engine).setDispatcher(dispatcher).setCallTimeoutMillis(100).build()
        try {
            timed.newCall(request("a.test")).enqueue(TestCallback(failure = {
                blocked.complete(Thread.currentThread())
                release.await(3, TimeUnit.SECONDS)
                throw AssertionError("user callback")
            }))
            val worker = blocked.get(2, TimeUnit.SECONDS)
            assertTrue(worker.isDaemon)
            assertFalse(worker.name.contains("Watchdog"))
            val errors = CompletableFuture<IOException>()
            timed.newCall(request("a.test")).enqueue(TestCallback(failure = { errors.complete(it) }))
            assertTrue(errors.get(2, TimeUnit.SECONDS) is CronetTimeoutException)
            assertEquals(0, dispatcher.queuedCallsCount())
        } finally {
            release.countDown()
            tasks.remove().run()
        }
    }

    @Test
    fun inlineFailureDoesNotStrandTheRestOfAPromotedBatch() {
        var inline = false
        val mixed = object : ExecutorService by executor {
            override fun execute(command: Runnable) {
                if (inline) command.run() else tasks.add(command)
            }
        }
        val dispatcher = Dispatcher(mixed).apply { maxRequests = 1 }
        val client = CronetClient.Builder(engine).setDispatcher(dispatcher).build()
        val order = mutableListOf<Int>()
        repeat(6) { index ->
            client.newCall(request("a.test")).enqueue(TestCallback(success = {
                it.close()
                order += index
                if (index == 1) throw RejectedExecutionException()
            }))
        }
        inline = true
        assertThrows(RejectedExecutionException::class.java) { dispatcher.maxRequests = 3 }
        assertEquals((1..5).toList(), order)
        tasks.remove().run()
        assertEquals(0, dispatcher.runningCallsCount())
    }

    @Test
    fun rejectionReleasesSlotAndInlineCallbackExceptionsAreNotResubmitted() {
        val rejection = RejectedExecutionException()
        var inline = false
        val direct = object : ExecutorService by executor {
            override fun execute(command: Runnable) {
                if (!inline) throw rejection
                command.run()
            }
        }
        val client = CronetClient.Builder(engine).setCallbackExecutorService(direct).build()
        val failures = mutableListOf<IOException>()
        val callback = TestCallback(failure = { failures.add(it) }, success = { throw rejection })
        client.newCall(request("a.test")).enqueue(callback)
        assertSame(rejection, failures.single().cause)
        inline = true
        assertSame(rejection, assertThrows(RejectedExecutionException::class.java) {
            client.newCall(request("a.test")).enqueue(callback)
        })
        assertEquals(1, failures.size)
        assertEquals(0, client.dispatcher.runningCallsCount())
    }
}

internal class TestCallback(
    private val failure: (IOException) -> Unit = { throw AssertionError(it) },
    private val success: (Response) -> Unit = { it.close() }
) : Callback {
    override fun onFailure(call: Call, e: IOException) = failure(e)
    override fun onResponse(call: Call, response: Response) = success(response)
}
