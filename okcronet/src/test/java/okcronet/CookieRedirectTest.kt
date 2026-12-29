package okcronet

import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.Cookie
import okcronet.http.CookieJar
import okcronet.http.HttpUrl
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.addCookie
import org.chromium.net.UrlRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ProtocolException
import java.util.concurrent.Executor

class CookieRedirectTest {
    private val start = "https://app.example.com/data"
    private val builder = Request.Builder().url(start)

    @Test
    fun callbackConstructorsAndAddCookieStaySourceCompatible() {
        val request = builder.build()
        val constructor = ::ResponseCallback
        val callback = constructor(request, 1000, null, true)
        ResponseCallback(request, 1000, isFollowRedirect = false)
        SourceCallback(0)
        SourceCallback(0, null)
        SourceCallback(0, null, true)
        val engine = TestEngine { error("Unused") }
        val target = engine.newUrlRequestBuilder(start, callback, Executor { it.run() })
        val cookie = Cookie.parse(request.url, "a=1; Secure; HttpOnly; SameSite=None")!!
        assertSame(target, target.addCookie(emptyList()))
        assertNull(target.headers["Cookie"])
        target.addCookie(listOf(cookie, cookie.newBuilder().name("b").value("2").build()))
        assertEquals(listOf("a=1; b=2"), target.headers.build().values("Cookie"))
    }

