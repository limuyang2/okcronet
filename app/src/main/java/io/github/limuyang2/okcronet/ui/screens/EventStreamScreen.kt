package io.github.limuyang2.okcronet.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.limuyang2.okcronet.demo.EventStreamUiState
import io.github.limuyang2.okcronet.demo.TransferStatus
import io.github.limuyang2.okcronet.demo.formatBytes
import io.github.limuyang2.okcronet.demo.formatDuration
import io.github.limuyang2.okcronet.ui.components.CodeBlock
import io.github.limuyang2.okcronet.ui.components.ErrorBanner
import io.github.limuyang2.okcronet.ui.components.MetricTile
import io.github.limuyang2.okcronet.ui.components.SectionCard
import io.github.limuyang2.okcronet.ui.components.StatusPill

@Composable
fun EventStreamScreen(
    state: EventStreamUiState,
    onEdit: (String, Boolean, String, Boolean) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val running = state.status == TransferStatus.Running
    val shape = RoundedCornerShape(12.dp)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("事件流", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    StatusPill(
                        text = when {
                            !running -> state.status.label
                            state.reconnectAttempt != null -> "第 ${state.reconnectAttempt} 次重连中"
                            state.metrics == null -> "连接中"
                            state.eventCount == 0L -> "已连接 · 等待首条事件"
                            else -> "接收中"
                        },
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("GET", "POST").forEachIndexed { index, method ->
                        SegmentedButton(
                            selected = state.post == (index == 1),
                            onClick = { onEdit(state.url, index == 1, state.body, state.autoReconnect) },
                            enabled = !running,
                            shape = SegmentedButtonDefaults.itemShape(index, 2),
                            label = { Text(method) },
                        )
                    }
                }
                OutlinedTextField(
                    value = state.url,
                    onValueChange = { onEdit(it, state.post, state.body, state.autoReconnect) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("SSE 地址") },
                    placeholder = { Text("https://example.com/events") },
                    singleLine = true,
                    enabled = !running,
                    shape = shape,
                )
                if (state.post) {
                    OutlinedTextField(
                        value = state.body,
                        onValueChange = { onEdit(state.url, true, it, false) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("JSON 请求体") },
                        minLines = 2,
                        maxLines = 5,
                        enabled = !running,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        shape = shape,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().toggleable(
                            value = state.autoReconnect,
                            enabled = !running,
                            role = Role.Switch,
                            onValueChange = { onEdit(state.url, false, state.body, it) },
                        ),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("断开后自动重连（最多 5 次）", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = state.autoReconnect, onCheckedChange = null, enabled = !running)
                    }
                }
                Button(
                    onClick = if (running) onStop else onStart,
                    enabled = running || state.url.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = shape,
                    colors = if (running) ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ) else ButtonDefaults.buttonColors(),
                ) {
                    Text(if (running) "停止接收" else "开始接收")
                }
            }
        }
        state.errorMessage?.let { message -> item { ErrorBanner(message) } }
        state.metrics?.let { metrics ->
            item {
                SectionCard {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricTile("响应头", formatDuration(metrics.responseHeadersDurationMillis), Modifier.weight(1f))
                        MetricTile("首条事件", formatDuration(metrics.firstEventDurationMillis), Modifier.weight(1f))
                        MetricTile("持续时间", formatDuration(state.elapsedMillis), Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricTile("协议", metrics.negotiatedProtocol.orEmpty().ifBlank { "未知" }, Modifier.weight(1f))
                        MetricTile("已接收", formatBytes(metrics.receivedBytes), Modifier.weight(1f))
                        MetricTile("最近 ID", metrics.lastEventId ?: "--", Modifier.weight(1f))
                    }
                    if (state.commentCount > 0 || state.retryMillis != null) {
                        val retry = state.retryMillis?.let { "  ·  建议重试间隔 ${formatDuration(it)}" }.orEmpty()
                        Text("注释 / 心跳 ${state.commentCount}$retry", style = MaterialTheme.typography.bodySmall)
                    }
                    if (metrics.reconnectCount > 0 || running && state.reconnectAttempt != null) {
                        val wait = state.reconnectDelayMillis?.takeIf { running }
                            ?.let { "  ·  本次等待 ${formatDuration(it)}" }.orEmpty()
                        Text("已重连 ${metrics.reconnectCount} 次$wait", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item {
            Text(
                text = "已接收 ${state.eventCount} 条事件",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(state.messages) { message -> CodeBlock(message) }
    }
}
