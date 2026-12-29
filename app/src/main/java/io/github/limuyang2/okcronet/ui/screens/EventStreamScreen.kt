package io.github.limuyang2.okcronet.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.limuyang2.okcronet.demo.EventStreamUiState
import io.github.limuyang2.okcronet.demo.TransferStatus
import io.github.limuyang2.okcronet.ui.components.CodeBlock
import io.github.limuyang2.okcronet.ui.components.ErrorBanner
import io.github.limuyang2.okcronet.ui.components.SectionCard
import io.github.limuyang2.okcronet.ui.components.StatusPill

@Composable
fun EventStreamScreen(
    state: EventStreamUiState,
    onEdit: (String, Boolean, String) -> Unit,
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
                        text = state.status.label,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("GET", "POST").forEachIndexed { index, method ->
                        SegmentedButton(
                            selected = state.post == (index == 1),
                            onClick = { onEdit(state.url, index == 1, state.body) },
                            enabled = !running,
                            shape = SegmentedButtonDefaults.itemShape(index, 2),
                            label = { Text(method) },
                        )
                    }
                }
                OutlinedTextField(
                    value = state.url,
                    onValueChange = { onEdit(it, state.post, state.body) },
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
                        onValueChange = { onEdit(state.url, true, it) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("JSON 请求体") },
                        minLines = 2,
                        maxLines = 5,
                        enabled = !running,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        shape = shape,
                    )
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
