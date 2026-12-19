package com.vibegodot.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpForegroundService
import com.vibegodot.app.mcp.McpState
import com.vibegodot.app.ui.VibeGodotTheme
import com.vibegodot.app.viewer.GlbMeshData
import com.vibegodot.app.viewer.GlbParser
import com.vibegodot.app.viewer.GlbPreviewPane
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var deepLinkTab by mutableIntStateOf(-1)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            TerminalLogBuffer.append("[VibeGodot] POST_NOTIFICATIONS granted")
        } else {
            TerminalLogBuffer.append("[VibeGodot] POST_NOTIFICATIONS denied; FGS still runs silently")
        }
        McpForegroundService.start(this, McpState.state.value.wakeLockEnabled)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProjectWorkspace.ensureSeeded(this)
        if (savedInstanceState == null && intent.hasExtra(EXTRA_OPEN_TAB)) {
            deepLinkTab = extractTabFromIntent(intent)
        }

        setContent {
            VibeGodotTheme {
                var selectedTab by rememberSaveable { mutableIntStateOf(TAB_MCP) }
                val mcpUi by McpState.state.collectAsStateWithLifecycle()
                LaunchedEffect(deepLinkTab) {
                    if (deepLinkTab in TAB_MCP..TAB_TERMINAL) {
                        selectedTab = deepLinkTab
                        deepLinkTab = -1
                    }
                }
                LaunchedEffect(mcpUi.requestedTab) {
                    val req = mcpUi.requestedTab
                    if (req != null && req in TAB_MCP..TAB_TERMINAL) {
                        selectedTab = req
                        McpState.clearTabRequest()
                    }
                }
                VibeGodotShell(
                    selectedTab = selectedTab,
                    onSelectTab = { selectedTab = it },
                    onToggleServer = { enable -> toggleMcpServer(enable) },
                    onToggleWakeLock = { enabled ->
                        McpState.update { it.copy(wakeLockEnabled = enabled) }
                        if (McpState.state.value.isServerRunning) {
                            McpForegroundService.setWakeLock(this, enabled)
                        }
                    },
                    onRunScene = { scene -> launchScene(scene) }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(EXTRA_OPEN_TAB)) {
            deepLinkTab = extractTabFromIntent(intent)
        }
    }

    private fun extractTabFromIntent(intent: Intent?): Int {
        return intent?.getIntExtra(EXTRA_OPEN_TAB, TAB_MCP)?.coerceIn(TAB_MCP, TAB_TERMINAL)
            ?: TAB_MCP
    }

    private fun toggleMcpServer(enable: Boolean) {
        if (!enable) {
            McpForegroundService.stop(this)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            McpForegroundService.start(this, McpState.state.value.wakeLockEnabled)
        }
    }

    private fun launchScene(scenePath: String) {
        TerminalLogBuffer.append("[UI] Launching :godot_runner -> $scenePath")
        McpState.update { it.copy(activeScene = scenePath, isGodotRunning = true) }
        startActivity(GodotRunnerActivity.createLaunchIntent(this, scenePath))
    }

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        const val TAB_MCP = 0
        const val TAB_EDITOR = 1
        const val TAB_VIEWER = 2
        const val TAB_TERMINAL = 3
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VibeGodotShell(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onToggleServer: (Boolean) -> Unit,
    onToggleWakeLock: (Boolean) -> Unit,
    onRunScene: (String) -> Unit
) {
    val mcpState by McpState.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val showToast: (String) -> Unit = { msg ->
        scope.launch { snackbarHostState.showSnackbar(msg) }
    }

    val tabTitle = when (selectedTab) {
        MainActivity.TAB_MCP -> "MCP Control"
        MainActivity.TAB_EDITOR -> "Script Editor"
        MainActivity.TAB_VIEWER -> "Model Viewer"
        else -> "Live Terminal"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(
                                    if (mcpState.isServerRunning) Color(0xFF4ADE80)
                                    else Color(0xFF6B7280)
                                )
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "VibeGodot • $tabTitle",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == MainActivity.TAB_MCP,
                    onClick = { onSelectTab(MainActivity.TAB_MCP) },
                    icon = { Icon(Icons.Default.Dns, contentDescription = "MCP") },
                    label = { Text("MCP") }
                )
                NavigationBarItem(
                    selected = selectedTab == MainActivity.TAB_EDITOR,
                    onClick = { onSelectTab(MainActivity.TAB_EDITOR) },
                    icon = { Icon(Icons.Default.Code, contentDescription = "Editor") },
                    label = { Text("Editor") }
                )
                NavigationBarItem(
                    selected = selectedTab == MainActivity.TAB_VIEWER,
                    onClick = { onSelectTab(MainActivity.TAB_VIEWER) },
                    icon = { Icon(Icons.Default.ViewInAr, contentDescription = "Viewer") },
                    label = { Text("Viewer") }
                )
                NavigationBarItem(
                    selected = selectedTab == MainActivity.TAB_TERMINAL,
                    onClick = { onSelectTab(MainActivity.TAB_TERMINAL) },
                    icon = { Icon(Icons.Default.Terminal, contentDescription = "Terminal") },
                    label = { Text("Terminal") }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                MainActivity.TAB_MCP -> McpControlTab(
                    onToggleServer = onToggleServer,
                    onToggleWakeLock = onToggleWakeLock,
                    onRunScene = onRunScene,
                    onShowMessage = showToast
                )
                MainActivity.TAB_EDITOR -> ScriptEditorTab(
                    onRunScene = onRunScene,
                    onShowMessage = showToast
                )
                MainActivity.TAB_VIEWER -> ModelViewerTab(onShowMessage = showToast)
                MainActivity.TAB_TERMINAL -> LiveTerminalTab(
                    onRunScene = onRunScene,
                    onShowMessage = showToast
                )
            }
        }
    }
}

