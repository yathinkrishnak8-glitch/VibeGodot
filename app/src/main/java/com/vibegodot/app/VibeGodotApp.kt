package com.vibegodot.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpForegroundService

class VibeGodotApp : Application() {

    override fun onCreate() {
        super.onCreate()
        if (isMainProcess()) {
            createNotificationChannels()
            ProjectWorkspace.ensureSeeded(this)
            TerminalLogBuffer.append("[VibeGodot] Workspace ready: ${ProjectWorkspace.projectDir(this).absolutePath}")
            TerminalLogBuffer.startLogcatStream()
        }
    }

    private fun isMainProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            packageName
        }
        return processName == packageName
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val mcpChannel = NotificationChannel(
            McpForegroundService.CHANNEL_ID_SERVER,
            getString(R.string.mcp_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.mcp_channel_desc)
            setShowBadge(false)
        }

        val runChannel = NotificationChannel(
            McpForegroundService.CHANNEL_ID_RUN_EVENTS,
            getString(R.string.run_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.run_channel_desc)
        }

        manager.createNotificationChannel(mcpChannel)
        manager.createNotificationChannel(runChannel)
    }
}
