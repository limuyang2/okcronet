package io.github.limuyang2.okcronet.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.limuyang2.okcronet.demo.DefaultRequestPresets
import io.github.limuyang2.okcronet.demo.HeaderPair
import io.github.limuyang2.okcronet.demo.HttpMethod
import io.github.limuyang2.okcronet.demo.RequestMetrics
import io.github.limuyang2.okcronet.demo.RequestPreset
import io.github.limuyang2.okcronet.demo.RequestUiState
import io.github.limuyang2.okcronet.demo.formatBytes
import io.github.limuyang2.okcronet.demo.formatDuration
import io.github.limuyang2.okcronet.ui.components.CodeBlock
import io.github.limuyang2.okcronet.ui.components.ErrorBanner
import io.github.limuyang2.okcronet.ui.components.HttpStatusPill
import io.github.limuyang2.okcronet.ui.components.MetricTile
import io.github.limuyang2.okcronet.ui.components.ProtocolPill
import io.github.limuyang2.okcronet.ui.components.SectionCard
import io.github.limuyang2.okcronet.ui.components.StatusPill
import io.github.limuyang2.okcronet.ui.theme.OkCronetTheme

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RequestScreen(
    state: RequestUiState,
    onPresetSelected: (RequestPreset) -> Unit,
    onUrlChange: (String) -> Unit,
    onMethodChange: (HttpMethod) -> Unit,
    onBodyChange: (String) -> Unit,
    onDisableCacheChange: (Boolean) -> Unit,
    onFollowRedirectsChange: (Boolean) -> Unit,
    onSendClick: () -> Unit,
    onCancelClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedResponseTab by rememberSaveable { mutableIntStateOf(0) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "presets") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DefaultRequestPresets.forEach { preset ->
                    SuggestionChip(
                        onClick = { onPresetSelected(preset) },
                        label = { Text(preset.label) },
                    )
                }
            }
        }

        item(key = "composer") {
            SectionCard {
                Text(
                    text = "请求配置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    HttpMethod.entries.forEachIndexed { index, method ->
                        SegmentedButton(
                            selected = state.method == method,
                            onClick = { onMethodChange(method) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = HttpMethod.entries.size,
                            ),
                            label = {
                                Text(
                                    text = method.name,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            },
                        )
                    }
                }

                OutlinedTextField(
                    value = state.url,
                    onValueChange = onUrlChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("请求地址") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    trailingIcon = {
                        if (state.url.isNotEmpty()) {
                            IconButton(onClick = { onUrlChange("") }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "清除地址",
                                )
                            }
                        }
                    },
                )

                AnimatedVisibility(visible = state.method.hasBody) {
                    OutlinedTextField(
                        value = state.requestBody,
                        onValueChange = onBodyChange,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("JSON 请求体") },
                        minLines = 3,
                        maxLines = 6,
                        shape = RoundedCornerShape(12.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterChip(
                        selected = state.disableCache,
                        onClick = { onDisableCacheChange(!state.disableCache) },
                        label = { Text("禁用缓存") },
                    )
                    FilterChip(
                        selected = state.followRedirects,
                        onClick = { onFollowRedirectsChange(!state.followRedirects) },
                        label = { Text("跟随重定向") },
                    )
                }

                if (state.isLoading) {
                    Button(
                        onClick = onCancelClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onError,
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Icon(
                            imageVector = Icons.Rounded.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("取消请求")
                    }
                } else {
                    Button(
                        onClick = onSendClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("发起 ${state.method.name} 请求")
                    }
                }
            }
        }

        state.errorMessage?.let { message ->
            item(key = "error") {
                ErrorBanner(message = message)
            }
        }

        state.metrics?.let { metrics ->
            item(key = "metrics") {
                ResponseSection(
                    metrics = metrics,
                    headers = state.responseHeaders,
                    body = state.responseBody,
                    selectedTab = selectedResponseTab,
                    onSelectTab = { selectedResponseTab = it },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResponseSection(
    metrics: RequestMetrics,
    headers: List<HeaderPair>,
    body: String,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
) {
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "响应结果",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HttpStatusPill(statusCode = metrics.statusCode, statusText = metrics.statusText)
                ProtocolPill(protocol = metrics.protocol)
                if (metrics.wasCached) {
                    StatusPill(
                        text = "Cached",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricTile(
                label = "TTFB",
                value = formatDuration(metrics.ttfbMs),
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "总耗时",
                value = formatDuration(metrics.totalDurationMs),
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "接收字节",
                value = formatBytes(metrics.receivedBytes),
                modifier = Modifier.weight(1f),
            )
        }

        val tabs = listOf("正文", "响应头 (${headers.size})", "耗时详情")
        SecondaryTabRow(
            selectedTabIndex = selectedTab,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            tabs.forEachIndexed { index, title ->
                Tab(
                    selected = selectedTab == index,
                    onClick = { onSelectTab(index) },
                    text = { Text(title, maxLines = 1) },
                )
            }
        }

        when (selectedTab) {
            0 -> CodeBlock(text = body)
            1 -> HeadersList(headers = headers)
            2 -> TimingsDetail(metrics = metrics)
        }
    }
}

@Composable
private fun HeadersList(headers: List<HeaderPair>) {
    if (headers.isEmpty()) {
        Text(
            text = "无响应头",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        headers.forEachIndexed { index, pair ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = pair.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = pair.value,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (index < headers.lastIndex) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            }
        }
    }
}

@Composable
private fun TimingsDetail(metrics: RequestMetrics) {
    val rows = listOf(
        "最终 URL" to metrics.url,
        "协商协议" to metrics.protocol,
        "DNS 解析" to formatDuration(metrics.dnsMs),
        "TCP/QUIC 连接" to formatDuration(metrics.connectMs),
        "TLS 握手" to formatDuration(metrics.sslMs),
        "TTFB" to formatDuration(metrics.ttfbMs),
        "总耗时" to formatDuration(metrics.totalDurationMs),
        "命中缓存" to if (metrics.wasCached) "是" else "否",
        "代理服务器" to metrics.proxyServer.ifBlank { "直连" },
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = row.first,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 12.dp),
                )
                Text(
                    text = row.second,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace
                    ),
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private val SampleRequestState = RequestUiState(
    url = "https://www.fastly.com/quic-http-3",
    method = HttpMethod.GET,
    metrics = RequestMetrics(
        url = "https://www.fastly.com/quic-http-3",
        protocol = "h3",
        statusCode = 200,
        statusText = "OK",
        ttfbMs = 46L,
        totalDurationMs = 128L,
        dnsMs = 8L,
        connectMs = 21L,
        sslMs = 14L,
        receivedBytes = 18_432L,
        wasCached = false,
        proxyServer = "DIRECT",
    ),
    responseHeaders = listOf(
        HeaderPair("content-type", "text/html; charset=utf-8"),
        HeaderPair("alt-svc", "h3=\":443\"; ma=86400"),
    ),
    responseBody = "{\n  \"protocol\": \"h3\",\n  \"engine\": \"Cronet\",\n  \"status\": \"ok\"\n}",
)

@Preview(name = "Request Screen Light", showBackground = true)
@Composable
private fun RequestScreenLightPreview() {
    OkCronetTheme(darkTheme = false) {
        RequestScreen(
            state = SampleRequestState,
            onPresetSelected = {},
            onUrlChange = {},
            onMethodChange = {},
            onBodyChange = {},
            onDisableCacheChange = {},
            onFollowRedirectsChange = {},
            onSendClick = {},
            onCancelClick = {},
        )
    }
}

@Preview(name = "Request Screen Dark")
@Composable
private fun RequestScreenDarkPreview() {
    OkCronetTheme(darkTheme = true) {
        Surface(color = MaterialTheme.colorScheme.background) {
            RequestScreen(
                state = SampleRequestState,
                onPresetSelected = {},
                onUrlChange = {},
                onMethodChange = {},
                onBodyChange = {},
                onDisableCacheChange = {},
                onFollowRedirectsChange = {},
                onSendClick = {},
                onCancelClick = {},
            )
        }
    }
}