@Composable
private fun McpControlTab(
    onToggleServer: (Boolean) -> Unit,
    onToggleWakeLock: (Boolean) -> Unit,
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val state by McpState.state.collectAsStateWithLifecycle()
    val endpoint = "http://${state.host}:${state.port}/mcp"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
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
                    Switch(
                        checked = state.isServerRunning,
                        onCheckedChange = onToggleServer
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = endpoint,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium
                    )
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
                    Switch(
                        checked = state.wakeLockEnabled,
                        onCheckedChange = onToggleWakeLock
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Runtime Status", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("Status: ${state.statusText}", style = MaterialTheme.typography.bodyMedium)
                Text("Requests handled: ${state.requestCount}", style = MaterialTheme.typography.bodyMedium)
                Text("Last call: ${state.lastRequestSummary}", style = MaterialTheme.typography.bodyMedium)
                Text("Active scene: ${state.activeScene}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)

                Spacer(modifier = Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onRunScene(state.activeScene) }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Run Scene")
                    }
                    OutlinedButton(onClick = {
                        ProjectWorkspace.ensureSeeded(context, forceReset = true)
                        TerminalLogBuffer.append("[Workspace] Starter project reset")
                        onShowMessage("Starter project reset")
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Reset Starter")
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Exposed JSON-RPC 2.0 Tools (19)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                listOf(
                    "write_file / write_gdscript / read_file / delete_file",
                    "rename_or_move_file / search_project_files / list_project_files",
                    "upload_asset(path, base64) / get_project_info()",
                    "inspect_model(path) / preview_model(path)",
                    "create_scene(...) / update_level_json(...)",
                    "run_scene(scene_path) / stop_scene() / reset_starter_project()",
                    "get_terminal_logs(lines) / clear_terminal_logs()",
                    "capture_viewport()"
                ).forEach { tool ->
                    Text(
                        text = "• $tool",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }
}

@Composable
private fun ScriptEditorTab(
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val mcpState by McpState.state.collectAsStateWithLifecycle()
    val editableExtensions = remember { setOf("gd", "tscn", "tres", "json", "godot", "cfg", "txt", "md") }
    var fileList by remember { mutableStateOf(listOf("MapLoader.gd", "main.tscn", "level.json", "project.godot")) }
    var selectedFile by rememberSaveable { mutableStateOf("MapLoader.gd") }
    var editorText by remember { mutableStateOf("") }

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

    LaunchedEffect(selectedFile) {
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
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                fileList.forEach { fileName ->
                    FilterChip(
                        selected = selectedFile == fileName,
                        onClick = { selectedFile = fileName },
                        label = { Text(fileName) }
                    )
                }
            }
            IconButton(onClick = {
                refreshFiles()
                loadFile(selectedFile)
                onShowMessage("Refreshed workspace files")
            }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh file list")
            }
        }

        OutlinedTextField(
            value = editorText,
            onValueChange = { editorText = it },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            label = { Text("res://$selectedFile") },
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
                    } else {
                        "res://main.tscn"
                    }
                    runCatching {
                        ProjectWorkspace.writeTextFile(context, selectedFile, editorText)
                    }.onSuccess {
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

private fun queryDisplayName(context: android.content.Context, uri: Uri): String {
    var name: String? = null
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = cursor.getString(idx)
            }
        }
    }
    return name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported_model.glb"
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun ModelViewerTab(onShowMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mcpState by McpState.state.collectAsStateWithLifecycle()
    val sculptGlUrl = "https://stephaneginier.com/sculptgl/"

    var mode by rememberSaveable { mutableStateOf("local") }
    var modelFiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedModel by remember { mutableStateOf<String?>(null) }
    var currentMesh by remember { mutableStateOf<GlbMeshData>(GlbParser.defaultCube()) }
    var meshError by remember { mutableStateOf<String?>(null) }

    var loadProgress by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewKey by remember { mutableIntStateOf(0) }
    var rendererCrashed by remember { mutableStateOf(false) }

    fun refreshModelList() {
        modelFiles = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("glb", "obj"))
        if (selectedModel != null && selectedModel !in modelFiles) {
            selectedModel = null
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val rawName = queryDisplayName(context, uri)
                    val ext = rawName.substringAfterLast('.', "").lowercase()
                    val safeName = if (ext in setOf("glb", "obj")) rawName else "$rawName.glb"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Unable to read selected file")
                    val imported = ProjectWorkspace.importFromBytes(context, safeName, bytes)
                    // Verify it parses cleanly
                    GlbParser.parseFile(imported)
                    imported.relativeTo(ProjectWorkspace.projectDir(context)).path.replace('\\', '/')
                }
            }
            result.onSuccess { rel ->
                McpState.notifyWorkspaceChanged()
                refreshModelList()
                mode = "local"
                selectedModel = rel
                TerminalLogBuffer.append("[Viewer] Imported phone model res://$rel")
                onShowMessage("Imported res://$rel")
            }.onFailure { err ->
                meshError = "Import failed: ${err.message}"
                onShowMessage("Import failed: ${err.message}")
            }
        }
    }

    LaunchedEffect(mcpState.workspaceVersion) {
        refreshModelList()
    }

    LaunchedEffect(mcpState.requestedPreviewModel) {
        val req = mcpState.requestedPreviewModel ?: return@LaunchedEffect
        refreshModelList()
        mode = "local"
        selectedModel = ProjectWorkspace.normalizeRelativePath(req)
        McpState.update { it.copy(requestedPreviewModel = null) }
    }

    LaunchedEffect(selectedModel, mcpState.workspaceVersion) {
        val rel = selectedModel
        if (rel == null) {
            meshError = null
            currentMesh = GlbParser.defaultCube()
            return@LaunchedEffect
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val file = ProjectWorkspace.resolveSafePath(context, rel)
                GlbParser.parseFile(file)
            }
        }
        result.onSuccess {
            meshError = null
            currentMesh = it
        }.onFailure {
            meshError = "Failed to parse $rel: ${it.message}"
            TerminalLogBuffer.append("[Viewer] Model parse failed for $rel: ${it.message}")
            currentMesh = GlbParser.defaultCube()
        }
    }

    DisposableEffect(mode, webViewKey) {
        onDispose {
            if (mode == "sculptgl") {
                webViewRef?.apply {
                    stopLoading()
                    destroy()
                }
                webViewRef = null
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = mode == "local",
                onClick = { mode = "local" },
                label = { Text("Local 3D") }
            )
            FilterChip(
                selected = mode == "sculptgl",
                onClick = {
                    errorMessage = null
                    mode = "sculptgl"
                },
                label = { Text("SculptGL") }
            )
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = {
                openDocumentLauncher.launch(arrayOf("*/*"))
            }) {
                Icon(Icons.Default.FolderOpen, contentDescription = "Open GLB/OBJ from phone")
            }
            if (mode == "local" && selectedModel != null) {
                IconButton(onClick = {
                    val toDelete = selectedModel ?: return@IconButton
                    runCatching {
                        ProjectWorkspace.deleteFile(context, toDelete)
                    }.onSuccess {
                        selectedModel = null
                        McpState.notifyWorkspaceChanged()
                        refreshModelList()
                        onShowMessage("Deleted res://$toDelete")
                    }
                }) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete model")
                }
            }
            IconButton(onClick = {
                refreshModelList()
                if (mode == "sculptgl") {
                    errorMessage = null
                    loadProgress = 10
                    if (rendererCrashed) {
                        webViewKey++
                    } else {
                        webViewRef?.loadUrl(sculptGlUrl)
                    }
                } else {
                    val cur = selectedModel
                    selectedModel = null
                    selectedModel = cur
                }
            }) {
                Icon(Icons.Default.Refresh, contentDescription = "Reload viewer")
            }
        }

        if (mode == "local") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = selectedModel == null,
                    onClick = { selectedModel = null },
                    label = { Text("Starter Cube") }
                )
                modelFiles.forEach { mdl ->
                    FilterChip(
                        selected = selectedModel == mdl,
                        onClick = { selectedModel = mdl },
                        label = { Text(mdl.substringAfterLast('/')) }
                    )
                }
            }

            meshError?.let { err ->
                Text(
                    text = err,
                    color = Color(0xFFFF6B6B),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }

            GlbPreviewPane(
                mesh = currentMesh,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        } else {
            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                key(webViewKey) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                                setBackgroundColor(android.graphics.Color.parseColor("#0F1117"))
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.setSupportZoom(false)
                                settings.builtInZoomControls = false
                                settings.displayZoomControls = false
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                settings.cacheMode = WebSettings.LOAD_DEFAULT

                                setOnTouchListener { v, event ->
                                    when (event.actionMasked) {
                                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                                            v.parent?.requestDisallowInterceptTouchEvent(true)
                                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                                            v.parent?.requestDisallowInterceptTouchEvent(false)
                                    }
                                    false
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        loadProgress = 15
                                        TerminalLogBuffer.append("[Viewer] Loading $url")
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        loadProgress = 100
                                        TerminalLogBuffer.append("[Viewer] Loaded $url")
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            val desc = error?.description?.toString() ?: "Load error"
                                            errorMessage = "Could not load SculptGL: $desc"
                                            loadProgress = 0
                                            TerminalLogBuffer.append("[Viewer] Error: $desc")
                                        }
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        errorResponse: WebResourceResponse?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            val code = errorResponse?.statusCode ?: 0
                                            errorMessage = "SculptGL HTTP $code"
                                            loadProgress = 0
                                            TerminalLogBuffer.append("[Viewer] HTTP $code on ${request.url}")
                                        }
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?
                                    ): Boolean {
                                        rendererCrashed = true
                                        errorMessage = "WebView renderer crashed — tap Retry"
                                        TerminalLogBuffer.append("[Viewer] Renderer process gone")
                                        return true
                                    }
                                }

                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                    }

                                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                        consoleMessage?.let {
                                            if (it.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                                TerminalLogBuffer.append("[Viewer JS] ${it.message()}")
                                            }
                                        }
                                        return true
                                    }
                                }

                                webViewRef = this
                                rendererCrashed = false
                                onResume()
                                resumeTimers()
                                post { loadUrl(sculptGlUrl) }
                            }
                        }
                    )
                }

                errorMessage?.let { msg ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xEE0F1117))
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "SculptGL unavailable",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    errorMessage = null
                                    if (rendererCrashed) {
                                        webViewKey++
                                    } else {
                                        webViewRef?.loadUrl(sculptGlUrl)
                                    }
                                }) {
                                    Text("Retry")
                                }
                                OutlinedButton(onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sculptGlUrl)))
                                    }
                                }) {
                                    Text("Browser")
                                }
                            }
                            OutlinedButton(onClick = {
                                errorMessage = null
                                mode = "local"
                            }) {
                                Text("Back to GLB Preview")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveTerminalTab(
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val logs by TerminalLogBuffer.lines.collectAsStateWithLifecycle()
    val state by McpState.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    var autoScroll by rememberSaveable { mutableStateOf(true) }

    LaunchedEffect(logs.size, autoScroll) {
        if (autoScroll && logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = autoScroll,
                onClick = { autoScroll = !autoScroll },
                label = { Text("Auto-scroll") }
            )
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = { onRunScene(state.activeScene) }) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Run scene")
            }
            IconButton(onClick = {
                clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                onShowMessage("Copied ${logs.size} log lines")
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

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0D12), MaterialTheme.shapes.medium)
                .padding(10.dp)
        ) {
            if (logs.isEmpty()) {
                Text(
                    text = "Waiting for Godot / MCP logcat output...",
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
                    items(logs) { line ->
                        val color = when {
                            line.contains("ERROR", ignoreCase = true) ||
                                line.contains(" E/", ignoreCase = false) ||
                                line.contains("AndroidRuntime", ignoreCase = true) -> Color(0xFFFF6B6B)
                            line.contains("WARN", ignoreCase = true) -> Color(0xFFFFC857)
                            line.contains("[MCP]") -> Color(0xFF57A5FF)
                            line.contains("[Runner]") || line.contains("[Viewer") || line.contains("Godot", ignoreCase = true) -> Color(0xFF7CE0C3)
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
