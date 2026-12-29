package io.github.limuyang2.okcronet.demo

import android.app.Application
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.limuyang2.okcronet.LogInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okcronet.Call
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.MultipartBody
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.sse.EventSourceOptions
import okcronet.sse.SseEvent
import okcronet.sse.SseReconnectPolicy
import okcronet.sse.eventSourceSessionFlow
import org.chromium.net.RequestFinishedInfo
import java.io.File
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class DemoViewModel(application: Application) : AndroidViewModel(application) {

    private val cronetEngine = CronetEngineProvider.get(application)
    private val metricsExecutor = Executors.newCachedThreadPool()

    val cronetVersion: String = cronetEngine.versionString

    private val _requestState = MutableStateFlow(RequestUiState())
    val requestState: StateFlow<RequestUiState> = _requestState.asStateFlow()

    private val _events = MutableStateFlow(EventStreamUiState())
    val events = _events.asStateFlow()
    private var eventJob: Job? = null
    private val eventClient = CronetClient.Builder(cronetEngine)
        .addInterceptor(LogInterceptor(previewByteLimit = 0, onCaptured = ::appendLog))
        .build()

    private val _downloadState = MutableStateFlow(DownloadUiState())
    val downloadState: StateFlow<DownloadUiState> = _downloadState.asStateFlow()

    private val _uploadState = MutableStateFlow(UploadUiState())
    val uploadState: StateFlow<UploadUiState> = _uploadState.asStateFlow()

    private val _logs = MutableStateFlow<List<RequestLogEntry>>(emptyList())
    val logs: StateFlow<List<RequestLogEntry>> = _logs.asStateFlow()

    private val requestSeq = AtomicLong(0L)
    private val uploadSeq = AtomicLong(0L)

    @Volatile
    private var activeRequestCall: Call? = null
    private var requestJob: Job? = null

    @Volatile
    private var download: DemoDownload? = null
    private var downloadJob: Job? = null

    @Volatile
    private var activeUploadCall: Call? = null
    private var uploadJob: Job? = null

    fun selectRequestPreset(preset: RequestPreset) {
        _requestState.update {
            it.copy(
                url = preset.url,
                method = preset.method,
                requestBody = if (preset.body.isNotEmpty()) preset.body else it.requestBody,
                errorMessage = null,
            )
        }
    }

    fun updateRequestUrl(url: String) {
        _requestState.update { it.copy(url = url, errorMessage = null) }
    }

    fun updateRequestMethod(method: HttpMethod) {
        _requestState.update { it.copy(method = method) }
    }

    fun updateRequestBody(body: String) {
        _requestState.update { it.copy(requestBody = body) }
    }

    fun toggleDisableCache(disabled: Boolean) {
        _requestState.update { it.copy(disableCache = disabled) }
    }

    fun toggleFollowRedirects(follow: Boolean) {
        _requestState.update { it.copy(followRedirects = follow) }
    }

    fun sendRequest() {
        val current = _requestState.value
        val targetUrl = current.url.trim()
        if (targetUrl.isEmpty()) {
            _requestState.update { it.copy(errorMessage = "请输入有效的请求 URL") }
            return
        }

        cancelRequest()
        val token = requestSeq.incrementAndGet()
        _requestState.update {
            it.copy(
                isLoading = true,
                metrics = null,
                responseHeaders = emptyList(),
                responseBody = "",
                errorMessage = null,
            )
        }

        requestJob = viewModelScope.launch(Dispatchers.IO) {
            var call: Call? = null
            try {
                val client = CronetClient.Builder(cronetEngine)
                    .setCallTimeoutMillis(15_000)
                    .setFollowRedirect(current.followRedirects)
                    .addInterceptor(LogInterceptor(onCaptured = ::appendLog))
                    .setRequestFinishedInfoListener(
                        object : RequestFinishedInfo.Listener(metricsExecutor) {
                            override fun onRequestFinished(requestInfo: RequestFinishedInfo?) {
                                if (requestInfo == null || requestSeq.get() != token) return
                                val finishedMetrics = requestInfo.metrics
                                val responseInfo = requestInfo.responseInfo ?: return
                                _requestState.update { state ->
                                    state.copy(
                                        metrics = RequestMetrics(
                                            url = requestInfo.url,
                                            protocol = responseInfo.negotiatedProtocol.orEmpty()
                                                .ifBlank { "http/1.1" },
                                            statusCode = responseInfo.httpStatusCode,
                                            statusText = responseInfo.httpStatusText.orEmpty(),
                                            ttfbMs = finishedMetrics.ttfbMs,
                                            totalDurationMs = finishedMetrics.totalTimeMs
                                                ?: diffMillis(
                                                    finishedMetrics.requestStart,
                                                    finishedMetrics.requestEnd
                                                ),
                                            dnsMs = diffMillis(
                                                finishedMetrics.dnsStart,
                                                finishedMetrics.dnsEnd
                                            ),
                                            connectMs = diffMillis(
                                                finishedMetrics.connectStart,
                                                finishedMetrics.connectEnd
                                            ),
                                            sslMs = diffMillis(
                                                finishedMetrics.sslStart,
                                                finishedMetrics.sslEnd
                                            ),
                                            receivedBytes = finishedMetrics.receivedByteCount
                                                ?: responseInfo.receivedByteCount,
                                            wasCached = responseInfo.wasCached(),
                                            proxyServer = responseInfo.proxyServer.orEmpty(),
                                        )
                                    )
                                }
                            }
                        }
                    )
                    .build()

                val requestBuilder = Request.Builder().url(targetUrl)
                if (current.disableCache) {
                    requestBuilder.disableCache()
                }
                when (current.method) {
                    HttpMethod.GET -> requestBuilder.get()
                    HttpMethod.POST -> requestBuilder.post(
                        current.requestBody.toRequestBody(JSON_MEDIA_TYPE)
                    )
                    HttpMethod.PUT -> requestBuilder.put(
                        current.requestBody.toRequestBody(JSON_MEDIA_TYPE)
                    )
                    HttpMethod.DELETE -> requestBuilder.delete()
                }

                call = client.newCall(requestBuilder.build())
                activeRequestCall = call

                val startNanos = System.nanoTime()
                call.execute().use { response ->
                    val bodyText = response.body?.string().orEmpty()
                    val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                    val headers = LogInterceptor.logHeaders(response.headers)

                    if (requestSeq.get() != token) return@use
                    _requestState.update { state ->
                        val fallbackMetrics = state.metrics ?: RequestMetrics(
                            url = response.url,
                            protocol = response.negotiatedProtocol.orEmpty().ifBlank { "http/1.1" },
                            statusCode = response.code,
                            statusText = response.message,
                            ttfbMs = null,
                            totalDurationMs = elapsedMs,
                            dnsMs = null,
                            connectMs = null,
                            sslMs = null,
                            receivedBytes = response.receivedByteCount,
                            wasCached = response.wasCached,
                            proxyServer = response.proxyServer.orEmpty(),
                        )
                        state.copy(
                            isLoading = false,
                            metrics = fallbackMetrics,
                            responseHeaders = headers,
                            responseBody = bodyText.take(MAX_PREVIEW_CHARS),
                            errorMessage = null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (requestSeq.get() != token) return@launch
                val message = when {
                    e is CronetTimeoutException -> "请求超时"
                    call?.isCanceled == true -> "请求已取消"
                    else -> e.message ?: e.javaClass.simpleName
                }
                _requestState.update {
                    it.copy(isLoading = false, errorMessage = message)
                }
            } finally {
                if (activeRequestCall === call) {
                    activeRequestCall = null
                }
            }
        }
    }

    fun cancelRequest() {
        requestSeq.incrementAndGet()
        activeRequestCall?.cancel()
        activeRequestCall = null
        requestJob?.cancel()
        requestJob = null
        _requestState.update { it.copy(isLoading = false) }
    }

    fun updateDownloadUrl(url: String) {
        _downloadState.update { if (it.isActive) it else it.copy(url = url, errorMessage = null) }
    }

    fun selectDownloadPreset(preset: DownloadPreset) {
        updateDownloadUrl(preset.url)
    }

    fun startDownload() {
        val current = _downloadState.value
        if (current.isActive) return
        val url = current.url.trim()
        if (url.isEmpty()) {
            _downloadState.update { it.copy(errorMessage = "请输入下载地址") }
            return
        }

        val client = CronetClient.Builder(cronetEngine)
            .setCallTimeoutMillis(0L)
            .setReadTimeoutMillis(15_000L)
            .addInterceptor(LogInterceptor(previewByteLimit = 0L, onCaptured = ::appendLog))
            .build()
        val target = File(getApplication<Application>().cacheDir, resolveDownloadFileName(url))
        val task = DemoDownload(client, url, target)
        download = task
        _downloadState.value = DownloadUiState(url = url)
        runDownload(task)
    }

    private fun runDownload(task: DemoDownload) {
        val previous = downloadJob
        _downloadState.update {
            it.copy(status = TransferStatus.Running, canPause = false, resumeHint = null)
        }
        downloadJob = viewModelScope.launch {
            previous?.join()
            if (download !== task) return@launch
            try {
                val result = withContext(Dispatchers.IO) {
                    task.run { progress ->
                        _downloadState.update { state ->
                            if (download === task && state.status == TransferStatus.Running) progress else state
                        }
                    }
                }
                if (download === task) {
                    if (result.status == TransferStatus.Completed) download = null
                    _downloadState.value = result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (download !== task) return@launch
                download = null
                _downloadState.update {
                    it.copy(
                        status = TransferStatus.Failed,
                        canPause = false,
                        speedBytesPerSec = 0.0,
                        errorMessage = e.message ?: e.javaClass.simpleName,
                    )
                }
                withContext(Dispatchers.IO) { task.discard() }
            }
        }
    }

    fun toggleDownloadPause() {
        val task = download ?: return
        val current = _downloadState.value
        if (!current.canPause) return
        when (current.status) {
            TransferStatus.Running -> {
                _downloadState.update {
                    it.copy(status = TransferStatus.Pausing, canPause = false, speedBytesPerSec = 0.0)
                }
                task.stop()
            }
            TransferStatus.Paused -> {
                task.resume()
                runDownload(task)
            }
            else -> Unit
        }
    }

    fun cancelDownload(resetToIdle: Boolean = false) {
        val task = download
        download = null
        if (task != null) {
            task.stop()
            val previous = downloadJob
            downloadJob = viewModelScope.launch(Dispatchers.IO) {
                previous?.join()
                task.discard()
            }
        }
        _downloadState.update {
            when {
                resetToIdle -> DownloadUiState(url = it.url)
                it.isActive -> it.copy(
                    status = TransferStatus.Canceled, canPause = false,
                    speedBytesPerSec = 0.0, resumeHint = null,
                )
                else -> it
            }
        }
    }

    fun updateUploadUrl(url: String) {
        _uploadState.update { it.copy(url = url, errorMessage = null) }
    }

    fun updateUploadMode(mode: UploadMode) {
        _uploadState.update { it.copy(mode = mode) }
    }

    fun updateUploadSize(sizeBytes: Int) {
        _uploadState.update { it.copy(sizeBytes = sizeBytes) }
    }

    fun startUpload() {
        val current = _uploadState.value
        val targetUrl = current.url.trim()
        if (targetUrl.isEmpty()) {
            _uploadState.update { it.copy(errorMessage = "请输入上传地址") }
            return
        }

        cancelUpload()
        val token = uploadSeq.incrementAndGet()
        _uploadState.update {
            it.copy(
                status = TransferStatus.Running,
                attempt = 1,
                uploadedBytes = 0L,
                totalBytes = current.sizeBytes.toLong(),
                bodyComplete = false,
                speedBytesPerSec = 0.0,
                statusCode = null,
                negotiatedProtocol = "",
                elapsedMs = 0L,
                responsePreview = "",
                errorMessage = null,
            )
        }

        uploadJob = viewModelScope.launch(Dispatchers.IO) {
            val startNanos = System.nanoTime()
            var lastTickNanos = startNanos
            var lastTickBytes = 0L
            val tempFile = File(getApplication<Application>().cacheDir, "okcronet_demo_upload.bin")
            var call: Call? = null

            try {
                writeSamplePayload(tempFile, current.sizeBytes)

                val requestBody = when (current.mode) {
                    UploadMode.RawFile -> tempFile.toRequestBody(BINARY_MEDIA_TYPE)
                    UploadMode.MultipartForm -> MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("source", "okcronet-compose-demo")
                        .addFormDataPart("size", current.sizeBytes.toString())
                        .addFormDataPart(
                            name = "file",
                            filename = tempFile.name,
                            body = tempFile.toRequestBody(BINARY_MEDIA_TYPE),
                        )
                        .build()
                }

                val client = CronetClient.Builder(cronetEngine)
                    .setCallTimeoutMillis(60_000L)
                    .setWriteTimeoutMillis(20_000L)
                    .addInterceptor(LogInterceptor(onCaptured = ::appendLog))
                    .build()

                val request = Request.Builder()
                    .url(targetUrl)
                    .disableCache()
                    .post(requestBody)
                    .uploadProgress(metricsExecutor, 80L) { _, progress ->
                        if (uploadSeq.get() != token) return@uploadProgress
                        val now = System.nanoTime()
                        val deltaNanos = (now - lastTickNanos).coerceAtLeast(1L)
                        val deltaBytes = (progress.uploadedBytes - lastTickBytes).coerceAtLeast(0L)
                        val speed = if (deltaNanos >= 120_000_000L || progress.bodyComplete) {
                            lastTickNanos = now
                            lastTickBytes = progress.uploadedBytes
                            deltaBytes * 1_000_000_000.0 / deltaNanos
                        } else {
                            _uploadState.value.speedBytesPerSec
                        }
                        _uploadState.update { state ->
                            state.copy(
                                attempt = progress.attempt,
                                uploadedBytes = progress.uploadedBytes,
                                totalBytes = progress.totalBytes,
                                bodyComplete = progress.bodyComplete,
                                speedBytesPerSec = speed,
                                elapsedMs = (now - startNanos) / 1_000_000L,
                            )
                        }
                    }
                    .build()

                call = client.newCall(request)
                activeUploadCall = call

                call.execute().use { response ->
                    if (uploadSeq.get() != token) return@use
                    val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                    val preview = response.body?.string().orEmpty().take(MAX_PREVIEW_CHARS)
                    _uploadState.update { state ->
                        state.copy(
                            status = if (response.isSuccessful) {
                                TransferStatus.Completed
                            } else {
                                TransferStatus.Failed
                            },
                            statusCode = response.code,
                            negotiatedProtocol = response.negotiatedProtocol.orEmpty()
                                .ifBlank { "http/1.1" },
                            elapsedMs = elapsedMs,
                            responsePreview = preview,
                            errorMessage = if (response.isSuccessful) {
                                null
                            } else {
                                "HTTP ${response.code} ${response.message}"
                            },
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (uploadSeq.get() != token) return@launch
                val canceled = e !is CronetTimeoutException && call?.isCanceled == true
                _uploadState.update { state ->
                    state.copy(
                        status = if (canceled) TransferStatus.Canceled else TransferStatus.Failed,
                        speedBytesPerSec = 0.0,
                        errorMessage = when {
                            e is CronetTimeoutException -> "上传超时"
                            canceled -> null
                            else -> e.message ?: e.javaClass.simpleName
                        },
                    )
                }
            } finally {
                if (activeUploadCall === call) {
                    activeUploadCall = null
                }
            }
        }
    }

    fun cancelUpload() {
        uploadSeq.incrementAndGet()
        activeUploadCall?.cancel()
        activeUploadCall = null
        uploadJob?.cancel()
        uploadJob = null
        if (_uploadState.value.status == TransferStatus.Running) {
            _uploadState.update { it.copy(status = TransferStatus.Canceled, speedBytesPerSec = 0.0) }
        }
    }

    fun editEvents(url: String, post: Boolean, body: String, autoReconnect: Boolean = false) {
        _events.update {
            it.copy(url = url, post = post, body = body, autoReconnect = autoReconnect && !post, errorMessage = null)
        }
    }

    fun startEvents() {
        if (eventJob?.isActive == true) return
        val config = _events.value
        _events.value = EventStreamUiState(
            config.url, config.post, config.body, config.autoReconnect, status = TransferStatus.Running
        )
        eventJob = viewModelScope.launch {
            val start = System.nanoTime()
            val timer = launch {
                while (true) {
                    delay(1000)
                    _events.update { it.copy(elapsedMillis = (System.nanoTime() - start) / 1_000_000) }
                }
            }
            try {
                val builder = Request.Builder().url(config.url.trim())
                if (config.post) builder.post(config.body.toRequestBody(JSON_MEDIA_TYPE))
                val options = EventSourceOptions.Builder()
                if (config.autoReconnect && !config.post) {
                    options.reconnectPolicy(SseReconnectPolicy.Builder().build())
                }
                eventClient.eventSourceSessionFlow(builder.build(), options.build()).collect { event ->
                    _events.update { it.withEvent(event) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.update {
                    it.copy(
                        status = TransferStatus.Failed,
                        elapsedMillis = (System.nanoTime() - start) / 1_000_000,
                        errorMessage = e.message ?: e.javaClass.simpleName
                    )
                }
            } finally {
                timer.cancel()
            }
        }
    }

    private fun EventStreamUiState.withEvent(event: SseEvent): EventStreamUiState {
        val current = copy(metrics = event.metrics, elapsedMillis = event.metrics.durationMillis)
        return when (event) {
            is SseEvent.Open -> current.copy(reconnectAttempt = null, reconnectDelayMillis = null)
            is SseEvent.Reconnecting -> current.copy(
                reconnectAttempt = event.attempt, reconnectDelayMillis = event.delayMillis
            )
            is SseEvent.Closed -> current.copy(status = TransferStatus.Completed)
            is SseEvent.Comment -> current.copy(commentCount = commentCount + 1)
            is SseEvent.Retry -> current.copy(retryMillis = event.retryMillis)
            is SseEvent.Message -> {
                val message = buildString {
                    append(event.type?.take(80) ?: "message")
                    event.id?.let { append("  ·  ").append(it.take(80)) }
                    appendLine()
                    append(event.data.take(2048))
                    if (event.data.length > 2048) append("…")
                }
                current.copy(messages = (listOf(message) + messages).take(MAX_LOG_ENTRIES))
            }
        }
    }

    fun stopEvents() {
        if (_events.value.status != TransferStatus.Running) return
        eventJob?.cancel()
        _events.update { it.copy(status = TransferStatus.Canceled) }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    private fun appendLog(entry: RequestLogEntry) {
        _logs.update { existing ->
            (listOf(entry) + existing).take(MAX_LOG_ENTRIES)
        }
    }

    private fun resolveDownloadFileName(url: String): String {
        val segment = runCatching { url.toUri().lastPathSegment }.getOrNull()
        val sanitized = segment?.replace(Regex("[^A-Za-z0-9._-]"), "_")?.takeIf { it.isNotBlank() }
        return sanitized ?: "okcronet_demo_download.bin"
    }

    private fun writeSamplePayload(file: File, totalBytes: Int) {
        val chunk = ByteArray(16 * 1024) { index -> ('A'.code + (index % 26)).toByte() }
        file.outputStream().use { out ->
            var remaining = totalBytes
            while (remaining > 0) {
                val count = minOf(remaining, chunk.size)
                out.write(chunk, 0, count)
                remaining -= count
            }
        }
    }

    private fun diffMillis(start: Date?, end: Date?): Long? {
        if (start == null || end == null) return null
        val diff = end.time - start.time
        return diff.takeIf { it >= 0L }
    }

    override fun onCleared() {
        cancelRequest()
        stopEvents()
        cancelDownload()
        cancelUpload()
        metricsExecutor.shutdownNow()
        super.onCleared()
    }

    companion object {
        private const val MAX_PREVIEW_CHARS = 8_192
        private const val MAX_LOG_ENTRIES = 50
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val BINARY_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}
