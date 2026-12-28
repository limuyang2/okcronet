package io.github.limuyang2.okcronet.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.limuyang2.okcronet.demo.HeaderPair
import io.github.limuyang2.okcronet.demo.RequestLogEntry
import io.github.limuyang2.okcronet.demo.formatTimestamp
import io.github.limuyang2.okcronet.ui.components.CodeBlock
import io.github.limuyang2.okcronet.ui.components.HttpStatusPill
import io.github.limuyang2.okcronet.ui.components.ProtocolPill
import io.github.limuyang2.okcronet.ui.components.StatusPill
import io.github.limuyang2.okcronet.ui.theme.OkCronetTheme

@Composable
fun LogsScreen(
    logs: List<RequestLogEntry>,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (logs.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ReceiptLong,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
                Text(
                    text = "暂无拦截日志",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "在「请求」或「传输」页发起网络请求后，LogInterceptor 捕获的记录会实时显示在这里。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "logs_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "已记录 ${logs.size} 条请求",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onClearLogs) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("清空")
                }
            }
        }

        items(items = logs, key = { it.id }) { entry ->
            LogEntryCard(entry = entry)
        }
    }
}

@Composable
private fun LogEntryCard(entry: RequestLogEntry) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .clickable { expanded = !expanded }
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusPill(
                        text = entry.method,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    HttpStatusPill(statusCode = entry.statusCode)
                    ProtocolPill(protocol = entry.protocol)
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = formatTimestamp(entry.timestampMillis),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (expanded) "收起" else "展开",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = entry.url,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )

            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    if (entry.requestHeaders.isNotEmpty()) {
                        HeaderBlock(title = "Request Headers", headers = entry.requestHeaders)
                    }
                    if (entry.responseHeaders.isNotEmpty()) {
                        HeaderBlock(title = "Response Headers", headers = entry.responseHeaders)
                    }
                    if (entry.bodyPreview.isNotEmpty()) {
                        Text(
                            text = "Body Preview",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        CodeBlock(text = entry.bodyPreview)
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                }
            }
        }
    }
}

@Composable
private fun HeaderBlock(
    title: String,
    headers: List<HeaderPair>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
        CodeBlock(
            text = headers.joinToString("\n") { "${it.name}: ${it.value}" }
        )
    }
}

@Preview(name = "Logs Screen Populated", showBackground = true)
@Composable
private fun LogsScreenPreview() {
    OkCronetTheme {
        LogsScreen(
            logs = listOf(
                RequestLogEntry(
                    id = 1L,
                    timestampMillis = 1_735_400_000_000L,
                    method = "GET",
                    url = "https://www.fastly.com/quic-http-3",
                    statusCode = 200,
                    statusMessage = "OK",
                    protocol = "h3",
                    wasCached = false,
                    requestHeaders = listOf(HeaderPair("Accept", "*/*")),
                    responseHeaders = listOf(HeaderPair("content-type", "text/html")),
                    bodyPreview = "<!doctype html>...",
                ),
                RequestLogEntry(
                    id = 2L,
                    timestampMillis = 1_735_399_995_000L,
                    method = "POST",
                    url = "https://httpbin.org/post",
                    statusCode = 200,
                    statusMessage = "OK",
                    protocol = "h2",
                    wasCached = false,
                    requestHeaders = listOf(HeaderPair("Content-Type", "application/json")),
                    responseHeaders = listOf(HeaderPair("content-type", "application/json")),
                    bodyPreview = """{"ok":true}""",
                ),
            ),
            onClearLogs = {},
        )
    }
}
