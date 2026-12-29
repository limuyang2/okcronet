package okcronet.http

import okcronet.download.Info
import okcronet.http.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.AbstractMap.SimpleEntry
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ResponseTest {
    private val request = Request.Builder().url("https://example.com").build()

    @Test
    fun retryAfterHandlesDatesDelaysDuplicatesAndOverflow() {
        fun parse(vararg values: String, now: Long = 0): Long? {
            val info = Info(mapOf("retry-after" to values.toList()))
            return Response(request, info, ResponseBody.EMPTY).retryAfterMillis(now)
        }
        assertEquals(60000L, parse(" 60 "))
        assertEquals(0L, parse("0"))
        assertEquals(Long.MAX_VALUE, parse("99999999999999999999999"))
        assertEquals(9800L, parse("Thu, 01 Jan 1970 00:00:10 GMT", now = 200))
        assertEquals(0L, parse("Thu, 01 Jan 1970 00:00:10 GMT", now = 10001))
        assertEquals(784111777000L, parse("Sunday, 06-Nov-94 08:49:37 GMT"))
        assertEquals(784111777000L, parse("Sun Nov  6 08:49:37 1994"))
        assertEquals(Long.MAX_VALUE, parse("Thu, 01 Jan 1970 00:00:10 GMT", now = Long.MIN_VALUE))
        assertNull(parse("Mon, 30 Feb 2026 00:00:00 GMT"))
        assertNull(parse())
        assertNull(parse("1", "2"))
        for (value in listOf("-1", "+20", "1.5", "", "Thu, 01 Jan 1970 00:00:10 GMT extra")) {
            assertNull(parse(value))
        }
    }

    @Test
    fun headersAreBuiltOnceInWireOrderWithCaseInsensitiveLookup() {
        val reads = AtomicInteger()
        val info = object : Info() {
            override fun getAllHeadersAsList(): List<MutableMap.MutableEntry<String, String>> {
                reads.incrementAndGet()
                return listOf(SimpleEntry("X-A", " 一\t"), SimpleEntry("B", "2"), SimpleEntry("x-a", " 3 "))
            }
            override fun getAllHeaders() = error("unexpected grouped headers")
        }
        val response = Response(request, info, ResponseBody.EMPTY)
        assertEquals(0, reads.get())
        val headers = concurrently { response.headers }
        headers.forEach { assertSame(response.headers, it) }
        assertEquals(1, reads.get())
        assertEquals(listOf("X-A" to "一", "B" to "2", "x-a" to "3"), response.headers.toList())
        assertEquals("3", response.header("X-a", "fallback"))
        assertEquals(listOf("一", "3"), response.headers("x-A"))
        assertNull(response.header("missing"))
        assertEquals("fallback", response.header("missing", "fallback"))
        assertTrue(response.headers("missing").isEmpty())
    }

    @Test
    fun replacingResponseInfoRebuildsHeadersWithGroupedAndEmptyFallbacks() {
        val grouped = object : Info(mapOf("X-A" to listOf(" 中文 ", "2"))) {
            override fun getAllHeadersAsList() = emptyList<MutableMap.MutableEntry<String, String>>()
        }
        val empty = Response(request, Info(), ResponseBody.EMPTY)
        assertSame(Headers.EMPTY, empty.headers)
        val copy = empty.newBuilder().urlResponseInfo(grouped).build()
        assertEquals(listOf("中文", "2"), copy.headers("x-a"))
        assertSame(Headers.EMPTY, empty.headers)
        assertEquals(0, Headers.EMPTY.size)
    }

    @Test
    fun emptyBodiesAreReusableAcrossClosesAndConcurrentReads() {
        assertSame(RequestBody.EMPTY_REQUEST_BODY, RequestBody.EMPTY)
        assertEquals(0L, RequestBody.EMPTY.length())
        val empty = ResponseBody.EMPTY
        assertNull(empty.contentType())
        assertEquals(0L, empty.contentLength())
        empty.charStream().close()
        empty.source().buffer.writeUtf8("isolated")
        empty.close()
        concurrently {
            val sink = Buffer()
            repeat(2) {
                RequestBody.EMPTY.writeTo(sink)
                assertTrue(empty.bytes().isEmpty())
                assertEquals("", empty.string())
                assertEquals(-1, empty.charStream().use { it.read() })
                empty.close()
            }
            assertTrue(sink.exhausted())
        }
        assertNotSame(empty.source(), empty.source())
        "body".toResponseBody().use { assertSame(it.charStream(), it.charStream()) }
    }

    private fun <T> concurrently(block: () -> T): List<T> {
        val pool = Executors.newFixedThreadPool(8)
        val start = CyclicBarrier(8)
        try {
            val tasks = List(8) {
                pool.submit<T> {
                    start.await(2, TimeUnit.SECONDS)
                    block()
                }
            }
            return tasks.map { it.get(3, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
