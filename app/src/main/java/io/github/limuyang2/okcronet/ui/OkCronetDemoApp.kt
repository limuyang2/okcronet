package io.github.limuyang2.okcronet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Stream
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.limuyang2.okcronet.demo.DemoTab
import io.github.limuyang2.okcronet.demo.DemoViewModel
import io.github.limuyang2.okcronet.demo.DownloadPreset
import io.github.limuyang2.okcronet.demo.DownloadUiState
import io.github.limuyang2.okcronet.demo.EventStreamUiState
import io.github.limuyang2.okcronet.demo.HttpMethod
import io.github.limuyang2.okcronet.demo.RequestLogEntry
import io.github.limuyang2.okcronet.demo.RequestPreset
import io.github.limuyang2.okcronet.demo.RequestUiState
import io.github.limuyang2.okcronet.demo.UploadMode
import io.github.limuyang2.okcronet.demo.UploadUiState
import io.github.limuyang2.okcronet.ui.components.StatusPill
import io.github.limuyang2.okcronet.ui.screens.EventStreamScreen
import io.github.limuyang2.okcronet.ui.screens.LogsScreen
import io.github.limuyang2.okcronet.ui.screens.RequestScreen
import io.github.limuyang2.okcronet.ui.screens.TransferScreen
import io.github.limuyang2.okcronet.ui.theme.OkCronetTheme

@Composable
fun OkCronetDemoApp(
    viewModel: DemoViewModel = viewModel(),
) {
    val requestState by viewModel.requestState.collectAsStateWithLifecycle()
    val events by viewModel.events.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadState.collectAsStateWithLifecycle()
    val uploadState by viewModel.uploadState.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()

    OkCronetDemoContent(
        cronetVersion = viewModel.cronetVersion,
        requestState = requestState,
        events = events,
        onEditEvents = viewModel::editEvents,
        onStartEvents = viewModel::startEvents,
        onStopEvents = viewModel::stopEvents,
        downloadState = downloadState,
        uploadState = uploadState,
        logs = logs,
        onPresetSelected = viewModel::selectRequestPreset,
        onRequestUrlChange = viewModel::updateRequestUrl,
        onRequestMethodChange = viewModel::updateRequestMethod,
        onRequestBodyChange = viewModel::updateRequestBody,
        onDisableCacheChange = viewModel::toggleDisableCache,
        onFollowRedirectsChange = viewModel::toggleFollowRedirects,
        onSendRequest = viewModel::sendRequest,
        onCancelRequest = viewModel::cancelRequest,
        onDownloadPresetSelected = viewModel::selectDownloadPreset,
        onDownloadUrlChange = viewModel::updateDownloadUrl,
        onStartDownload = viewModel::startDownload,
        onToggleDownloadPause = viewModel::toggleDownloadPause,
        onCancelDownload = { viewModel.cancelDownload() },
        onUploadUrlChange = viewModel::updateUploadUrl,
        onUploadModeChange = viewModel::updateUploadMode,
        onUploadSizeChange = viewModel::updateUploadSize,
        onStartUpload = viewModel::startUpload,
        onCancelUpload = viewModel::cancelUpload,
        onClearLogs = viewModel::clearLogs,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkCronetDemoContent(
    cronetVersion: String,
    requestState: RequestUiState,
    events: EventStreamUiState,
    onEditEvents: (String, Boolean, String, Boolean) -> Unit,
    onStartEvents: () -> Unit,
    onStopEvents: () -> Unit,
    downloadState: DownloadUiState,
    uploadState: UploadUiState,
    logs: List<RequestLogEntry>,
    onPresetSelected: (RequestPreset) -> Unit,
    onRequestUrlChange: (String) -> Unit,
    onRequestMethodChange: (HttpMethod) -> Unit,
    onRequestBodyChange: (String) -> Unit,
    onDisableCacheChange: (Boolean) -> Unit,
    onFollowRedirectsChange: (Boolean) -> Unit,
    onSendRequest: () -> Unit,
    onCancelRequest: () -> Unit,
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
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by rememberSaveable { mutableStateOf(DemoTab.Request) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "OkCronet",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            StatusPill(
                                text = "HTTP/2 · QUIC · Brotli",
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        Text(
                            text = cronetVersion,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                DemoTab.entries.forEach { tab ->
                    val icon = when (tab) {
                        DemoTab.Request -> Icons.Rounded.Public
                        DemoTab.Events -> Icons.Rounded.Stream
                        DemoTab.Transfer -> Icons.Rounded.SwapVert
                        DemoTab.Logs -> Icons.AutoMirrored.Rounded.ReceiptLong
                    }
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = {
                            if (tab == DemoTab.Logs && logs.isNotEmpty()) {
                                BadgedBox(
                                    badge = {
                                        Badge {
                                            Text(logs.size.coerceAtMost(99).toString())
                                        }
                                    }
                                ) {
                                    Icon(icon, contentDescription = tab.label)
                                }
                            } else {
                                Icon(icon, contentDescription = tab.label)
                            }
                        },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            when (selectedTab) {
                DemoTab.Request -> RequestScreen(
                    state = requestState,
                    onPresetSelected = onPresetSelected,
                    onUrlChange = onRequestUrlChange,
                    onMethodChange = onRequestMethodChange,
                    onBodyChange = onRequestBodyChange,
                    onDisableCacheChange = onDisableCacheChange,
                    onFollowRedirectsChange = onFollowRedirectsChange,
                    onSendClick = onSendRequest,
                    onCancelClick = onCancelRequest,
                )

                DemoTab.Events -> EventStreamScreen(events, onEditEvents, onStartEvents, onStopEvents)

                DemoTab.Transfer -> TransferScreen(
                    downloadState = downloadState,
                    uploadState = uploadState,
                    onDownloadPresetSelected = onDownloadPresetSelected,
                    onDownloadUrlChange = onDownloadUrlChange,
                    onStartDownload = onStartDownload,
                    onToggleDownloadPause = onToggleDownloadPause,
                    onCancelDownload = onCancelDownload,
                    onUploadUrlChange = onUploadUrlChange,
                    onUploadModeChange = onUploadModeChange,
                    onUploadSizeChange = onUploadSizeChange,
                    onStartUpload = onStartUpload,
                    onCancelUpload = onCancelUpload,
                )

                DemoTab.Logs -> LogsScreen(
                    logs = logs,
                    onClearLogs = onClearLogs,
                )
            }
        }
    }
}

@Preview(name = "OkCronet App", showSystemUi = true)
@Composable
private fun OkCronetDemoAppPreview() {
    OkCronetTheme {
        OkCronetDemoContent(
            cronetVersion = "Cronet/134.0.6998.135@bundled",
            requestState = RequestUiState(),
            events = EventStreamUiState(),
            onEditEvents = { _, _, _, _ -> },
            onStartEvents = {},
            onStopEvents = {},
            downloadState = DownloadUiState(),
            uploadState = UploadUiState(),
            logs = emptyList(),
            onPresetSelected = {},
            onRequestUrlChange = {},
            onRequestMethodChange = {},
            onRequestBodyChange = {},
            onDisableCacheChange = {},
            onFollowRedirectsChange = {},
            onSendRequest = {},
            onCancelRequest = {},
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
            onClearLogs = {},
        )
    }
}
