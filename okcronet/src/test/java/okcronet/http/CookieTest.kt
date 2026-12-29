package okcronet.http

import okcronet.http.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

class CookieTest {
    private fun resource() = checkNotNull(javaClass.getResourceAsStream("/okcronet-psl/publicsuffixes.bin"))

    @Test
    fun bundledRulesCoverExactWildcardExceptionPrivateIdnAndDefault() {
        val data = resource().use { it.readBytes() }
        assertEquals(132737, data.size)
        assertEquals(
            "c75ab827afd7ffff59a51b14729c25dbfc3b45237eb40ccf02bec7b7d44304a4",
            MessageDigest.getInstance("SHA-256").digest(data).toHexString()
        )
        val db = PublicSuffixDatabase.get()
        for (host in listOf("com", "co.uk", "github.io", "a.ck", "公司.cn", "127.0.0.1", "::1")) {
            assertNull(host, db.getEffectiveTldPlusOne(host))
        }
        for ((host, expected) in mapOf(
            "www.example.co.uk." to "example.co.uk",
            "cdn.foo.github.io" to "foo.github.io",
            "a.b.c.ck" to "b.c.ck",
            "a.www.ck" to "www.ck",
            "x.city.kawasaki.jp" to "city.kawasaki.jp",
            "a.b.公司.cn" to "b.公司.cn",
            "a.b.xn--55qx5d.cn" to "b.xn--55qx5d.cn",
            "a.b.unknown" to "b.unknown"
        )) assertEquals(host, expected, db.getEffectiveTldPlusOne(host))
    }

    @Test
    fun missingOrCorruptRulesFailClosedAndWarnOncePerLoad() {
        val logs = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { logs += record }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger("OkCronet")
        logger.addHandler(handler)
        try {
            val corrupt = resource().use { it.readBytes() }.apply { this[100]++ }
            val missing = PublicSuffixDatabase { null }
            val damaged = PublicSuffixDatabase { corrupt.inputStream() }
            repeat(3) {
                assertNull(missing.getEffectiveTldPlusOne("private.example.com"))
                assertNull(damaged.getEffectiveTldPlusOne("private.example.com"))
            }
            assertEquals(2, logs.size)
            assertTrue(logs.all { it.thrown == null && "private" !in it.message })
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test
    fun interruptedLoaderRetriesAndRestoresInterruptWhileOtherThreadsShareOneLoad() {
        val opens = AtomicInteger()
        val database = PublicSuffixDatabase {
            if (opens.incrementAndGet() == 1) throw InterruptedIOException()
            resource()
        }
        try {
            assertEquals("example.com", database.getEffectiveTldPlusOne("www.example.com"))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(2, opens.get())
        val concurrent = PublicSuffixDatabase {
            opens.incrementAndGet()
            resource()
        }
        val lookups = List(8) {
            CompletableFuture.supplyAsync { concurrent.getEffectiveTldPlusOne("www.example.com") }
        }
        lookups.forEach { assertEquals("example.com", it.get(3, TimeUnit.SECONDS)) }
        assertEquals(3, opens.get())
    }

    @Test
    fun domainCannotEscapePublicSuffixAndExactSuffixBecomesHostOnly() {
        for (domain in listOf("com", "co.uk", "github.io", "a.ck", "公司.cn")) {
            val header = "id=1; Domain=.$domain"
            assertNull(Cookie.parse("https://x.$domain/".toHttpUrl(), header))
            val cookie = Cookie.parse("https://$domain/".toHttpUrl(), header)!!
            assertTrue(cookie.hostOnly)
            assertFalse(cookie.matches("https://x.$domain/".toHttpUrl()))
        }
        val ip = "http://127.0.0.1/".toHttpUrl()
        assertTrue(Cookie.parse(ip, "id=1; Domain=127.0.0.1")!!.hostOnly)
        assertTrue(Cookie.parse(ip, "id=1")!!.hostOnly)
        val url = "https://foo.www.ck/".toHttpUrl()
        assertFalse(Cookie.parse(url, "id=1; Domain=www.ck")!!.hostOnly)
        assertNull(Cookie.parse(url, "id=1; Domain=unrelated.com"))
    }

    @Test
    fun sameSiteAndBuilderRoundTripAllFieldsWithoutMakingSessionCookiesPersistent() {
        val url = "https://app.example.com/p/q".toHttpUrl()
        val header = "id=1; domain=.example.com; Max-Age=20; secure; HttpOnly; SameSite=Lax; SAMEsite=Strict"
        val cookie = Cookie.parse(url, header)!!
        assertEquals("Strict", cookie.sameSite)
        assertTrue(cookie.toString().endsWith("; samesite=Strict"))
        assertEquals(cookie, cookie.newBuilder().build())
        assertEquals(cookie.hashCode(), cookie.newBuilder().build().hashCode())
        assertNotEquals(cookie, cookie.newBuilder().sameSite("None").build())
        assertThrows(IllegalArgumentException::class.java) { cookie.newBuilder().sameSite(" Lax") }
        val session = Cookie.parse(url, "x=")!!
        assertNull(session.sameSite)
        assertEquals(session, session.newBuilder().build())
        assertFalse(session.newBuilder().value("v").build().persistent)
        assertEquals("id=1; x=", cookieHeader(listOf(cookie, session)))
    }
}
