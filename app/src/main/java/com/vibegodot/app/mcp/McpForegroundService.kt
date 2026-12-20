package com.vibegodot.app.mcp

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vibegodot.app.GodotRunnerActivity
import com.vibegodot.app.MainActivity
import com.vibegodot.app.R
import com.vibegodot.app.core.FeedbackQueue
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class McpForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var mcpServer: McpHttpServer? = null
    private var isReceiverRegistered = false

    private val runnerEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_GODOT_EVENT -> {
                    val event = intent.getStringExtra(EXTRA_EVENT_TYPE) ?: return
                    val scene = intent.getStringExtra(GodotRunnerActivity.EXTRA_SCENE_PATH) ?: ProjectWorkspace.resolveMainScene(this@McpForegroundService)
                    when (event) {
                        EVENT_MAIN_LOOP_STARTED -> {
                            McpState.update { it.copy(isGodotRunning = true, activeScene = scene) }
                            TerminalLogBuffer.append("[Runner] Main loop started: $scene")
                            postCompletionNotification("Godot Ready", "Scene running: $scene (tap for logs)")
                        }
                        EVENT_RUNNER_STOPPED -> {
                            McpState.update { it.copy(isGodotRunning = false) }
                            TerminalLogBuffer.append("[Runner] Session ended: $scene")
                            postCompletionNotification("Godot Run Finished", "Finished $scene — tap to view Terminal logs")
                        }
                        EVENT_FEEDBACK_CAPTURED -> {
                            val fbId = intent.getStringExtra(EXTRA_FEEDBACK_ID).orEmpty()
                            val note = intent.getStringExtra(EXTRA_FEEDBACK_NOTE).orEmpty()
                            val pending = FeedbackQueue.pendingCount(this@McpForegroundService)
                            McpState.update {
                                it.copy(
                                    pendingFeedbackCount = pending,
                                    lastFeedbackId = fbId.ifBlank { it.lastFeedbackId }
                                )
                            }
                            val summary = if (note.isNotBlank()) "\"${note.take(60)}\"" else "no note"
                            TerminalLogBuffer.append("[Feedback] Captured $fbId ($summary) — $pending pending for agent")
                            postFeedbackNotification(fbId, note)
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerRunnerReceiver()
        TerminalLogBuffer.startLogcatStream()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVER -> {
                stopServerInternal()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TRIGGER_RUN -> {
                val scene = intent.getStringExtra(GodotRunnerActivity.EXTRA_SCENE_PATH)
                    ?.takeIf { it.isNotBlank() }
                    ?: ProjectWorkspace.resolveMainScene(this)
                launchGodotRunner(scene)
                return START_STICKY
            }

            ACTION_SET_WAKELOCK -> {
                val enabled = intent.getBooleanExtra(EXTRA_WAKELOCK_ENABLED, true)
                McpState.update { it.copy(wakeLockEnabled = enabled) }
                if (McpState.state.value.isServerRunning) {
                    applyWakeLock(enabled)
                    updateOngoingNotification()
                }
                return START_STICKY
            }

            else -> {
                val wakeEnabled = intent?.getBooleanExtra(EXTRA_WAKELOCK_ENABLED, McpState.state.value.wakeLockEnabled)
                    ?: McpState.state.value.wakeLockEnabled
                McpState.update { it.copy(wakeLockEnabled = wakeEnabled) }
                startForegroundWithNotification()
                startServerInternal(wakeEnabled)
                return START_STICKY
            }
        }
    }

    private fun startForegroundWithNotification() {
        val notification = buildOngoingNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID_ONGOING,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID_ONGOING, notification)
        }
    }

    private fun startServerInternal(wakeEnabled: Boolean) {
        if (mcpServer?.isRunning == true) {
            applyWakeLock(wakeEnabled)
            return
        }
        serviceScope.launch {
            try {
                val server = McpHttpServer(
                    context = applicationContext,
                    host = McpState.DEFAULT_HOST,
                    port = McpState.DEFAULT_PORT,
                    onRunScene = { scene -> launchGodotRunner(scene) },
                    onStopScene = { stopGodotRunner() },
                    onRequestViewportCapture = { requestViewportCapture() }
                )
                server.start()
                mcpServer = server
                applyWakeLock(wakeEnabled)
                McpState.update {
                    it.copy(
                        isServerRunning = true,
                        statusText = "Active at http://${McpState.DEFAULT_HOST}:${McpState.DEFAULT_PORT}/mcp"
                    )
                }
                updateOngoingNotification()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start MCP server", e)
                TerminalLogBuffer.append("[MCP] Failed to start: ${e.message ?: e.javaClass.simpleName}")
                McpState.update {
                    it.copy(
                        isServerRunning = false,
                        statusText = "Error: ${e.message ?: "bind failed"}"
                    )
                }
                stopSelf()
            }
        }
    }

    private fun stopServerInternal() {
        mcpServer?.stop()
        mcpServer = null
        releaseWakeLock()
        McpState.update {
            it.copy(
                isServerRunning = false,
                statusText = "Stopped"
            )
        }
    }

    private fun launchGodotRunner(scenePath: String) {
        val intent = GodotRunnerActivity.createLaunchIntent(this, scenePath)
        startActivity(intent)
        postCompletionNotification("Launching Godot", "Starting $scenePath in :godot_runner")
    }

    private fun stopGodotRunner() {
        runCatching {
            startActivity(GodotRunnerActivity.createForceQuitIntent(this))
        }
        McpState.update { it.copy(isGodotRunning = false) }
        TerminalLogBuffer.append("[MCP] Requested :godot_runner stop")
    }

    private fun requestViewportCapture() {
        val captureIntent = Intent(GodotRunnerActivity.ACTION_CAPTURE_VIEWPORT).apply {
            setPackage(packageName)
        }
        sendBroadcast(captureIntent)
    }

    private fun applyWakeLock(enabled: Boolean) {
        if (enabled) {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:McpWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
                TerminalLogBuffer.append("[MCP] PARTIAL_WAKE_LOCK acquired")
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                TerminalLogBuffer.append("[MCP] PARTIAL_WAKE_LOCK released")
            }
        }
        wakeLock = null
    }

    private fun updateOngoingNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID_ONGOING, buildOngoingNotification())
    }

    private fun buildOngoingNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_MCP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerRunIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, McpForegroundService::class.java).apply {
                action = ACTION_TRIGGER_RUN
                putExtra(GodotRunnerActivity.EXTRA_SCENE_PATH, McpState.state.value.activeScene)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, McpForegroundService::class.java).apply {
                action = ACTION_STOP_SERVER
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val wakeLabel = if (McpState.state.value.wakeLockEnabled) "WakeLock ON" else "WakeLock OFF"
        return NotificationCompat.Builder(this, CHANNEL_ID_SERVER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("VibeGodot MCP Active")
            .setContentText("${McpState.DEFAULT_HOST}:${McpState.DEFAULT_PORT}/mcp • $wakeLabel")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Trigger Run", triggerRunIntent)
            .addAction(0, "Stop Server", stopIntent)
            .build()
    }

    private fun postCompletionNotification(title: String, message: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val terminalIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID_COMPLETION,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_TERMINAL)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID_RUN_EVENTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(terminalIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        manager.notify(NOTIFICATION_ID_COMPLETION, notification)
    }

    private fun postFeedbackNotification(fbId: String, note: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val mcpIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID_FEEDBACK,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_MCP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (note.isNotBlank()) note.take(90) else "Captured $fbId — ready via get_latest_feedback()"
        val notification = NotificationCompat.Builder(this, CHANNEL_ID_RUN_EVENTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Feedback Ready for Agent")
            .setContentText(body)
            .setContentIntent(mcpIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        manager.notify(NOTIFICATION_ID_FEEDBACK, notification)
    }

    private fun registerRunnerReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter(ACTION_GODOT_EVENT)
        ContextCompat.registerReceiver(
            this,
            runnerEventReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isReceiverRegistered = true
    }

    override fun onDestroy() {
        if (isReceiverRegistered) {
            unregisterReceiver(runnerEventReceiver)
            isReceiverRegistered = false
        }
        stopServerInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "VibeGodot"

        const val CHANNEL_ID_SERVER = "vibegodot_mcp_server"
        const val CHANNEL_ID_RUN_EVENTS = "vibegodot_run_events"

        const val NOTIFICATION_ID_ONGOING = 1001
        const val NOTIFICATION_ID_COMPLETION = 1002
        const val NOTIFICATION_ID_FEEDBACK = 1003

        const val ACTION_START_SERVER = "com.vibegodot.app.ACTION_START_SERVER"
        const val ACTION_STOP_SERVER = "com.vibegodot.app.ACTION_STOP_SERVER"
        const val ACTION_TRIGGER_RUN = "com.vibegodot.app.ACTION_TRIGGER_RUN"
        const val ACTION_SET_WAKELOCK = "com.vibegodot.app.ACTION_SET_WAKELOCK"
        const val ACTION_GODOT_EVENT = "com.vibegodot.app.ACTION_GODOT_EVENT"

        const val EXTRA_WAKELOCK_ENABLED = "extra_wakelock_enabled"
        const val EXTRA_EVENT_TYPE = "extra_event_type"
        const val EXTRA_FEEDBACK_ID = "extra_feedback_id"
        const val EXTRA_FEEDBACK_NOTE = "extra_feedback_note"
        const val EVENT_MAIN_LOOP_STARTED = "main_loop_started"
        const val EVENT_RUNNER_STOPPED = "runner_stopped"
        const val EVENT_FEEDBACK_CAPTURED = "feedback_captured"

        fun start(context: Context, wakeLockEnabled: Boolean) {
            val intent = Intent(context, McpForegroundService::class.java).apply {
                action = ACTION_START_SERVER
                putExtra(EXTRA_WAKELOCK_ENABLED, wakeLockEnabled)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, McpForegroundService::class.java).apply {
                action = ACTION_STOP_SERVER
            }
            context.startService(intent)
        }

        fun triggerRun(context: Context, scenePath: String) {
            val intent = Intent(context, McpForegroundService::class.java).apply {
                action = ACTION_TRIGGER_RUN
                putExtra(GodotRunnerActivity.EXTRA_SCENE_PATH, scenePath)
            }
            context.startService(intent)
        }

        fun setWakeLock(context: Context, enabled: Boolean) {
            val intent = Intent(context, McpForegroundService::class.java).apply {
                action = ACTION_SET_WAKELOCK
                putExtra(EXTRA_WAKELOCK_ENABLED, enabled)
            }
            context.startService(intent)
        }
    }
}