    @Test
    fun loadReplacesMixedCaseHeadersAndRejectsUnusableCookies() {
        val request = builder.addHeader("COOKIE", "a=old").addHeader("coOkie", "b=old").build()
        val good = Cookie.parse(request.url, "a=1; Secure; path=/data; SameSite=Strict")!!
        val domain = good.newBuilder().name("b").value("2").domain("example.com").build()
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            override fun load(url: HttpUrl) = listOf(
                good, domain, good.newBuilder().expiresAt(1).build(),
                good.newBuilder().path("/wrong").build(),
                good.newBuilder().hostOnlyDomain("example.com").build(),
                domain.newBuilder().domain("com").build(),
                domain.newBuilder().domain("other.com").build()
            )
        }
        val engine = TestEngine { callback ->
            assertEquals(listOf("a=1; b=2"), headers.build().values("cookie"))
            FakeRequest(callback, byteArrayOf())
        }
        CronetClient.Builder(engine).setCookieJar(jar).build().newCall(request).execute().close()
        assertEquals(listOf("a=old", "b=old"), request.headers("Cookie"))
    }

    @Test
    fun jarReplacementDoesNotOverwriteLogicalCookiesOnTheNextSameOriginHop() {
        val request = builder.header("Cookie", "manual=1").build()
        val scoped = Cookie.parse(request.url, "temporary=1; Path=/data")!!
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            override fun load(url: HttpUrl) = listOf(scoped)
        }
        val engine = TestEngine { callback ->
            if (url == start) {
                assertEquals("temporary=1", headers["Cookie"])
                redirect(callback, Info(status = 302, address = url), "/other")
            } else {
                assertEquals("manual=1", headers["Cookie"])
                FakeRequest(callback, byteArrayOf(), Info(address = url))
            }
        }
        CronetClient.Builder(engine).setCookieJar(jar).build().newCall(request).execute().close()
    }

    @Test
    fun savePrecedesReloadAndOnlyLogicalHeadersSurviveNextHop() {
        val request = builder.header("Authorization", "secret").build()
        val events = mutableListOf<String>()
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            var saved = emptyList<Cookie>()
            override fun load(url: HttpUrl): List<Cookie> {
                events += "load ${url.encodedPath}"
                return saved
            }
            override fun save(url: HttpUrl, cookies: List<Cookie>) {
                events += "save ${url.encodedPath}"
                saved = cookies
            }
        }
        val target = "http://app.example.com/end"
        val finalInfo = Info(address = target, received = 11)
        val engine = TestEngine { callback ->
            when (url) {
                start -> {
                    assertNull(headers["Cookie"])
                    val cookies = mapOf("set-cookie" to listOf("a=1; Secure; Path=/next", "b=2; Secure"))
                    redirect(callback, Info(cookies, 302, url, received = 3), "/next")
                }
                "https://app.example.com/next" -> {
                    assertEquals("a=1; b=2", headers["Cookie"])
                    assertEquals("secret", headers["Authorization"])
                    redirect(callback, Info(status = 307, address = url, received = 7), target)
                }
                else -> {
                    assertEquals(target, url)
                    assertNull(headers["Cookie"])
                    assertNull(headers["Authorization"])
                    FakeRequest(callback, byteArrayOf(1), finalInfo)
                }
            }
        }
        val client = CronetClient.Builder(engine).setCookieJar(jar).build()
        val call = client.newCall(request)
        call.execute().use {
            assertSame(request, it.request)
            assertEquals(listOf(start, "https://app.example.com/next", target), it.urlChain)
            assertEquals(21L, it.receivedByteCount)
            finalInfo.received++
            assertEquals(22L, it.urlResponseInfo.receivedByteCount)
            assertEquals(1, it.body!!.bytes().size)
        }
        assertEquals(listOf("load /data", "save /data", "load /next", "load /end"), events)
        client.cancelAll()
        assertFalse(call.isCanceled)
    }

    @Test
    fun sensitiveHeadersAloneOptInAndAreStrippedOnOriginChange() {
        for (name in listOf("cookie", "aUthorization", "Proxy-AUTHORIZATION")) {
            for (dest in listOf("https://other.example.com/", "https://app.example.com:444/", "http://app.example.com/")) {
                val request = builder.addHeader(name, "secret").header("hOSt", "host").build()
                val engine = TestEngine { callback ->
                    when (url) {
                        start -> redirect(callback, Info(status = 302, address = url), "/same")
                        "https://app.example.com/same" -> {
                            assertEquals("secret", headers[name])
                            assertEquals("host", headers["Host"])
                            redirect(callback, Info(status = 302, address = url), dest)
                        }
                        dest -> {
                            assertNull(headers[name])
                            assertNull(headers["Host"])
                            redirect(callback, Info(status = 302, address = url), "/last")
                        }
                        else -> FakeRequest(callback, byteArrayOf(), Info(address = url))
                    }
                }
                CronetClient.Builder(engine).build().newCall(request).execute().use {
                    assertEquals(4, it.urlChain.size)
                }
                builder.removeHeader(name)
            }
        }
    }

    @Test
    fun managedRedirectsHonorMethodAndBodyMatrix() {
        for (method in listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")) {
            val body = if (method == "GET" || method == "HEAD") null else "body".toRequestBody()
            val request = builder.header("Transfer-Encoding", "chunked").header("Content-Encoding", "gzip")
                .method(method, body).build()
            for (code in listOf(301, 302, 303, 307, 308)) {
                val next = request.redirect(code, "/next")
                val drop = code == 303 && method != "HEAD" || code in 301..302 && method == "POST"
                assertEquals("$method $code", if (drop) "GET" else method, next.method)
                assertSame(if (drop) null else body, next.body)
                for (name in listOf("Content-Type", "Content-Length", "Content-Encoding", "Transfer-Encoding")) {
                    assertEquals(if (drop) null else request.header(name), next.header(name))
                }
            }
        }
    }

    @Test
    fun redirectLimitAndUnsupportedSchemesFailBeforeStartingAnotherRequest() {
        val request = builder.header("Cookie", "id=1").build()
        for (count in listOf(20, 21)) {
            var hops = 0
            val engine = TestEngine { callback ->
                if (hops++ < count) redirect(callback, Info(status = 302, address = url), "/$hops")
                else FakeRequest(callback, byteArrayOf(), Info(address = url))
            }
            val call = CronetClient.Builder(engine).build().newCall(request)
            if (count == 21) assertThrows(ProtocolException::class.java) { call.execute() }
            else call.execute().use { assertEquals(21, it.urlChain.size) }
            assertEquals(21, hops)
        }
        for (location in listOf("ftp://example.com/", "ws://example.com", "file:///etc", "http://[")) {
            assertThrows(ProtocolException::class.java) { request.redirect(302, location) }
        }
    }

    @Test
    fun nativeFollowAndDisabledFollowKeepTheirBehavior() {
        var followed = false
        val engine = TestEngine { callback ->
            object : FakeRequest(callback, byteArrayOf()) {
                override fun start() = callback.onRedirectReceived(this, Info(status = 302), "/next")
                override fun followRedirect() {
                    followed = true
                    callback.onResponseStarted(this, info)
                }
            }
        }
        val client = CronetClient.Builder(engine).setCookieJar(CookieJar.NO_COOKIES).build()
        client.newCall(builder.build()).execute().use { assertEquals(200, it.code) }
        assertTrue(followed)
        followed = false
        val disabled = CronetClient.Builder(engine).setFollowRedirect(false).build()
        disabled.newCall(builder.header("Cookie", "x=1").build()).execute().use {
            assertEquals(302, it.code)
            assertEquals(0, it.body!!.bytes().size)
        }
        assertFalse(followed)
    }

    @Test
    fun mixedCaseSetCookieHeadersAndStandaloneRedirectSaveAllCookies() {
        val saved = java.util.Collections.synchronizedList(mutableListOf<Cookie>())
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            override fun save(url: HttpUrl, cookies: List<Cookie>) {
                saved += cookies
            }
        }
        val mixedHeaders = linkedMapOf(
            "Set-Cookie" to listOf("upper=1"),
            "set-cookie" to listOf("lower=2")
        )
        val callback = SourceCallback(1000, jar, isFollowRedirect = true)
        var followed = false
        val redirectInfo = Info(mixedHeaders, status = 302, address = start)
        val finalInfo = Info(mapOf("SeT-CoOkIe" to listOf("final=3")), status = 200, address = "https://app.example.com/done")
        val request = object : FakeRequest(callback, byteArrayOf(), finalInfo) {
            override fun start() = callback.onRedirectReceived(this, redirectInfo, "/done")
            override fun followRedirect() {
                followed = true
                callback.onResponseStarted(this, finalInfo)
            }
        }
        request.start()
        assertEquals(200, callback.urlResponseInfo.httpStatusCode)
        callback.source.close()
        assertTrue(followed)
        assertEquals(listOf("upper", "lower", "final"), saved.map { it.name })
    }

    private fun redirect(callback: UrlRequest.Callback, info: Info, location: String) =
        object : FakeRequest(callback, byteArrayOf(), info) {
            override fun start() = callback.onRedirectReceived(this, info, location)
        }
}
