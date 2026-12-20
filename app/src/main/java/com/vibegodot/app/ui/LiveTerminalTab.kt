package com.vibegodot.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.AgentChatQueue
import com.vibegodot.app.core.ErrorClassifier
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab 4: Dedicated Live Logs & Error Diagnostics viewer.
 * Script pasting & slash commands live in Tab 2 (Universal Code Console) so logs keep full height.
 */
@Composable
fun LiveTerminalTab(
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs by TerminalLogBuffer.lines.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()

    var autoScroll by rememberSaveable { mutableStateOf(true) }
    var filter by rememberSaveable { mutableStateOf("All") }
    var search by rememberSaveable { mutableStateOf("") }
    var dismissedErrorLine by remember { mutableStateOf<String?>(null) }

    val errorCount = remember(logs) { logs.count { ErrorClassifier.isErrorLine(it) } }
    val warnCount = remember(logs) { logs.count { ErrorClassifier.isWarningLine(it) } }

    val latestErrorLine = remember(logs) {
        logs.lastOrNull { ErrorClassifier.isErrorLine(it) }
    }
    val pinnedError = remember(latestErrorLine, dismissedErrorLine) {
        if (latestErrorLine != null && latestErrorLine != dismissedErrorLine) {
            ErrorClassifier.diagnose(latestErrorLine)
        } else null
    }

    val filtered = remember(logs, filter, search) {
        val needle = search.trim().lowercase()
        logs.filter { line ->
            val matchesFilter = when (filter) {
                "Errors" -> ErrorClassifier.isErrorLine(line) || ErrorClassifier.isWarningLine(line)
                "MCP" -> line.contains("[MCP]") || line.contains("[Projects]")
                "Godot" -> line.contains("godot", true) || line.contains("[Runner]") || line.contains("VibeBridge")
                "Sculta" -> line.contains("[Sculta]", true) || line.contains("[Sculpt]", true)
                "Lab" -> line.contains("[Sandbox]", true) || line.contains("[Physics]", true) || line.contains("[Chat]", true)
                else -> true
            }
            val matchesSearch = needle.isEmpty() || line.lowercase().contains(needle)
            matchesFilter && matchesSearch
        }
    }

    fun sendErrorToAi(errorLine: String) {
        val report = ErrorClassifier.buildAiReport(errorLine, logs)
        scope.launch(Dispatchers.IO) {
            AgentChatQueue.postUserMessage(context, report, scenePath = McpState.state.value.activeScene)
            withContext(Dispatchers.Main) {
                TerminalLogBuffer.append("[Chat] Sent error report to AI inbox")
                onShowMessage("Error sent to AI inbox")
            }
        }
    }

    LaunchedEffect(filtered.size, autoScroll) {
        if (autoScroll && filtered.isNotEmpty()) {
            listState.animateScrollToItem(filtered.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Filter chips + quick actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                listOf("All", "Errors", "MCP", "Godot", "Sculta", "Lab").forEach { tag ->
                    val label = if (tag == "Errors" && (errorCount > 0 || warnCount > 0)) {
                        "Errors ($errorCount)"
                    } else tag
                    FilterChip(
                        selected = filter == tag,
                        onClick = { filter = tag },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
                FilterChip(
                    selected = autoScroll,
                    onClick = { autoScroll = !autoScroll },
                    label = { Text("Scroll", fontSize = 11.sp) }
                )
            }
            IconButton(onClick = { onRunScene(ProjectWorkspace.resolveMainScene(context)) }) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Run scene")
            }
            IconButton(onClick = {
                clipboard.setText(AnnotatedString(filtered.joinToString("\n")))
                onShowMessage("Copied ${filtered.size} log lines")
            }) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy logs")
            }
            IconButton(onClick = {
                TerminalLogBuffer.clear()
                dismissedErrorLine = null
                onShowMessage("Logs cleared")
            }) {
                Icon(Icons.Default.Delete, contentDescription = "Clear logs")
            }
        }

        // Pinned latest diagnosed error banner
        pinnedError?.let { err ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF2B1418))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "⚠ ${err.title}",
                        color = Color(0xFFFF7B7B),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { sendErrorToAi(err.rawLine) }) {
                        Text("Send to AI", fontSize = 11.sp, color = Color(0xFF7CE0C3))
                    }
                    TextButton(onClick = { dismissedErrorLine = err.rawLine }) {
                        Text("Dismiss", fontSize = 11.sp, color = Color(0xFFADB6C8))
                    }
                }
                Text(err.hint, color = Color(0xFFE6C8CD), fontSize = 11.sp)
            }
        }

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Search logs ($errorCount err • $warnCount warn)") },
            singleLine = true
        )

        // Full-height color-coded log stream (tap any red error line to send to AI!)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0D12), MaterialTheme.shapes.medium)
                .padding(10.dp)
        ) {
            if (filtered.isEmpty()) {
                Text(
                    text = if (logs.isEmpty()) "Waiting for Godot / MCP / Sculta / Lab logs..." else "No matching lines.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(filtered) { line ->
                        val isErr = ErrorClassifier.isErrorLine(line)
                        val color = when {
                            isErr -> Color(0xFFFF6B6B)
                            ErrorClassifier.isWarningLine(line) -> Color(0xFFFFC857)
                            line.contains("[Sculta]", true) || line.contains("[Sculpt]", true) -> Color(0xFF7CE0C3)
                            line.contains("[Sandbox]", true) || line.contains("[Physics]", true) || line.contains("[Chat]", true) -> Color(0xFFFFB74D)
                            line.contains("[MCP]") || line.contains("[Projects]") -> Color(0xFF57A5FF)
                            line.contains("[Runner]") || line.contains("[Viewer") || line.contains("VibeBridge") || line.contains("Godot", true) -> Color(0xFFA8DADC)
                            else -> Color(0xFFD5DCE8)
                        }
                        Text(
                            text = line,
                            color = color,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            modifier = if (isErr) Modifier.clickable { sendErrorToAi(line) } else Modifier
                        )
                    }
                }
            }
        }
    }
}
