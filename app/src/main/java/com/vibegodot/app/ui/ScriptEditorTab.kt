package com.vibegodot.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.ProjectValidator
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.SnapshotStore
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpState

@Composable
fun ScriptEditorTab(
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val mcpState by McpState.state.collectAsStateWithLifecycle()
    val editableExtensions = remember { setOf("gd", "tscn", "tres", "json", "godot", "cfg", "txt", "md") }
    var fileList by remember { mutableStateOf(listOf("MapLoader.gd", "VibeBridge.gd", "main.tscn", "level.json", "project.godot")) }
    var selectedFile by rememberSaveable { mutableStateOf("MapLoader.gd") }
    var editorText by remember { mutableStateOf("") }
    var validationBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    fun refreshFiles() {
        val discovered = ProjectWorkspace.listRelativeFilesByExtension(context, editableExtensions)
            .filterNot { it.startsWith(".godot/") }
        fileList = discovered.ifEmpty { listOf("MapLoader.gd", "main.tscn", "level.json", "project.godot") }
        if (selectedFile !in fileList) {
            selectedFile = fileList.first()
        }
    }

    fun loadFile(path: String) {
        editorText = runCatching { ProjectWorkspace.readTextFile(context, path) }
            .getOrElse { "# New file: res://$path\n" }
    }

    LaunchedEffect(mcpState.workspaceVersion) {
        refreshFiles()
    }

    LaunchedEffect(selectedFile, mcpState.workspaceVersion) {
        loadFile(selectedFile)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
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
                fileList.forEach { fileName ->
                    FilterChip(
                        selected = selectedFile == fileName,
                        onClick = { selectedFile = fileName },
                        label = { Text(fileName, fontSize = 12.sp) }
                    )
                }
            }
            IconButton(onClick = {
                val res = ProjectValidator.validate(context)
                val ok = res.optBoolean("ok", true)
                val errs = res.optInt("errorCount", 0)
                val warns = res.optInt("warningCount", 0)
                val firstMsg = if (errs > 0) {
                    res.optJSONArray("errors")?.optString(0) ?: "$errs errors"
                } else if (warns > 0) {
                    res.optJSONArray("warnings")?.optString(0) ?: "$warns warnings"
                } else {
                    "All project checks passed"
                }
                validationBanner = ok to "$errs err, $warns warn: $firstMsg"
            }) {
                Icon(Icons.Default.CheckCircle, contentDescription = "Validate project")
            }
            IconButton(onClick = {
                val id = SnapshotStore.latestSnapshotId(context, selectedFile)
                if (id == null) {
                    onShowMessage("No snapshot for res://$selectedFile")
                } else {
                    runCatching { SnapshotStore.rollback(context, id) }
                        .onSuccess {
                            loadFile(selectedFile)
                            McpState.notifyWorkspaceChanged()
                            onShowMessage("Restored snapshot $id")
                        }
                        .onFailure { onShowMessage("Rollback failed: ${it.message}") }
                }
            }) {
                Icon(Icons.Default.Undo, contentDescription = "Undo last save")
            }
            IconButton(onClick = {
                refreshFiles()
                loadFile(selectedFile)
                onShowMessage("Refreshed workspace files")
            }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh file list")
            }
        }

        validationBanner?.let { (ok, msg) ->
            Text(
                text = msg,
                color = if (ok) Color(0xFF7CE0C3) else Color(0xFFFF6B6B),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (ok) Color(0xFF132A24) else Color(0xFF2D1619),
                        RoundedCornerShape(6.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        OutlinedTextField(
            value = editorText,
            onValueChange = { editorText = it },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            label = {
                val lines = editorText.count { it == '\n' } + 1
                Text("res://$selectedFile • $lines lines")
            },
            textStyle = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    loadFile(selectedFile)
                    onShowMessage("Reloaded res://$selectedFile")
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Reload")
            }

            Button(
                onClick = {
                    runCatching {
                        ProjectWorkspace.writeTextFile(context, selectedFile, editorText)
                    }.onSuccess {
                        McpState.notifyWorkspaceChanged()
                        TerminalLogBuffer.append("[Editor] Saved res://$selectedFile")
                        onShowMessage("Saved res://$selectedFile")
                    }.onFailure {
                        onShowMessage("Save failed: ${it.message}")
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Save")
            }

            Button(
                onClick = {
                    val targetScene = if (selectedFile.endsWith(".tscn", ignoreCase = true)) {
                        "res://$selectedFile"
                    } else ProjectWorkspace.resolveMainScene(context)
                    runCatching {
                        ProjectWorkspace.writeTextFile(context, selectedFile, editorText)
                    }.onSuccess {
                        McpState.notifyWorkspaceChanged()
                        TerminalLogBuffer.append("[Editor] Saved & launching $targetScene")
                        onRunScene(targetScene)
                    }.onFailure {
                        onShowMessage("Run failed: ${it.message}")
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Run")
            }
        }
    }
}
