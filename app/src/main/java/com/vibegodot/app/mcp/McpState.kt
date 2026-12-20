package com.vibegodot.app.mcp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class McpUiState(
    val isServerRunning: Boolean = false,
    val host: String = "127.0.0.1",
    val port: Int = 8765,
    val wakeLockEnabled: Boolean = true,
    val statusText: String = "Stopped",
    val lastRequestSummary: String = "No MCP calls yet",
    val activeScene: String = "res://main.tscn",
    val isGodotRunning: Boolean = false,
    val requestCount: Int = 0,
    val workspaceVersion: Int = 0,
    val requestedPreviewModel: String? = null,
    val requestedTab: Int? = null,
    val pendingFeedbackCount: Int = 0,
    val lastFeedbackId: String? = null,
    val sculptVersion: Int = 0
)

object McpState {
    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 8765

    private val _state = MutableStateFlow(McpUiState())
    val state: StateFlow<McpUiState> = _state.asStateFlow()

    fun update(transform: (McpUiState) -> McpUiState) {
        _state.update(transform)
    }

    fun recordRequest(summary: String) {
        _state.update {
            it.copy(
                lastRequestSummary = summary,
                requestCount = it.requestCount + 1
            )
        }
    }

    fun notifyWorkspaceChanged() {
        _state.update { it.copy(workspaceVersion = it.workspaceVersion + 1) }
    }

    fun notifySculptChanged() {
        _state.update { it.copy(sculptVersion = it.sculptVersion + 1) }
    }

    fun requestModelPreview(resPath: String) {
        _state.update {
            it.copy(
                requestedPreviewModel = resPath,
                requestedTab = 2, // MainActivity.TAB_VIEWER
                workspaceVersion = it.workspaceVersion + 1
            )
        }
    }

    fun clearTabRequest() {
        _state.update { it.copy(requestedTab = null) }
    }
}
