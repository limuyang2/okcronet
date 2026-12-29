package okcronet.logging

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okcronet.CronetClient
import okcronet.download.FakeRequest
import okcronet.download.Info
import okcronet.download.TestEngine
import okcronet.http.FormBody
import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okcronet.http.ResponseBody.Companion.asResponseBody
import okcronet.http.ResponseBody.Companion.toResponseBody
import okcronet.logging.HttpLoggingInterceptor.Level
import okcronet.coroutines.lineFlow
import okio.Buffer
import okio.BufferedSink
import okio.ByteString.Companion.encodeUtf8
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException

class HttpLoggingInterceptorTest {
    private val request = Request.Builder().url("https://user:pass@example.com/items?key=private#fragment")
        .header("Authorization", "secret-a")
        .addHeader("Cookie", "secret-b")
        .addHeader("x-key", "secret-c")
        .addHeader("Proxy-Authorization", "secret-d")
        .build()
    private val info = Info(mapOf(
        "sEt-CoOkie" to listOf("secret-e", "secret-f"),
        "X-Trace" to listOf("public")
    ), cached = true)
    private val messages = mutableListOf<String>()
    private val logging = HttpLoggingInterceptor { messages += it }.apply {
        redactHeader("X-Key")
        maxBodyBytes = 4
    }
    private val text = "text/plain".toMediaType()
    private val client = CronetClient.Builder(TestEngine { error("intercepted") })
        .addInterceptor(logging)
        .addInterceptor {
            Response.Builder().requestParameter(it.request()).urlResponseInfo(info)
                .body("response".toResponseBody(text)).build()
        }.build()

    @Test
    fun levelsRedactHeadersAndBoundBothBodiesWithoutConsumingThem() {
        val post = request.newBuilder().post("payload".toRequestBody(text)).build()
        for (level in Level.entries) {
            messages.clear()
            logging.level = level
            client.newCall(post).execute().use {
                assertEquals("response", it.body!!.string())
                assertEquals("secret-a", it.request.header("Authorization"))
                assertEquals("secret-f", it.header("set-cookie"))
            }
            val log = messages.joinToString("\n")
            assertEquals(level == Level.NONE, messages.isEmpty())
            assertFalse(log.contains("secret"))
            assertFalse(log.contains("user:pass"))
            assertFalse(log.contains("private"))
            assertFalse(log.contains("fragment"))
            if (level != Level.NONE) {
                assertTrue(log.contains("POST https://example.com/items"))
                assertTrue(log.contains("ms, h2, cached=true"))
            }
            assertEquals(level >= Level.HEADERS, log.contains("X-Trace: public"))
            assertEquals(level >= Level.HEADERS, log.contains("Authorization: ██"))
            assertEquals(level == Level.BODY, messages.contains("payl"))
            assertEquals(level == Level.BODY, messages.contains("resp"))
            assertFalse(log.contains("payload"))
            assertFalse(log.contains("response"))
        }
    }

    @Test
    fun neverInvokesOneShotWritersAndIsolatesThrowingLoggers() {
        val oneShot = object : RequestBody() {
            override fun length() = 1L
            override fun contentType() = text
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = error("must not be read")
        }
        logging.level = Level.BODY
        client.newCall(request.newBuilder().post(oneShot).build()).execute().close()
        val broken = HttpLoggingInterceptor { error("logger unavailable") }.apply { level = Level.BODY }
        val builder = client.newBuilder()
        builder.interceptors().add(0, broken)
        builder.build().newCall(request).execute().use { assertEquals("response", it.body!!.string()) }
    }

    @Test
    fun interruptedPreviewClosesTheBodyAndPropagatesTheInterruption() {
        var closed = false
        val input = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long = throw InterruptedIOException("interrupted")
            override fun close() { closed = true }
        }
        logging.level = Level.BODY
        val intercepted = CronetClient.Builder(TestEngine { error("intercepted") })
            .addInterceptor(logging)
            .addInterceptor {
                Response.Builder().requestParameter(it.request()).urlResponseInfo(info)
                    .body(input.buffer().asResponseBody(text, 5)).build()
            }.build()
        assertThrows(InterruptedIOException::class.java) { intercepted.newCall(request).execute() }
        assertTrue(closed)
    }

    @Test
    fun bodyLoggingUsesRequestHeaderAndSkipsEmptyOrEncodedBodies() {
        logging.level = Level.BODY
        fun send(value: String, encoded: Boolean = false) {
            messages.clear()
            val builder = request.newBuilder().header("Content-Type", "text/plain").post(value.toRequestBody())
            if (encoded) builder.header("Content-Encoding", "gzip")
            client.newCall(builder.build()).execute().close()
        }
        send("hello")
        assertTrue("hell" in messages)
        send("hello", encoded = true)
        assertFalse("hell" in messages)
        send("")
        assertFalse("" in messages)
    }

    @Test
    fun skipPreviewsForStreamsUnknownLengthsAndManagedErrors() {
        logging.level = Level.BODY
        for (mime in listOf("text/event-stream", "application/x-ndjson", "text/plain", "application/json")) {
            val headers = mutableMapOf("Content-Type" to listOf(mime))
            if (mime != "text/plain") headers["Content-Length"] = listOf("8")
            val status = if (mime == "application/json") 429 else 200
            lateinit var network: FakeRequest
            val http = CronetClient.Builder(TestEngine {
                FakeRequest(it, "response".toByteArray(), Info(headers, status)).also { network = it }
            }).addInterceptor(logging).build()
            http.newCall(request.newBuilder().errorBodyPreview(3).build()).execute().use {
                assertEquals(0, network.reads)
                assertEquals("response", it.body!!.string())
            }
        }
    }

    @Test
    fun previewsFormAndByteStringBodiesWithinLimit() {
        logging.level = Level.BODY
        val form = FormBody.Builder().add("q", "value").build()
        client.newCall(request.newBuilder().post(form).build()).execute().close()
        assertTrue("q=va" in messages)
        val binary = "hello".encodeUtf8().toRequestBody(text)
        client.newCall(request.newBuilder().post(binary).build()).execute().close()
        assertTrue("hell" in messages)
    }

    @Test
    fun lineStreamsSkipEvenKnownLengthResponsePreviews() = runBlocking {
        val headers = Info(mapOf("Content-Type" to listOf("text/plain"), "Content-Length" to listOf("9")))
        lateinit var network: FakeRequest
        logging.level = Level.BODY
        logging.maxBodyBytes = 9
        val streaming = CronetClient.Builder(TestEngine {
            FakeRequest(it, "a\nsecret!".toByteArray(), headers, maxChunk = 2).also { network = it }
        }).addInterceptor(logging).build()
        assertEquals("a", streaming.lineFlow(request).first())
        assertEquals(1, network.reads)
        assertFalse(messages.any { it.contains("secret") })
    }
}
