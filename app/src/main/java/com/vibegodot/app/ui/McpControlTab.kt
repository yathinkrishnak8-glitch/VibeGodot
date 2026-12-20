package com.vibegodot.app.ui

import android.graphics.BitmapFactory
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.FeedbackItem
import com.vibegodot.app.core.FeedbackQueue
import com.vibegodot.app.core.ProjectManager
import com.vibegodot.app.core.ProjectSummary
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun McpControlTab(
    onToggleServer: (Boolean) -> Unit,
    onToggleWakeLock: (Boolean) -> Unit,
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val state by McpState.state.collectAsStateWithLifecycle()
    val endpoint = "http://${state.host}:${state.port}/mcp"

    var projects by remember { mutableStateOf<List<ProjectSummary>>(emptyList()) }
    var captures by remember { mutableStateOf<List<File>>(emptyList()) }
    var feedbackItems by remember { mutableStateOf<List<FeedbackItem>>(emptyList()) }
    var showNewProjectDialog by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var newProjectName by remember { mutableStateOf("") }

    fun refreshMeta() {
        projects = ProjectManager.listProjects(context)
        captures = ProjectWorkspace.listCaptures(context)
        feedbackItems = FeedbackQueue.list(context, includeAcked = false)
    }

    LaunchedEffect(state.workspaceVersion, state.requestCount, state.pendingFeedbackCount) {
        refreshMeta()
    }

    val exportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val slug = ProjectManager.activeSlug(context)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        ProjectManager.exportProjectZip(context, slug, out)
                    } ?: error("Cannot open output stream")
                }
            }
            result.onSuccess {
                onShowMessage("Exported $slug.zip")
                TerminalLogBuffer.append("[Projects] Exported $slug.zip")
            }.onFailure {
                onShowMessage("Export failed: ${it.message}")
            }
        }
    }

    val importZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    var name = "imported"
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) name = c.getString(idx).removeSuffix(".zip")
                        }
                    }
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        ProjectManager.importProjectZip(context, name, input)
                    } ?: error("Cannot open zip stream")
                }
            }
            result.onSuccess { slug ->
                McpState.notifyWorkspaceChanged()
                refreshMeta()
                onShowMessage("Imported project '$slug'")
            }.onFailure {
                onShowMessage("Import failed: ${it.message}")
            }
        }
    }

    if (showNewProjectDialog) {
        AlertDialog(
            onDismissRequest = { showNewProjectDialog = false },
            title = { Text("New Project") },
            text = {
                OutlinedTextField(
                    value = newProjectName,
                    onValueChange = { newProjectName = it },
                    label = { Text("Project name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (newProjectName.isNotBlank()) {
                        runCatching { ProjectManager.createProject(context, newProjectName) }
                            .onSuccess { slug ->
                                McpState.notifyWorkspaceChanged()
                                refreshMeta()
                                newProjectName = ""
                                showNewProjectDialog = false
                                onShowMessage("Created '$slug'")
                            }
                            .onFailure { onShowMessage(it.message ?: "Failed") }
                    }
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewProjectDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showResetConfirm) {
        val activeSlug = ProjectManager.activeSlug(context)
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Reset '$activeSlug'?") },
            text = { Text("This permanently replaces all files in '$activeSlug' with the starter template.") },
            confirmButton = {
                Button(onClick = {
                    showResetConfirm = false
                    ProjectWorkspace.ensureSeeded(context, forceReset = true)
                    McpState.notifyWorkspaceChanged()
                    refreshMeta()
                    onShowMessage("Project '$activeSlug' reset to starter")
                }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("MCP HTTP Server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            text = if (state.isServerRunning) "Listening on port ${state.port}" else "Stopped",
                            color = if (state.isServerRunning) Color(0xFF4ADE80) else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Switch(checked = state.isServerRunning, onCheckedChange = onToggleServer)
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(endpoint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    IconButton(onClick = {
                        clipboard.setText(AnnotatedString(endpoint))
                        onShowMessage("Copied MCP endpoint")
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy URL")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Keep CPU Awake (WakeLock)", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Holds PARTIAL_WAKE_LOCK while MCP server runs",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = state.wakeLockEnabled, onCheckedChange = onToggleWakeLock)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Projects", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Row {
                        IconButton(onClick = { showNewProjectDialog = true }) {
                            Icon(Icons.Default.Add, contentDescription = "New project")
                        }
                        IconButton(onClick = { importZipLauncher.launch(arrayOf("application/zip", "*/*")) }) {
                            Icon(Icons.Default.FolderOpen, contentDescription = "Import zip")
                        }
                        IconButton(onClick = {
                            val slug = ProjectManager.activeSlug(context)
                            exportZipLauncher.launch("$slug.zip")
                        }) {
                            Icon(Icons.Default.Download, contentDescription = "Export zip")
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    projects.forEach { proj ->
                        FilterChip(
                            selected = proj.isActive,
                            onClick = {
                                if (!proj.isActive) {
                                    ProjectManager.switchProject(context, proj.slug)
                                    McpState.notifyWorkspaceChanged()
                                    refreshMeta()
                                    onShowMessage("Switched to '${proj.slug}'")
                                }
                            },
                            label = { Text("${proj.slug} (${proj.fileCount})") }
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onRunScene(ProjectWorkspace.resolveMainScene(context)) }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Run Scene")
                    }
                    OutlinedButton(onClick = { showResetConfirm = true }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Reset")
                    }
                }
            }
        }

        if (feedbackItems.isNotEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Feedback Inbox (${feedbackItems.size} pending)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF38BDF8)
                        )
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString("Check my latest VibeGodot feedback capture with get_latest_feedback() and fix the issue."))
                            onShowMessage("Copied agent prompt")
                        }) { Text("Copy Prompt") }
                    }
                    val latest = feedbackItems.first()
                    val latestBmp = remember(latest.id) {
                        val f = FeedbackQueue.readPngFile(context, latest.id)
                        if (f != null) {
                            runCatching {
                                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                BitmapFactory.decodeFile(f.absolutePath, opts)?.asImageBitmap()
                            }.getOrNull()
                        } else null
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (latestBmp != null) {
                            Image(
                                bitmap = latestBmp,
                                contentDescription = latest.id,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(width = 104.dp, height = 66.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black)
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                latest.note.ifBlank { "(No note — screenshot + telemetry attached)" },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                            val fps = latest.runtimeStats?.optInt("fps", 0) ?: 0
                            val dc = latest.runtimeStats?.optInt("draw_calls", 0) ?: 0
                            Text(
                                "${latest.scenePath} • ${fps}fps / ${dc}dc",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            FeedbackQueue.ack(context, latest.id)
                            val remaining = FeedbackQueue.pendingCount(context)
                            McpState.update { it.copy(pendingFeedbackCount = remaining) }
                            refreshMeta()
                            onShowMessage("Marked ${latest.id} acked")
                        }) { Text("Mark Acked") }
                        TextButton(onClick = {
                            FeedbackQueue.deleteAll(context)
                            McpState.update { it.copy(pendingFeedbackCount = 0) }
                            refreshMeta()
                            onShowMessage("Cleared feedback inbox")
                        }) { Text("Clear All") }
                    }
                }
            }
        }

        if (captures.isNotEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Recent Viewport Captures (${captures.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        captures.take(6).forEach { file ->
                            val bmp = remember(file.absolutePath, file.lastModified()) {
                                runCatching {
                                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                    BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
                                }.getOrNull()
                            }
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp,
                                    contentDescription = file.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(width = 110.dp, height = 74.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color.Black)
                                )
                            }
                        }
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("AI Tools (60 via JSON-RPC 2.0)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("Requests: ${state.requestCount} • Last: ${state.lastRequestSummary}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(2.dp))
                listOf(
                    "Guides: get_app_guide, get_ui_map + MCP resources & prompts",
                    "Files: list, read, write, write_gdscript, delete, move, search, upload_asset (optimize)",
                    "Projects: list/create/switch/delete_project, get_project_info, reset",
                    "Safety: validate_project, list_snapshots, rollback_snapshot",
                    "Models: inspect_model, preview_model (GLB v2 + OBJ)",
                    "Sculpt (Offline GLB v2): sculpt_create (incl. rock/pillar/lantern/cauldron), add_part, brush, op, batch, undo/redo, info, export",
                    "Sculta CAD (Rust Booleans): sculta_status, sculta_eval (pipe script -> GLB + 4-view PNG), sculta_inspect",
                    "Sandbox & Physics: run_sandbox (char/vehicle/prop), runtime_get/set_physics, switchable engines + custom sliders",
                    "Rigging & Anim: runtime_get_skeleton, runtime_set_bone, runtime_play_anim",
                    "2-Way Sidebar Chat: get_agent_messages, reply_to_agent_chat",
                    "Scene: create_scene, update_level_json, run_scene, stop_scene",
                    "Runtime (VibeBridge :8766): scene_tree, stats (tris/VRAM/ms), get/set_node, move_camera, eval",
                    "Feedback Inbox: get_feedback_queue, get_latest_feedback, ack_feedback",
                    "Logs & Vision: get/clear_terminal_logs, navigate_tab, capture_app_screen, capture_viewport, list_captures"
                ).forEach { line ->
                    Text("• $line", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
    }
}
