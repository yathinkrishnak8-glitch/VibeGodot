package com.vibegodot.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var pendingTab by mutableIntStateOf(TAB_MCP)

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
        pendingTab = extractTabFromIntent(intent)

        setContent {
            VibeGodotTheme {
                VibeGodotShell(
                    selectedTab = pendingTab,
                    onSelectTab = { pendingTab = it },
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
        pendingTab = extractTabFromIntent(intent)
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
                MainActivity.TAB_VIEWER -> ModelViewerTab()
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
                Text("Exposed JSON-RPC 2.0 Tools", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                listOf(
                    "write_file(path, content)",
                    "write_gdscript(path, content)",
                    "upload_asset(path, base64)",
                    "run_scene(scene_path)",
                    "get_terminal_logs(lines)",
                    "capture_viewport()",
                    "list_project_files(dir)"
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
    val presets = remember { listOf("MapLoader.gd", "main.tscn", "level.json", "project.godot") }
    var selectedFile by remember { mutableStateOf("MapLoader.gd") }
    var editorText by remember { mutableStateOf("") }

    fun loadFile(path: String) {
        editorText = runCatching { ProjectWorkspace.readTextFile(context, path) }
            .getOrElse { "# New file: res://$path\n" }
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
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            presets.forEach { fileName ->
                FilterChip(
                    selected = selectedFile == fileName,
                    onClick = { selectedFile = fileName },
                    label = { Text(fileName) }
                )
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
                    runCatching {
                        ProjectWorkspace.writeTextFile(context, selectedFile, editorText)
                    }.onSuccess {
                        TerminalLogBuffer.append("[Editor] Saved & launching main.tscn")
                        onRunScene("res://main.tscn")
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ModelViewerTab() {
    var mode by remember { mutableStateOf("local") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val sculptGlUrl = "https://stephaneginier.com/sculptgl/"
    val offlinePreviewHtml = remember {
        """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width, initial-scale=1.0" />
          <style>
            body { margin:0; background:#0F1117; color:#E6EAF2; font-family:sans-serif; display:flex; flex-direction:column; height:100vh; }
            header { padding:10px 14px; background:#171B24; border-bottom:1px solid #333C50; font-size:14px; }
            canvas { flex:1; width:100%; display:block; }
            footer { padding:8px 14px; background:#171B24; font-size:12px; color:#ADB6C8; border-top:1px solid #333C50; }
          </style>
        </head>
        <body>
          <header>VibeGodot GLTF / Mesh Preview (Offline Ready)</header>
          <canvas id="c"></canvas>
          <footer>Drag to orbit wireframe preview • Switch to SculptGL for online sculpting</footer>
          <script>
            const c = document.getElementById('c');
            const ctx = c.getContext('2d');
            let rotY = 0.6, rotX = 0.4, dragging = false, lx = 0, ly = 0;
            function resize() { c.width = c.clientWidth * devicePixelRatio; c.height = c.clientHeight * devicePixelRatio; }
            window.addEventListener('resize', resize); resize();
            const verts = [[-1,-1,-1],[1,-1,-1],[1,1,-1],[-1,1,-1],[-1,-1,1],[1,-1,1],[1,1,1],[-1,1,1]];
            const edges = [[0,1],[1,2],[2,3],[3,0],[4,5],[5,6],[6,7],[7,4],[0,4],[1,5],[2,6],[3,7]];
            function proj(v) {
              let [x,y,z] = v;
              const cy = Math.cos(rotY), sy = Math.sin(rotY);
              const cx = Math.cos(rotX), sx = Math.sin(rotX);
              let x1 = x*cy - z*sy, z1 = x*sy + z*cy;
              let y1 = y*cx - z1*sx, z2 = y*sx + z1*cx + 4.2;
              const scale = Math.min(c.width, c.height) * 0.52 / z2;
              return [c.width/2 + x1*scale, c.height/2 + y1*scale];
            }
            function draw() {
              ctx.clearRect(0,0,c.width,c.height);
              ctx.strokeStyle = '#252C3B';
              ctx.lineWidth = 1;
              for (let i = -4; i <= 4; i++) {
                ctx.beginPath();
                ctx.moveTo(c.width/2 + i*45*devicePixelRatio, c.height*0.72);
                ctx.lineTo(c.width/2 + i*90*devicePixelRatio, c.height*0.92);
                ctx.stroke();
              }
              ctx.strokeStyle = '#7CE0C3';
              ctx.lineWidth = 2.5 * devicePixelRatio;
              edges.forEach(([a,b]) => {
                const p1 = proj(verts[a]), p2 = proj(verts[b]);
                ctx.beginPath(); ctx.moveTo(p1[0],p1[1]); ctx.lineTo(p2[0],p2[1]); ctx.stroke();
              });
              if (!dragging) rotY += 0.008;
              requestAnimationFrame(draw);
            }
            c.addEventListener('pointerdown', e => { dragging = true; lx = e.clientX; ly = e.clientY; });
            window.addEventListener('pointerup', () => dragging = false);
            window.addEventListener('pointermove', e => {
              if (!dragging) return;
              rotY += (e.clientX - lx) * 0.01;
              rotX += (e.clientY - ly) * 0.01;
              lx = e.clientX; ly = e.clientY;
            });
            draw();
          </script>
        </body>
        </html>
        """.trimIndent()
    }

    LaunchedEffect(mode, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (mode == "sculptgl") {
            wv.loadUrl(sculptGlUrl)
        } else {
            wv.loadDataWithBaseURL("https://localhost/", offlinePreviewHtml, "text/html", "UTF-8", null)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = mode == "local",
                onClick = { mode = "local" },
                label = { Text("GLTF Preview") }
            )
            FilterChip(
                selected = mode == "sculptgl",
                onClick = { mode = "sculptgl" },
                label = { Text("SculptGL (Web)") }
            )
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = { webViewRef?.reload() }) {
                Icon(Icons.Default.Refresh, contentDescription = "Reload viewer")
            }
        }

        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    webViewClient = WebViewClient()
                    webChromeClient = WebChromeClient()
                    webViewRef = this
                    loadDataWithBaseURL("https://localhost/", offlinePreviewHtml, "text/html", "UTF-8", null)
                }
            }
        )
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
    var autoScroll by remember { mutableStateOf(true) }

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
                            line.contains("[Runner]") || line.contains("Godot", ignoreCase = true) -> Color(0xFF7CE0C3)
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
