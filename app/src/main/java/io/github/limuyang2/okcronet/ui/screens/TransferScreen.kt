package io.github.limuyang2.okcronet.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.limuyang2.okcronet.demo.DefaultDownloadPresets
import io.github.limuyang2.okcronet.demo.DefaultUploadSizeOptions
import io.github.limuyang2.okcronet.demo.DownloadPreset
import io.github.limuyang2.okcronet.demo.DownloadUiState
import io.github.limuyang2.okcronet.demo.TransferMode
import io.github.limuyang2.okcronet.demo.TransferStatus
import io.github.limuyang2.okcronet.demo.UploadMode
import io.github.limuyang2.okcronet.demo.UploadUiState
import io.github.limuyang2.okcronet.demo.formatBytes
import io.github.limuyang2.okcronet.demo.formatDuration
import io.github.limuyang2.okcronet.demo.formatSpeed
import io.github.limuyang2.okcronet.ui.components.CodeBlock
import io.github.limuyang2.okcronet.ui.components.ErrorBanner
import io.github.limuyang2.okcronet.ui.components.HttpStatusPill
import io.github.limuyang2.okcronet.ui.components.MetricTile
import io.github.limuyang2.okcronet.ui.components.ProtocolPill
import io.github.limuyang2.okcronet.ui.components.SectionCard
import io.github.limuyang2.okcronet.ui.components.StatusPill
import io.github.limuyang2.okcronet.ui.components.TransferStatusPill
import io.github.limuyang2.okcronet.ui.theme.OkCronetTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferScreen(
    downloadState: DownloadUiState,
    uploadState: UploadUiState,
    onDownloadPresetSelected: (DownloadPreset) -> Unit,
    onDownloadUrlChange: (String) -> Unit,
    onStartDownload: () -> Unit,
    onToggleDownloadPause: () -> Unit,
    onCancelDownload: () -> Unit,
    onUploadUrlChange: (String) -> Unit,
    onUploadModeChange: (UploadMode) -> Unit,
    onUploadSizeChange: (Int) -> Unit,
    onStartUpload: () -> Unit,
    onCancelUpload: () -> Unit,
    modifier: Modifier = Modifier,
    initialMode: TransferMode = TransferMode.Download,
) {
    var mode by rememberSaveable { mutableStateOf(initialMode) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "mode_switch") {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                TransferMode.entries.forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = mode == item,
                        onClick = { mode = item },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = TransferMode.entries.size,
                        ),
                        label = { Text(item.label) },
                    )
                }
            }
        }

        when (mode) {
            TransferMode.Download -> {
                item(key = "download_panel") {
                    DownloadPanel(
                        state = downloadState,
                        onPresetSelected = onDownloadPresetSelected,
                        onUrlChange = onDownloadUrlChange,
                        onStart = onStartDownload,
                        onTogglePause = onToggleDownloadPause,
                        onCancel = onCancelDownload,
                    )
                }
            }

            TransferMode.Upload -> {
                item(key = "upload_panel") {
                    UploadPanel(
                        state = uploadState,
                        onUrlChange = onUploadUrlChange,
                        onModeChange = onUploadModeChange,
                        onSizeChange = onUploadSizeChange,
                        onStart = onStartUpload,
                        onCancel = onCancelUpload,
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadPanel(
    state: DownloadUiState,
    onPresetSelected: (DownloadPreset) -> Unit,
    onUrlChange: (String) -> Unit,
    onStart: () -> Unit,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit,
) {
    val isActive = state.isActive

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DefaultDownloadPresets.forEach { preset ->
                SuggestionChip(
                    enabled = !isActive,
                    onClick = { onPresetSelected(preset) },
                    label = { Text(preset.label) },
                )
            }
        }

        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "下载与断点续传",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.negotiatedProtocol.isNotBlank()) {
                        ProtocolPill(protocol = state.negotiatedProtocol)
                    }
                    TransferStatusPill(status = state.status)
                }
            }

            OutlinedTextField(
                value = state.url,
                onValueChange = onUrlChange,
                enabled = !isActive,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("下载地址") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                trailingIcon = {
                    if (!isActive && state.url.isNotEmpty()) {
                        IconButton(onClick = { onUrlChange("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = "清除地址")
                        }
                    }
                },
            )

            val progress = state.progress
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )
            } else if (state.status == TransferStatus.Running) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${formatBytes(state.downloadedBytes)} / ${formatBytes(state.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val pctText = progress?.let { "${(it * 100).toInt()}%" } ?: "--"
                Text(
                    text = pctText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetricTile(
                    label = "实时速度",
                    value = formatSpeed(state.speedBytesPerSec),
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "耗时",
                    value = formatDuration(state.elapsedMs.takeIf { it > 0L }),
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetricTile(
                    label = "Cronet 已收",
                    value = formatBytes(state.receivedBytes),
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "Okio 已交付",
                    value = formatBytes(state.deliveredBytes),
                    modifier = Modifier.weight(1f),
                )
            }

            if (isActive) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        onClick = onTogglePause,
                        enabled = state.canPause,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        val paused = state.status == TransferStatus.Paused
                        Icon(
                            imageVector = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            when (state.status) {
                                TransferStatus.Pausing -> "正在暂停"
                                TransferStatus.Paused -> "继续下载"
                                else -> "暂停下载"
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("取消")
                    }
                }
            } else {
                Button(
                    onClick = onStart,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("开始下载测试")
                }
            }

            state.resumeHint?.let { hint ->
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            state.savedFilePath?.let { fileName ->
                Text(
                    text = "已写入缓存文件：$fileName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        state.errorMessage?.let { ErrorBanner(message = it) }
    }
}

@Composable
private fun UploadPanel(
    state: UploadUiState,
    onUrlChange: (String) -> Unit,
    onModeChange: (UploadMode) -> Unit,
    onSizeChange: (Int) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
) {
    val isRunning = state.status == TransferStatus.Running

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "文件与表单上传",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.statusCode?.let { HttpStatusPill(statusCode = it) }
                    if (state.negotiatedProtocol.isNotBlank()) {
                        ProtocolPill(protocol = state.negotiatedProtocol)
                    }
                    TransferStatusPill(status = state.status)
                }
            }

            OutlinedTextField(
                value = state.url,
                onValueChange = onUrlChange,
                enabled = !isRunning,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("上传接口地址") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UploadMode.entries.forEach { mode ->
                    FilterChip(
                        selected = state.mode == mode,
                        enabled = !isRunning,
                        onClick = { onModeChange(mode) },
                        label = { Text(mode.label) },
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DefaultUploadSizeOptions.forEach { option ->
                    FilterChip(
                        selected = state.sizeBytes == option.bytes,
                        enabled = !isRunning,
                        onClick = { onSizeChange(option.bytes) },
                        label = { Text(option.label) },
                    )
                }
            }

            val progress = state.progress
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )
            } else if (isRunning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${formatBytes(state.uploadedBytes)} / ${formatBytes(state.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.attempt > 0) {
                        StatusPill(
                            text = "Attempt #${state.attempt}",
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    if (state.bodyComplete) {
                        StatusPill(
                            text = "Body Sent",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetricTile(
                    label = "上传速度",
                    value = formatSpeed(state.speedBytesPerSec),
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "耗时",
                    value = formatDuration(state.elapsedMs.takeIf { it > 0L }),
                    modifier = Modifier.weight(1f),
                )
            }

            if (isRunning) {
                Button(
                    onClick = onCancel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("取消上传")
                }
            } else {
                Button(
                    onClick = onStart,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudUpload,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("开始上传测试")
                }
            }
        }

        state.errorMessage?.let { ErrorBanner(message = it) }

        if (state.responsePreview.isNotEmpty()) {
            SectionCard {
                Text(
                    text = "服务端响应",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                CodeBlock(text = state.responsePreview)
            }
        }
    }
}

@Preview(name = "Transfer Download Paused", showBackground = true)
@Composable
private fun TransferDownloadPreview() {
    OkCronetTheme {
        TransferScreen(
            downloadState = DownloadUiState(
                status = TransferStatus.Paused,
                canPause = true,
                downloadedBytes = 2_670_000L,
                totalBytes = 4_372_373L,
                receivedBytes = 2_752_512L,
                deliveredBytes = 2_670_000L,
                speedBytesPerSec = 0.0,
                negotiatedProtocol = "h3",
                elapsedMs = 1_450L,
            ),
            uploadState = UploadUiState(),
            onDownloadPresetSelected = {},
            onDownloadUrlChange = {},
            onStartDownload = {},
            onToggleDownloadPause = {},
            onCancelDownload = {},
            onUploadUrlChange = {},
            onUploadModeChange = {},
            onUploadSizeChange = {},
            onStartUpload = {},
            onCancelUpload = {},
            initialMode = TransferMode.Download,
        )
    }
}

@Preview(name = "Transfer Upload Completed")
@Composable
private fun TransferUploadPreview() {
    OkCronetTheme(darkTheme = true) {
        Surface(color = MaterialTheme.colorScheme.background) {
            TransferScreen(
                downloadState = DownloadUiState(),
                uploadState = UploadUiState(
                    status = TransferStatus.Completed,
                    attempt = 1,
                    uploadedBytes = 524_612L,
                    totalBytes = 524_612L,
                    bodyComplete = true,
                    speedBytesPerSec = 1_240_000.0,
                    statusCode = 200,
                    negotiatedProtocol = "h2",
                    elapsedMs = 420L,
                    responsePreview = """{"form":{"source":"okcronet-compose-demo"},"url":"https://httpbin.org/post"}""",
                ),
                onDownloadPresetSelected = {},
                onDownloadUrlChange = {},
                onStartDownload = {},
                onToggleDownloadPause = {},
                onCancelDownload = {},
                onUploadUrlChange = {},
                onUploadModeChange = {},
                onUploadSizeChange = {},
                onStartUpload = {},
                onCancelUpload = {},
                initialMode = TransferMode.Upload,
            )
        }
    }
}
