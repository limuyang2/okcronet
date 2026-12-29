package io.github.limuyang2.okcronet

import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import okcronet.CronetClient
import okcronet.DownloadProgress
import okcronet.http.Request
import okio.Buffer
import okio.buffer
import okio.source
import org.chromium.net.CronetEngine
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.GZIPOutputStream

/** Run with -PuploadLoopbackTests=true, using the opt-in loopback network policy. */
class DownloadLoopbackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine = CronetEngine.Builder(context).build()
    private val client = CronetClient.Builder(engine).build()
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
        soTimeout = 8000
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val url = "http://127.0.0.1:${server.localPort}/download"
    private val bytes = ByteArray(1024 * 1024 + 1) { (it * 31).toByte() }

    @After
    fun close() {
        server.close()
        worker.shutdownNow()
        engine.shutdown()
    }

    @Test
    fun transparentGzip_preservesHeadersAndReportsDecodedProgress() {
        val compressed = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(bytes) }
        }.toByteArray()
        val sent = serve(compressed, headers = "Content-Encoding: gzip\r\n")
        val events = CopyOnWriteArrayList<DownloadProgress>()
        val done = CountDownLatch(1)
        val request = Request.Builder().url(url)
            .downloadProgress(Executor { it.run() }, 100) { _, event ->
                events.add(event)
                if (event.bodyComplete) done.countDown()
            }.build()
        client.newCall(request).execute().use {
            assertEquals(compressed.size.toString(), it.headers["Content-Length"])
            assertEquals(-1L, it.body!!.contentLength())
            assertArrayEquals(bytes, it.body!!.bytes())
        }
        sent.get(3, TimeUnit.SECONDS)
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertTrue(events.all { it.totalBytes == -1L })
        assertEquals(1, events.count { it.bodyComplete })
        assertEquals(bytes.size.toLong(), events.last().downloadedBytes)
    }

    @Test
    fun disabledRedirect_deliversHeadersAndEmptyBody() {
        val sent = serve("ignore".toByteArray(), "302 Found", "Location: $url/next\r\n")
        val noRedirect = CronetClient.Builder(engine).setFollowRedirect(false)
            .setCallTimeoutMillis(0).build()
        noRedirect.newCall(Request.Builder().url(url).build()).execute().use {
            assertEquals(302, it.code)
            assertEquals("$url/next", it.headers["Location"])
            assertTrue(it.body!!.bytes().isEmpty())
        }
        sent.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun sameResponse_pauseAndResume_preservesEveryByteAndDeliversOnMainThread() {
        val sent = serve(bytes)
        val done = CompletableFuture<Boolean>()
        val request = Request.Builder().url(url).downloadProgress { count, total ->
            if (count == bytes.size.toLong()) {
                done.complete(total == count && Looper.myLooper() == Looper.getMainLooper())
            }
        }.build()
        client.newCall(request).execute().use { response ->
            val control = checkNotNull(response.downloadControl)
            val source = response.body!!.source()
            val output = Buffer()
            source.readFully(output, 196625)
            assertTrue(control.pause())
            val position = control.deliveredBytes
            val started = CountDownLatch(1)
            val held = CompletableFuture.supplyAsync {
                started.countDown()
                source.readAll(output)
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { held.get(100, TimeUnit.MILLISECONDS) }
            assertTrue(control.isPaused)
            assertEquals(position, control.deliveredBytes)
            assertTrue(control.resume())
            held.get(3, TimeUnit.SECONDS)
            assertArrayEquals(bytes, output.readByteArray())
            assertEquals(bytes.size.toLong(), control.receivedBytes)
            assertEquals(control.receivedBytes, control.deliveredBytes)
            assertFalse(control.pause())
        }
        assertTrue(done.get(3, TimeUnit.SECONDS))
        sent.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun cancelAll_releasesAPausedRead() {
        val sent = serve(bytes, earlyClose = true)
        val call = client.newCall(Request.Builder().url(url).build())
        call.execute().use { response ->
            val source = response.body!!.source()
            source.skip(65536)
            val control = checkNotNull(response.downloadControl)
            assertTrue(control.pause())
            val blocked = CompletableFuture.supplyAsync {
                runCatching { source.readByteArray() }.exceptionOrNull()
            }
            assertThrows(TimeoutException::class.java) { blocked.get(100, TimeUnit.MILLISECONDS) }
            client.cancelAll()
            assertTrue(blocked.get(2, TimeUnit.SECONDS) is IOException)
            assertTrue(call.isCanceled)
            assertFalse(control.resume())
        }
        sent.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun newRequest_usesSyncedFileOffsetDespiteOkioAndCronetReadAhead() {
        val file = File.createTempFile("download", ".part", context.cacheDir)
        val tag = "\"v1\""
        val cut = 196625L
        try {
            val original = serve(bytes, headers = "ETag: $tag\r\n", earlyClose = true)
            val first = Request.Builder().url(url).header("Range", "bytes=0-").build()
            client.newCall(first).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals(tag, response.headers["ETag"])
                val source = response.body!!.source()
                FileOutputStream(file).use { out ->
                    out.write(source.readByteArray(cut))
                    response.downloadControl!!.pause()
                    out.fd.sync()
                }
                assertEquals(cut, file.length())
                assertTrue(response.downloadControl!!.deliveredBytes >= cut)
            }
            original.get(3, TimeUnit.SECONDS)
            val offset = file.length()
            val range = "bytes $offset-${bytes.lastIndex}/${bytes.size}"
            val sent = serve(
                bytes.copyOfRange(offset.toInt(), bytes.size), "206 Partial Content",
                "Content-Range: $range\r\nETag: $tag\r\n"
            )
            val resume = first.newBuilder().header("Range", "bytes=$offset-")
                .header("If-Range", tag).build()
            client.newCall(resume).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals(range, response.headers["Content-Range"])
                assertEquals(tag, response.headers["ETag"])
                assertEquals(null, response.headers["Content-Encoding"])
                FileOutputStream(file, true).use { output ->
                    response.body!!.byteStream().copyTo(output)
                    output.fd.sync()
                }
            }
            val headers = sent.get(3, TimeUnit.SECONDS)
            assertEquals("bytes=$cut-", headers["range"])
            assertEquals(tag, headers["if-range"])
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            file.delete()
        }
    }

    private fun serve(
        data: ByteArray,
        status: String = "200 OK",
        headers: String = "",
        earlyClose: Boolean = false
    ) = worker.submit<Map<String, String>> {
        server.accept().use { socket ->
            socket.soTimeout = 5000
            val source = socket.source().buffer()
            val requestHeaders = mutableMapOf<String, String>()
            assertTrue(source.readUtf8LineStrict().startsWith("GET "))
            while (true) {
                val line = source.readUtf8LineStrict()
                if (line.isEmpty()) break
                requestHeaders[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
            }
            val head = "HTTP/1.1 $status\r\n${headers}Content-Length: ${data.size}\r\nConnection: close\r\n\r\n"
            val output = socket.getOutputStream()
            output.write(head.toByteArray())
            try {
                output.write(data)
            } catch (e: IOException) {
                if (!earlyClose) throw e
            }
            requestHeaders
        }
    }
}
