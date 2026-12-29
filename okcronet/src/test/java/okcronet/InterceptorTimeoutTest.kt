package okcronet

import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Cookie
import okcronet.http.CookieJar
import okcronet.http.HttpUrl
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.MICROSECONDS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS

class InterceptorTimeoutTest {
    private val request = Request.Builder().url("https://example.com/").build()
    private val stalled = TestEngine { callback ->
        object : FakeRequest(callback, byteArrayOf()) {
            override fun start() = Unit
        }
    }

    @Test
    fun overridesPreserveTheOriginalChainAndCheckMillisecondRange() {
        val client = CronetClient.Builder(stalled).setReadTimeoutMillis(11).setWriteTimeoutMillis(22).build()
        val call = RealCall(client, request)
        val chain = RealInterceptorChain(call, emptyList(), 0, request)
        val read = chain.withReadTimeout(1500, MICROSECONDS)
        val both = read.withWriteTimeout(3, SECONDS)
        assertEquals(11L, chain.readTimeoutMillis())
        assertEquals(22L, chain.writeTimeoutMillis())
        assertEquals(22L, read.writeTimeoutMillis())
        assertEquals(1L, both.readTimeoutMillis())
        assertEquals(3000L, both.writeTimeoutMillis())
        assertSame(request, both.request())
        assertSame(call, both.call())
        for (unit in TimeUnit.entries) {
            assertEquals(0L, both.withReadTimeout(0, unit).readTimeoutMillis())
            assertEquals(0L, both.withWriteTimeout(0, unit).writeTimeoutMillis())
            val max = unit.convert(Long.MAX_VALUE, MILLISECONDS)
            assertEquals(unit.toMillis(max), both.withReadTimeout(max, unit).readTimeoutMillis())
            if (max < Long.MAX_VALUE) {
                assertThrows(IllegalArgumentException::class.java) { both.withReadTimeout(max + 1, unit) }
                assertThrows(IllegalArgumentException::class.java) { both.withWriteTimeout(max + 1, unit) }
            }
        }
        for ((timeout, unit) in listOf(-1L to SECONDS, 1L to NANOSECONDS, 500L to MICROSECONDS)) {
            assertThrows(IllegalArgumentException::class.java) { chain.withReadTimeout(timeout, unit) }
            assertThrows(IllegalArgumentException::class.java) { chain.withWriteTimeout(timeout, unit) }
        }
    }

    @Test
    fun sequentialProceedsPassIndependentTimeoutsDownstreamAndToResponseBodies() {
        for (async in listOf(false, true)) {
            val observed = mutableListOf<Pair<Long, Long>>()
            val client = CronetClient.Builder(TestEngine { FakeRequest(it, byteArrayOf()) })
                .setReadTimeoutMillis(800).setWriteTimeoutMillis(900)
                .addInterceptor { chain ->
                    chain.withReadTimeout(1, SECONDS).withWriteTimeout(2, SECONDS)
                        .proceed(chain.request()).use {
                            assertEquals(SECONDS.toNanos(1), it.body!!.source().timeout().timeoutNanos())
                        }
                    chain.proceed(chain.request())
                }.addInterceptor {
                    observed += it.readTimeoutMillis() to it.writeTimeoutMillis()
                    it.proceed(it.request())
                }.build()
            client.newCall(request).executeOrEnqueue(async).use {
                assertEquals(MILLISECONDS.toNanos(800), it.body!!.source().timeout().timeoutNanos())
            }
            assertEquals(listOf(1000L to 2000L, 800L to 900L), observed)
        }
    }

    @Test(timeout = 3000)
    fun legacyKotlinChainFallsBackToClientWriteTimeout() {
        val client = CronetClient.Builder(stalled).setWriteTimeoutMillis(80).build()
        val call = client.newCall(request.newBuilder().post(RequestBody.EMPTY).build())
        val chain = object : Interceptor.Chain {
            override fun request() = call.request()
            override fun call() = call
            override fun proceed(request: Request): Response = error("unexpected proceed")
        }
        assertThrows(UnsupportedOperationException::class.java) { chain.withReadTimeout(1, SECONDS) }
        assertThrows(CronetTimeoutException::class.java) { CallCronetInterceptor(client).intercept(chain) }
    }

    @Test
    fun readOverrideLimitsCookiesAndHeaderWaitWhileEarlierCallDeadlineStillWins() {
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            override fun load(url: HttpUrl): List<Cookie> {
                CountDownLatch(1).await(2, SECONDS)
                return emptyList()
            }
        }
        val client = CronetClient.Builder(stalled).setReadTimeoutMillis(0).setCallTimeoutMillis(1500)
            .addInterceptor { it.withReadTimeout(100, MILLISECONDS).proceed(it.request()) }.build()
        val cookies = client.newBuilder().setCookieJar(jar).build()
        for (async in listOf(false, true)) {
            val loading = cookies.newCall(request)
            val error = assertThrows(CronetTimeoutException::class.java) { loading.executeOrEnqueue(async) }
            assertEquals("Cookie load timed out", error.message)
            assertFalse(loading.isCanceled)
            val waiting = client.newCall(request)
            assertThrows(CronetTimeoutException::class.java) { waiting.executeOrEnqueue(async) }
            assertFalse(waiting.isCanceled)
            val limited = client.newBuilder().setCallTimeoutMillis(50).build().newCall(request)
            assertThrows(CronetTimeoutException::class.java) { limited.executeOrEnqueue(async) }
            assertTrue(limited.isCanceled)
        }
    }

    @Test
    fun readOverrideAppliesToTheFinalBodyAfterManagedRedirect() {
        val engine = TestEngine { callback ->
            if (url.endsWith("/next")) {
                object : FakeRequest(callback, byteArrayOf()) {
                    override fun read(target: ByteBuffer) = Unit
                }
            } else {
                object : FakeRequest(callback, byteArrayOf(), Info(status = 307)) {
                    override fun start() = callback.onRedirectReceived(this, info, "/next")
                }
            }
        }
        val client = CronetClient.Builder(engine).setReadTimeoutMillis(0).setCallTimeoutMillis(1500)
            .addInterceptor { it.withReadTimeout(80, MILLISECONDS).proceed(it.request()) }.build()
        for (async in listOf(false, true)) {
            val call = client.newCall(request.newBuilder().header("Cookie", "id=1").build())
            call.executeOrEnqueue(async).use {
                assertEquals(2, it.urlChain.size)
                assertThrows(CronetTimeoutException::class.java) { it.body!!.bytes() }
                assertFalse(call.isCanceled)
            }
        }
    }
}
