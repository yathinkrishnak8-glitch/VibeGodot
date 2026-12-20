package com.vibegodot.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.AppScreenCapture
import com.vibegodot.app.core.FeedbackQueue
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpForegroundService
import com.vibegodot.app.mcp.McpState
import com.vibegodot.app.ui.LiveTerminalTab
import com.vibegodot.app.ui.McpControlTab
import com.vibegodot.app.ui.ModelViewerTab
import com.vibegodot.app.ui.ScriptEditorTab
import com.vibegodot.app.ui.VibeGodotTheme
import kotlinx.coroutines.launch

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
        McpState.update {
            it.copy(
                activeScene = ProjectWorkspace.resolveMainScene(this),
                pendingFeedbackCount = FeedbackQueue.pendingCount(this)
            )
        }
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

    override fun onResume() {
        super.onResume()
        AppScreenCapture.attach(this)
    }

    override fun onPause() {
        AppScreenCapture.detach(this)
        super.onPause()
    }

    private fun extractTabFromIntent(intent: Intent?): Int =
        intent?.getIntExtra(EXTRA_OPEN_TAB, TAB_MCP)?.coerceIn(TAB_MCP, TAB_TERMINAL) ?: TAB_MCP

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
        val resolved = scenePath.takeIf { it.isNotBlank() } ?: ProjectWorkspace.resolveMainScene(this)
        TerminalLogBuffer.append("[UI] Launching :godot_runner -> $resolved")
        McpState.update { it.copy(activeScene = resolved, isGodotRunning = true) }
        startActivity(GodotRunnerActivity.createLaunchIntent(this, resolved))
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
                MainActivity.TAB_VIEWER -> ModelViewerTab(
                    onRunScene = onRunScene,
                    onShowMessage = showToast
                )
                MainActivity.TAB_TERMINAL -> LiveTerminalTab(
                    onRunScene = onRunScene,
                    onShowMessage = showToast
                )
            }
        }
    }
}
