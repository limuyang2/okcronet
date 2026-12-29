package okcronet

import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Cookie
import okcronet.http.CookieJar
import okcronet.http.HttpUrl
import okcronet.http.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class CookieExecutorTest {
    private val request = Request.Builder().url("https://example.com/data").build()
    private val responseHeaders = mapOf("Set-Cookie" to listOf("id=private"))
    private val jar = object : CookieJar by CookieJar.NO_COOKIES {}

    private fun client(store: CookieJar, redirect: Boolean = false, timeout: Long = 0): CronetClient {
        val engine = TestEngine { callback ->
            check(url == request.url.toString())
            val info = Info(responseHeaders, if (redirect) 307 else 200)
            object : FakeRequest(callback, byteArrayOf(42), info) {
                override fun start() {
                    if (redirect) callback.onRedirectReceived(this, info, "/next")
                    else super.start()
                }
            }
        }
        return CronetClient.Builder(engine).setCallTimeoutMillis(timeout)
            .setReadTimeoutMillis(2000).setCookieJar(store).build()
    }

    @Test
    fun cancelingOneResponseFutureBeforeHeadersAlsoReleasesTheOther() {
        for (cancelInfo in listOf(true, false)) {
            val callback = SourceCallback(1000, jar)
            val network = FakeRequest(callback, byteArrayOf(), Info(responseHeaders))
            if (cancelInfo) callback.urlResponseInfoFuture.cancel(false)
            else callback.sourceFuture.cancel(false)
            network.start()
            assertTrue(callback.sourceFuture.isDone)
            assertTrue(callback.urlResponseInfoFuture.isDone)
            assertEquals(1, network.cancels)
        }
    }

    @Test
    fun loadFailureStopsRequestAndSaveFailureOnlyStopsManagedRedirects() {
        val problem = IllegalStateException("private")
        val loadFailure = object : CookieJar by jar {
            override fun load(url: HttpUrl): List<Cookie> = throw problem
        }
        val saveFailure = object : CookieJar by jar {
            override fun save(url: HttpUrl, cookies: List<Cookie>) = throw problem
        }
        val load = assertThrows(IOException::class.java) { client(loadFailure).newCall(request).execute() }
        assertSame(problem, load.cause)
        val save = assertThrows(IOException::class.java) { client(saveFailure, true).newCall(request).execute() }
        assertSame(problem, save.cause)
        client(saveFailure).newCall(request).execute().use { assertEquals(42, it.body!!.bytes().single().toInt()) }
    }

    @Test
    fun cacheAndMissingSetCookieSkipSaving() {
        var saves = 0
        val store = object : CookieJar by jar {
            override fun save(url: HttpUrl, cookies: List<Cookie>) { saves++ }
        }
        for (info in listOf(Info(responseHeaders, cached = true), Info(), Info(mapOf("set-cookie" to listOf("invalid"))))) {
            val callback = SourceCallback(1000, store)
            FakeRequest(callback, byteArrayOf(), info).start()
            callback.source.close()
        }
        assertEquals(0, saves)
    }

    @Test
    fun boundedIndependentWorkersRejectWithoutRunningOnCaller() {
        val loads = mutableListOf<Thread>()
        val saves = mutableListOf<Thread>()
        val store = object : CookieJar by jar {
            override fun load(url: HttpUrl): List<Cookie> {
                loads += Thread.currentThread()
                return emptyList()
            }
            override fun save(url: HttpUrl, cookies: List<Cookie>) { saves += Thread.currentThread() }
        }
        client(store).newCall(request).execute().close()
        assertTrue(loads.single().isDaemon && saves.single().isDaemon)
        assertFalse(loads.single() === saves.single())
        assertTrue(saves.single().name.matches(Regex("OkCronet Cookie-[0-9]+")))
        saturated(cookieWrites) {
            client(store).newCall(request).execute().use { assertEquals(200, it.code) }
            val failure = assertThrows(IOException::class.java) { client(store, true).newCall(request).execute() }
            assertTrue(failure.cause is RejectedExecutionException)
            assertEquals(3, loads.size)
            assertEquals(1, saves.size)
            val callback = SourceCallback(1000, CookieJar.NO_COOKIES)
            FakeRequest(callback, byteArrayOf(), Info(responseHeaders)).start()
            callback.source.close()
        }
        saturated(cookieReads) {
            val failure = assertThrows(IOException::class.java) { client(store).newCall(request).execute() }
            assertTrue(failure.cause is RejectedExecutionException)
            assertEquals(3, loads.size)
            val callback = SourceCallback(1000, store)
            FakeRequest(callback, byteArrayOf(), Info(responseHeaders)).start()
            callback.source.close()
            assertEquals(2, saves.size)
        }
    }

    private fun saturated(pool: ThreadPoolExecutor, test: () -> Unit) {
        assertEquals(2, pool.maximumPoolSize)
        assertTrue(pool.queue is ArrayBlockingQueue)
        assertTrue(pool.rejectedExecutionHandler is ThreadPoolExecutor.AbortPolicy)
        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(64)
        try {
            repeat(2) {
                pool.execute {
                    ready.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            assertEquals(64, pool.queue.remainingCapacity())
            repeat(64) { pool.execute { drained.countDown() } }
            test()
        } finally {
            release.countDown()
            assertTrue(drained.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun readTimeoutRemovesQueuedLoadsWithoutACallTimeout() {
        val occupied = CountDownLatch(2)
        val release = CountDownLatch(1)
        repeat(2) {
            cookieReads.execute {
                occupied.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(occupied.await(2, TimeUnit.SECONDS))
            val call = CronetClient.Builder(TestEngine { error("unexpected network") })
                .setReadTimeoutMillis(60).setCookieJar(jar).build().newCall(request)
            assertThrows(CronetTimeoutException::class.java) { call.execute() }
            assertTrue(cookieReads.queue.isEmpty())
            assertFalse(call.isCanceled)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancellationAndCallTimeoutReleaseBlockedLoadAndSave() {
        for (load in listOf(true, false)) {
            for (timeout in listOf(0L, 300L)) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val interrupted = CountDownLatch(1)
                fun block() {
                    entered.countDown()
                    try {
                        release.await()
                    } catch (_: InterruptedException) {
                        interrupted.countDown()
                        release.await()
                    }
                }
                val store = object : CookieJar by jar {
                    override fun load(url: HttpUrl): List<Cookie> {
                        if (load) block()
                        return emptyList()
                    }
                    override fun save(url: HttpUrl, cookies: List<Cookie>) = block()
                }
                val call = client(store, redirect = !load, timeout = timeout).newCall(request)
                val result = CompletableFuture.supplyAsync {
                    runCatching { call.execute().close() }.exceptionOrNull()
                }
                try {
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    if (timeout == 0L) call.cancel()
                    val error = result.get(2, TimeUnit.SECONDS)
                    if (timeout == 0L) assertEquals("Request canceled", error?.message)
                    else assertTrue(error is CronetTimeoutException)
                    assertTrue(call.isCanceled)
                    assertTrue(interrupted.await(2, TimeUnit.SECONDS))
                } finally {
                    release.countDown()
                    call.cancel()
                }
            }
        }
    }
}
