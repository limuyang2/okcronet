package io.github.limuyang2.okcronet

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import io.github.limuyang2.okcronet.demo.DemoViewModel
import io.github.limuyang2.okcronet.demo.DownloadUiState
import io.github.limuyang2.okcronet.demo.TransferStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.buffer
import okio.source
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DemoDownloadLoopbackTest {
    private val runtime = InstrumentationRegistry.getInstrumentation()
    private val app = runtime.targetContext.applicationContext as Application
    private val store = ViewModelStore()
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5000 }
    private val worker = Executors.newSingleThreadExecutor()
    private val target = File(app.cacheDir, "pause-${server.localPort}.bin")
    private val partial = File(app.cacheDir, "${target.name}.part")
    private val data = ByteArray(1024 * 1024 + 31) { (it * 7).toByte() }
    private lateinit var model: DemoViewModel

    @Before
    fun setup() {
        runtime.runOnMainSync {
            model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[DemoViewModel::class.java]
            model.updateDownloadUrl("http://127.0.0.1:${server.localPort}/${target.name}")
        }
    }

    @After
    fun cleanup() {
        runtime.runOnMainSync { store.clear() }
        server.close()
        worker.shutdownNow()
        target.delete()
        partial.delete()
    }

    private fun awaitState(predicate: (DownloadUiState) -> Boolean): DownloadUiState = runBlocking {
        val state = withTimeout(6000) {
            model.downloadState.first { predicate(it) || it.status == TransferStatus.Failed }
        }
        check(predicate(state)) { state.toString() }
        state
    }

    private fun Socket.requestHeaders(): Map<String, String> {
        soTimeout = 5000
        val source = source().buffer()
        check(source.readUtf8LineStrict().startsWith("GET "))
        return buildMap {
            while (true) {
                val line = source.readUtf8LineStrict()
                if (line.isEmpty()) break
                put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
            }
        }
    }

    private fun pauseDuringTransfer(tag: String = "\"one\""): Long {
        val closed = worker.submit<Boolean> {
            server.accept().use { socket ->
                socket.requestHeaders()
                val output = socket.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\nETag: $tag\r\nContent-Length: ${data.size}\r\n\r\n"
                output.write(headers.toByteArray())
                output.write(data, 0, 256 * 1024)
                output.flush()
                // Hold the body open. Pausing the source alone leaves this socket alive.
                try {
                    socket.getInputStream().read() == -1
                } catch (_: java.net.SocketException) {
                    true
                }
            }
        }
        runtime.runOnMainSync { model.startDownload() }
        awaitState { it.canPause }
        runBlocking {
            withTimeout(3000) {
                while (partial.length() == 0L) delay(10)
            }
        }
        runtime.runOnMainSync { model.toggleDownloadPause() }
        val paused = awaitState { it.status == TransferStatus.Paused }
        assertTrue(closed.get(3, TimeUnit.SECONDS))
        assertEquals(partial.length(), paused.downloadedBytes)
        assertEquals(paused, model.downloadState.value)
        assertTrue(paused.downloadedBytes in 1L until data.size.toLong())
        assertEquals(0.0, paused.speedBytesPerSec, 0.0)
        return paused.downloadedBytes
    }

    @Test
    fun pauseClosesConnectionAndResumeAppendsFromSyncedOffset() {
        val offset = pauseDuringTransfer()
        val sent = worker.submit {
            server.accept().use { socket ->
                val request = socket.requestHeaders()
                assertEquals("bytes=$offset-", request["range"])
                assertEquals("\"one\"", request["if-range"])
                val headers = "HTTP/1.1 206 Partial Content\r\nETag: \"one\"\r\n" +
                    "Content-Range: bytes $offset-${data.lastIndex}/${data.size}\r\n" +
                    "Content-Length: ${data.size - offset}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(headers.toByteArray())
                    write(data, offset.toInt(), data.size - offset.toInt())
                }
            }
        }
        runtime.runOnMainSync { model.toggleDownloadPause() }
        val state = awaitState { it.status == TransferStatus.Completed }
        sent.get(3, TimeUnit.SECONDS)
        assertEquals(data.size.toLong(), state.downloadedBytes)
        assertEquals(data.size.toLong(), state.totalBytes)
        assertArrayEquals(data, target.readBytes())
        assertFalse(partial.exists())
    }

    @Test
    fun changedVersionOnPartialResponse_rejectsAppend() {
        val offset = pauseDuringTransfer()
        val sent = worker.submit {
            server.accept().use { socket ->
                socket.requestHeaders()
                val headers = "HTTP/1.1 206 Partial Content\r\nETag: \"changed\"\r\n" +
                    "Content-Range: bytes $offset-${data.lastIndex}/${data.size}\r\n" +
                    "Content-Length: ${data.size - offset}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(headers.toByteArray())
            }
        }
        runtime.runOnMainSync { model.toggleDownloadPause() }
        val state = awaitState { it.status == TransferStatus.Failed }
        sent.get(3, TimeUnit.SECONDS)
        assertTrue(state.errorMessage.orEmpty().contains("资源已变化"))
        assertFalse(target.exists())
    }

    @Test
    fun cancelWhilePaused_discardsPartialFile() {
        pauseDuringTransfer()
        runtime.runOnMainSync { model.cancelDownload() }
        assertEquals(TransferStatus.Canceled, model.downloadState.value.status)
        runBlocking {
            withTimeout(3000) {
                while (partial.exists()) delay(10)
            }
        }
        assertFalse(target.exists())
    }

    @Test
    fun weakETag_restartsFromZero() {
        pauseDuringTransfer("W/\"old\"")
        assertTrue(model.downloadState.value.resumeHint.orEmpty().contains("从头"))
        val sent = worker.submit {
            server.accept().use { socket ->
                val request = socket.requestHeaders()
                assertEquals("bytes=0-", request["range"])
                assertFalse(request.containsKey("if-range"))
                val headers = "HTTP/1.1 200 OK\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(headers.toByteArray())
                    write(data)
                }
            }
        }
        runtime.runOnMainSync { model.toggleDownloadPause() }
        awaitState { it.status == TransferStatus.Completed }
        sent.get(3, TimeUnit.SECONDS)
        assertArrayEquals(data, target.readBytes())
    }

    @Test
    fun ignoredRangeRestartsWithoutAppendingOldData() {
        pauseDuringTransfer()
        val replacement = "replacement".toByteArray()
        val sent = worker.submit {
            server.accept().use { socket ->
                socket.requestHeaders()
                val headers = "HTTP/1.1 200 OK\r\nContent-Length: ${replacement.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(headers.toByteArray())
                    write(replacement)
                }
            }
        }
        runtime.runOnMainSync { model.toggleDownloadPause() }
        val state = awaitState { it.status == TransferStatus.Completed }
        sent.get(3, TimeUnit.SECONDS)
        assertTrue(state.resumeHint.orEmpty().contains("从头"))
        assertArrayEquals(replacement, target.readBytes())
    }
}
