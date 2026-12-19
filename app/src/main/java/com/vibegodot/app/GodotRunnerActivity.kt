package com.vibegodot.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.mcp.McpForegroundService
import org.godotengine.godot.GodotActivity
import java.io.File

/**
 * Runs inside isolated process `:godot_runner` so Godot native lifecycles, restarts,
 * and crashes never disrupt the VibeGodot MCP foreground service or Compose UI.
 */
class GodotRunnerActivity : GodotActivity() {

    private var scenePath: String = DEFAULT_SCENE
    private var captureReceiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val captureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CAPTURE_VIEWPORT) {
                captureCurrentViewport()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        scenePath = intent?.getStringExtra(EXTRA_SCENE_PATH)?.ifBlank { DEFAULT_SCENE } ?: DEFAULT_SCENE
        ProjectWorkspace.ensureSeeded(this)
        super.onCreate(savedInstanceState)
        registerCaptureReceiver()
        Log.i(TAG, "GodotRunnerActivity created in :godot_runner for scene=$scenePath")
    }

    override fun getCommandLine(): List<String> {
        val pckFile = ProjectWorkspace.buildProjectPck(this)
        val args = mutableListOf(
            "--main-pack",
            pckFile.absolutePath
        )
        if (scenePath.isNotBlank()) {
            args.add(scenePath)
        }
        Log.i(TAG, "Godot command line: $args (${pckFile.length()} bytes)")
        return args
    }

    override fun onGodotMainLoopStarted() {
        super.onGodotMainLoopStarted()
        Log.i(TAG, "onGodotMainLoopStarted for $scenePath")
        notifyService(McpForegroundService.EVENT_MAIN_LOOP_STARTED)
        if (ProjectWorkspace.captureRequestFile(this).exists()) {
            mainHandler.postDelayed({ captureCurrentViewport() }, 600L)
        }
    }

    override fun onNewIntent(newIntent: Intent) {
        scenePath = newIntent.getStringExtra(EXTRA_SCENE_PATH)?.ifBlank { DEFAULT_SCENE } ?: DEFAULT_SCENE
        super.onNewIntent(newIntent)
    }

    override fun onDestroy() {
        if (captureReceiverRegistered) {
            runCatching { unregisterReceiver(captureReceiver) }
            captureReceiverRegistered = false
        }
        notifyService(McpForegroundService.EVENT_RUNNER_STOPPED)
        super.onDestroy()
    }

    private fun registerCaptureReceiver() {
        if (captureReceiverRegistered) return
        val filter = IntentFilter(ACTION_CAPTURE_VIEWPORT)
        ContextCompat.registerReceiver(
            this,
            captureReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        captureReceiverRegistered = true
    }

    private fun notifyService(eventType: String) {
        val intent = Intent(McpForegroundService.ACTION_GODOT_EVENT).apply {
            setPackage(packageName)
            putExtra(McpForegroundService.EXTRA_EVENT_TYPE, eventType)
            putExtra(EXTRA_SCENE_PATH, scenePath)
        }
        sendBroadcast(intent)
    }

    private fun captureCurrentViewport() {
        val root = godotFragment?.view ?: window?.decorView ?: return
        val surfaceView = findSurfaceView(root)
        if (surfaceView == null || surfaceView.width <= 0 || surfaceView.height <= 0) {
            Log.w(TAG, "Viewport capture skipped: SurfaceView not ready")
            return
        }

        val bitmap = Bitmap.createBitmap(
            surfaceView.width,
            surfaceView.height,
            Bitmap.Config.ARGB_8888
        )
        try {
            PixelCopy.request(
                surfaceView,
                bitmap,
                { copyResult ->
                    if (copyResult == PixelCopy.SUCCESS) {
                        saveBitmapAtomic(bitmap)
                    } else {
                        Log.w(TAG, "PixelCopy failed with code=$copyResult")
                        bitmap.recycle()
                    }
                },
                mainHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "PixelCopy exception", e)
            bitmap.recycle()
        }
    }

    private fun saveBitmapAtomic(bitmap: Bitmap) {
        Thread {
            try {
                val target = ProjectWorkspace.viewportFile(this)
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.outputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
                }
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                ProjectWorkspace.saveCaptureHistory(this, target.readBytes())
                ProjectWorkspace.captureRequestFile(this).delete()
                Log.i(TAG, "Saved viewport screenshot (${target.length()} bytes)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save viewport screenshot", e)
            } finally {
                bitmap.recycle()
            }
        }.start()
    }

    private fun findSurfaceView(view: View): SurfaceView? {
        if (view is SurfaceView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findSurfaceView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    companion object {
        private const val TAG = "VibeGodot"
        private const val DEFAULT_SCENE = "res://main.tscn"

        const val EXTRA_SCENE_PATH = "extra_scene_path"
        const val ACTION_CAPTURE_VIEWPORT = "com.vibegodot.app.ACTION_CAPTURE_VIEWPORT"

        fun createLaunchIntent(context: Context, scenePath: String): Intent {
            return Intent(context, GodotRunnerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_SCENE_PATH, scenePath.ifBlank { DEFAULT_SCENE })
                putExtra(EXTRA_NEW_LAUNCH, true)
            }
        }

        fun createForceQuitIntent(context: Context): Intent {
            return Intent(context, GodotRunnerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_FORCE_QUIT, true)
            }
        }
    }
}
