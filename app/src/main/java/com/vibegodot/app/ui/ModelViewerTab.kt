package com.vibegodot.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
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
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpState
import com.vibegodot.app.viewer.GlbMeshData
import com.vibegodot.app.viewer.GlbParser
import com.vibegodot.app.viewer.GlbPreviewPane
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
fun ModelViewerTab(onShowMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mcpState by McpState.state.collectAsStateWithLifecycle()
    val sculptGlUrl = "https://stephaneginier.com/sculptgl/"

    var mode by rememberSaveable { mutableStateOf("local") }
    var useGles by rememberSaveable { mutableStateOf(true) }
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

    LaunchedEffect(mcpState.workspaceVersion) { refreshModelList() }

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
                webViewRef?.apply { stopLoading(); destroy() }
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
            FilterChip(selected = mode == "local", onClick = { mode = "local" }, label = { Text("Local 3D") })
            FilterChip(
                selected = mode == "sculptgl",
                onClick = { errorMessage = null; mode = "sculptgl" },
                label = { Text("SculptGL") }
            )
            if (mode == "local") {
                FilterChip(
                    selected = useGles,
                    onClick = { useGles = !useGles },
                    label = { Text(if (useGles) "GLES3" else "Canvas") }
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = { openDocumentLauncher.launch(arrayOf("*/*")) }) {
                Icon(Icons.Default.FolderOpen, contentDescription = "Open GLB/OBJ from phone")
            }
            if (mode == "local" && selectedModel != null) {
                IconButton(onClick = {
                    val toDelete = selectedModel ?: return@IconButton
                    runCatching { ProjectWorkspace.deleteFile(context, toDelete) }
                        .onSuccess {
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
                    if (rendererCrashed) webViewKey++ else webViewRef?.loadUrl(sculptGlUrl)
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
                FilterChip(selected = selectedModel == null, onClick = { selectedModel = null }, label = { Text("Starter Cube") })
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
                useGles = useGles,
                onGlesUnavailable = {
                    useGles = false
                    onShowMessage("GLES3 unavailable — switched to Canvas fallback")
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        } else {
            if (loadProgress in 1..99) {
                LinearProgressIndicator(progress = { loadProgress / 100f }, modifier = Modifier.fillMaxWidth())
            }
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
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
                                    override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                        if (request?.isForMainFrame == true) {
                                            val desc = error?.description?.toString() ?: "Load error"
                                            errorMessage = "Could not load SculptGL: $desc"
                                            loadProgress = 0
                                            TerminalLogBuffer.append("[Viewer] Error: $desc")
                                        }
                                    }
                                    override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                                        if (request?.isForMainFrame == true) {
                                            val code = errorResponse?.statusCode ?: 0
                                            errorMessage = "SculptGL HTTP $code"
                                            loadProgress = 0
                                        }
                                    }
                                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                                        rendererCrashed = true
                                        errorMessage = "WebView renderer crashed — tap Retry"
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
                            Text("SculptGL unavailable", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    errorMessage = null
                                    if (rendererCrashed) webViewKey++ else webViewRef?.loadUrl(sculptGlUrl)
                                }) { Text("Retry") }
                                OutlinedButton(onClick = {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sculptGlUrl))) }
                                }) { Text("Browser") }
                            }
                            OutlinedButton(onClick = { errorMessage = null; mode = "local" }) {
                                Text("Back to Local 3D")
                            }
                        }
                    }
                }
            }
        }
    }
}
