package io.github.limuyang2.okcronet

import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okcronet.Call
import okcronet.Callback
import okcronet.CronetClient
import okcronet.UploadProgress
import okcronet.coroutines.awaitResponse
import okcronet.http.Cookie
import okcronet.http.CookieJar
import okcronet.http.ForwardingRequestBody
import okcronet.http.HttpUrl
import okcronet.http.HttpUrl.Companion.toHttpUrl
import okcronet.http.MultipartBody
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.buffer
import okio.source
import org.chromium.net.CronetEngine
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Run with -PuploadLoopbackTests=true. Traffic stays on the device. */
class UploadRedirectTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine = CronetEngine.Builder(context).build()
    private val client = CronetClient.Builder(engine)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder().header("X-Test", "upload").build()
            chain.proceed(request)
        }
        .build()
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
        soTimeout = 10000
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val url = "http://127.0.0.1:${server.localPort}/data"

    @After
    fun close() {
        server.close()
        worker.shutdownNow()
        engine.shutdown()
    }

    @Test
    fun managedRedirects_replayDescriptorAndSaveCookiesBeforeEachHop() {
        val file = File.createTempFile("cookie-replay", ".bin", context.cacheDir)
        val bytes = ByteArray(65537) { it.toByte() }
        file.writeBytes(bytes)
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val fd = descriptor.fileDescriptor
        val jar = object : CookieJar by CookieJar.NO_COOKIES {
            var saved = emptyList<Cookie>()
            override fun load(url: HttpUrl) = saved
            override fun save(url: HttpUrl, cookies: List<Cookie>) { saved = cookies }
        }
        val request = Request.Builder().url(url).post(descriptor.toRequestBody())
            .header("Authorization", "local").build()
        val call = CronetClient.Builder(engine).setCookieJar(jar).build().newCall(request)
        try {
            ServerSocket(0, 1, server.inetAddress).use { second ->
                second.soTimeout = 8000
                val last = "http://127.0.0.1:${second.localPort}/end"
                val incoming = worker.submit {
                    for ((index, status) in listOf(307, 308, 303, 200).withIndex()) {
                        val listener = if (status == 200) second else server
                        listener.accept().use { socket ->
                            socket.soTimeout = 8000
                            val source = socket.source().buffer()
                            val method = source.readUtf8LineStrict().substringBefore(' ')
                            val headers = source.readHeaders()
                            assertEquals(if (index == 0) null else "step=$index", headers["cookie"])
                            if (status == 200) {
                                assertEquals("GET", method)
                                assertNull(headers["authorization"])
                                assertNull(headers["content-type"])
                                assertFalse(fd.valid())
                            } else {
                                assertEquals("POST", method)
                                assertEquals("local", headers["authorization"])
                                assertArrayEquals(bytes, source.readBody(headers))
                            }
                            val target = if (status == 303) last else "$url/$status"
                            val location = if (status == 200) "" else "Location: $target\r\n"
                            val cookie = "Set-Cookie: step=${index + 1}; Path=/; SameSite=Lax; HttpOnly\r\n"
                            val reply = "HTTP/1.1 $status OK\r\n$location$cookie" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().write(reply.toByteArray())
                        }
                    }
                }
                try {
                    call.awaitResponseBlocking().use {
                        assertSame(request, it.request)
                        assertEquals(listOf(url, "$url/307", "$url/308", last), it.urlChain)
                        assertTrue(it.receivedByteCount > 0)
                        it.body!!.bytes()
                    }
                    assertEquals("4", jar.saved.single().value)
                    assertEquals("Lax", jar.saved.single().sameSite)
                } finally {
                    incoming.get(3, TimeUnit.SECONDS)
                }
            }
        } finally {
            call.cancel()
            descriptor.close()
            file.delete()
        }
    }

    @Test
    fun apkContainsPublicSuffixRules() {
        val host = "https://app.example.co.uk".toHttpUrl()
        assertNull(Cookie.parse(host, "id=1; Domain=co.uk"))
        assertFalse(Cookie.parse(host, "id=1; Domain=example.co.uk")!!.hostOnly)
    }

    @Test
    fun fileAndOneShotMultipart_replayAcross307And308() {
        val file = File.createTempFile("redirect", ".bin", context.cacheDir)
        try {
            val bytes = ByteArray(1024 * 1024 + 1) { (it * 31).toByte() }
            file.writeBytes(bytes)
            for (async in listOf(false, true)) {
                checkUpload(file.toRequestBody(), bytes, async)
                for (chunked in listOf(false, true)) {
                    val writes = AtomicInteger()
                    fun multipart() = MultipartBody.Builder("boundary")
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("first", file.name, file.toRequestBody())
                        .addFormDataPart("second", "item", object : RequestBody() {
                            override fun isOneShot() = true
                            override fun length() = if (chunked) -1L else bytes.size.toLong()
                            override fun contentType() = null
                            override fun writeTo(sink: BufferedSink) {
                                writes.incrementAndGet()
                                sink.write(bytes)
                            }
                        })
                        .build()
                    val expected = Buffer().apply { multipart().writeTo(this) }.readByteArray()
                    writes.set(0)
                    checkUpload(multipart(), expected, async)
                    assertEquals(1, writes.get())
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun checkUpload(body: RequestBody, expected: ByteArray, async: Boolean) {
        val complete = CountDownLatch(3)
        val events = CopyOnWriteArrayList<Pair<Call, UploadProgress>>()
        val builder = Request.Builder().url(url).post(body)
            .uploadProgress(Executor { it.run() }, 100) { call, progress ->
                events.add(call to progress)
                if (progress.bodyComplete) complete.countDown()
            }
        val request = builder.build()
        builder.uploadProgress(null)
        val call = client.newCall(request)
        send(call, async, expected, listOf(307, 308, 200))
        assertTrue(complete.await(3, TimeUnit.SECONDS))
        assertTrue(events.all { it.first === call })
        val updates = events.map { it.second }
        assertEquals(listOf(1, 2, 3), updates.filter { it.bodyComplete }.map { it.attempt })
        for (attempt in 1..3) {
            val round = updates.filter { it.attempt == attempt }
            if (attempt > 1) assertEquals(0L, round.first().uploadedBytes)
            assertTrue(round.zipWithNext().all { (a, b) -> a.uploadedBytes <= b.uploadedBytes })
            assertTrue(round.all { it.totalBytes == body.length() })
            assertEquals(expected.size.toLong(), round.last().uploadedBytes)
            assertTrue(round.last().bodyComplete)
        }
    }

    @Test
    fun cancelAwaitResponseStopsWrappedPipeAndReleasesDescriptor() = runBlocking {
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        val fd = reader.fileDescriptor
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val body = object : ForwardingRequestBody(reader.toRequestBody()) {
            override fun writeTo(sink: BufferedSink) {
                started.countDown()
                try {
                    super.writeTo(sink)
                } finally {
                    stopped.countDown()
                }
            }
        }
        val request = Request.Builder().url(url).post(body).build()
        val call = client.newBuilder().setWriteTimeoutMillis(0).build().newCall(request)
        writer.use {
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                call.awaitResponse().use { error("unexpected response") }
            }
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS))
                job.cancelAndJoin()
                assertTrue(call.isCanceled)
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
                assertFalse(fd.valid())
            } finally {
                call.cancel()
            }
        }
    }

    @Test
    fun cancelBeforeFirstByte_interruptsWriterWithoutTimeout() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun length() = 1L
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                try {
                    writing.countDown()
                    release.await()
                } finally {
                    stopped.countDown()
                }
            }
        }
        val request = Request.Builder().url(url).post(body).build()
        val call = CronetClient.Builder(engine).setWriteTimeoutMillis(0).setCallTimeoutMillis(0)
            .build().newCall(request)
        val failed = CountDownLatch(1)
        try {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    failed.countDown()
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            call.cancel()
            assertTrue(stopped.await(3, TimeUnit.SECONDS))
            assertTrue(failed.await(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            call.cancel()
        }
    }

    @Test
    fun emptyAndSingleBlockBody_reportOnMainThread() {
        for (bytes in listOf(byteArrayOf(), byteArrayOf(42))) {
            val event = CompletableFuture<Triple<Long, Long, Boolean>>()
            val request = Request.Builder().url(url).post(bytes.toRequestBody())
                .uploadProgress { written, total ->
                    event.complete(Triple(written, total, Looper.myLooper() == Looper.getMainLooper()))
                }.build()
            send(client.newCall(request), false, bytes, listOf(200))
            assertEquals(Triple(bytes.size.toLong(), bytes.size.toLong(), true), event.get(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun clonedCall_startsANewProgressSequence() {
        val calls = CopyOnWriteArrayList<Call>()
        val done = CountDownLatch(2)
        val bytes = byteArrayOf(42)
        val request = Request.Builder().url(url).post(bytes.toRequestBody())
            .uploadProgress(Executor { it.run() }, 0) { call, event ->
                if (event.attempt == 1 && event.bodyComplete) {
                    calls.add(call)
                    done.countDown()
                }
            }.build()
        val first = client.newCall(request)
        val second = first.clone()
        send(first, false, bytes, listOf(200))
        send(second, true, bytes, listOf(200))
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertEquals(setOf(first, second), calls.toSet())
    }

    private fun send(call: Call, async: Boolean, expected: ByteArray, codes: List<Int>) {
        val incoming = worker.submit {
            for (status in codes) {
                server.accept().use { socket ->
                    socket.soTimeout = 8000
                    val source = socket.source().buffer()
                    assertTrue(source.readUtf8LineStrict().startsWith("POST "))
                    val headers = source.readHeaders()
                    assertEquals("upload", headers["x-test"])
                    assertEquals(call.request().header("Content-Type"), headers["content-type"])
                    assertArrayEquals(expected, source.readBody(headers))
                    val result = if (status == 200) "200 OK" else "$status Redirect\r\nLocation: $url/$status"
                    val reply = "HTTP/1.1 $result\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(reply.toByteArray())
                }
            }
        }
        try {
            val response = if (async) call.awaitResponseBlocking() else call.execute()
            response.use {
                assertEquals(200, it.code)
                it.body!!.bytes()
            }
        } finally {
            incoming.get(3, TimeUnit.SECONDS)
        }
    }

    private fun BufferedSource.readHeaders(): Map<String, String> {
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readUtf8LineStrict()
            if (line.isEmpty()) return headers
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
    }

    private fun BufferedSource.readBody(headers: Map<String, String>): ByteArray {
        val output = Buffer()
        if (headers["transfer-encoding"] == "chunked") {
            while (true) {
                val size = readUtf8LineStrict().substringBefore(';').toLong(16)
                readFully(output, size)
                readUtf8LineStrict()
                if (size == 0L) break
            }
        } else {
            readFully(output, headers.getValue("content-length").toLong())
        }
        return output.readByteArray()
    }

    private fun Call.awaitResponseBlocking(): Response {
        val result = CompletableFuture<Response>()
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.completeExceptionally(e)
            }

            override fun onResponse(call: Call, response: Response) {
                result.complete(response)
            }
        })
        return result.get(12, TimeUnit.SECONDS)
    }
}
