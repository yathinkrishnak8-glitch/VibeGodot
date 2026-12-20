package com.vibegodot.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer

@Composable
fun LiveTerminalTab(
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val logs by TerminalLogBuffer.lines.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    var autoScroll by rememberSaveable { mutableStateOf(true) }
    var filter by rememberSaveable { mutableStateOf("All") }
    var search by rememberSaveable { mutableStateOf("") }

    val filtered = remember(logs, filter, search) {
        val needle = search.trim().lowercase()
        logs.filter { line ->
            val matchesFilter = when (filter) {
                "Errors" -> line.contains("ERROR", true) || line.contains(" E/") || line.contains("AndroidRuntime", true) || line.contains("WARN", true)
                "MCP" -> line.contains("[MCP]") || line.contains("[Projects]")
                "Godot" -> line.contains("godot", true) || line.contains("[Runner]") || line.contains("VibeBridge")
                else -> true
            }
            val matchesSearch = needle.isEmpty() || line.lowercase().contains(needle)
            matchesFilter && matchesSearch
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
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("All", "Errors", "MCP", "Godot").forEach { tag ->
                    FilterChip(
                        selected = filter == tag,
                        onClick = { filter = tag },
                        label = { Text(tag, fontSize = 11.sp) }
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
                onShowMessage("Terminal cleared")
            }) {
                Icon(Icons.Default.Delete, contentDescription = "Clear logs")
            }
        }

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Filter logs...") },
            singleLine = true
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0D12), MaterialTheme.shapes.medium)
                .padding(10.dp)
        ) {
            if (filtered.isEmpty()) {
                Text(
                    text = if (logs.isEmpty()) "Waiting for Godot / MCP logcat output..." else "No matching lines.",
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
                        val color = when {
                            line.contains("ERROR", ignoreCase = true) ||
                                line.contains(" E/", ignoreCase = false) ||
                                line.contains("AndroidRuntime", ignoreCase = true) -> Color(0xFFFF6B6B)
                            line.contains("WARN", ignoreCase = true) -> Color(0xFFFFC857)
                            line.contains("[MCP]") || line.contains("[Projects]") -> Color(0xFF57A5FF)
                            line.contains("[Runner]") || line.contains("[Viewer") || line.contains("VibeBridge") || line.contains("Godot", ignoreCase = true) -> Color(0xFF7CE0C3)
                            else -> Color(0xFFD5DCE8)
                        }
                        Text(
                            text = line,
                            color = color,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                }
            }
        }
    }
}
