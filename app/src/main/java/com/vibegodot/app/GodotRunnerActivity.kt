package com.vibegodot.app

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.vibegodot.app.core.FeedbackQueue
import com.vibegodot.app.core.ProjectManager
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.mcp.McpForegroundService
import org.godotengine.godot.GodotActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs

/**
 * Runs inside isolated process `:godot_runner` so Godot native lifecycles, restarts,
 * and crashes never disrupt the VibeGodot MCP foreground service or Compose UI.
 *
 * Includes a compact draggable native Android overlay HUD (Capture feedback + live FPS toggle
 * + collapse nub). Because PixelCopy reads directly from Godot's SurfaceView, the overlay
 * never appears inside captured screenshots.
 */
class GodotRunnerActivity : GodotActivity() {

    private var scenePath: String = DEFAULT_SCENE
    private var captureReceiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayContainer: LinearLayout? = null
    private var statsLabel: TextView? = null
    private var expandedRow: LinearLayout? = null
    private var collapseBtn: TextView? = null
    private var hudExpanded = false
    private var hudStatsEnabled = false
    private var hudDestroyed = false

    private val statsPoller = object : Runnable {
        override fun run() {
            if (hudDestroyed || !hudStatsEnabled) return
            Thread {
                val stats = queryVibeBridgeStats()
                if (!hudDestroyed && hudStatsEnabled) {
                    mainHandler.post {
                        val tv = statsLabel ?: return@post
                        if (stats != null && stats.optBoolean("ok", false)) {
                            val fps = stats.optInt("fps", 0)
                            val dc = stats.optInt("draw_calls", 0)
                            val tris = stats.optInt("primitives", 0)
                            val vram = stats.optDouble("video_mem_mb", 0.0)
                            val trisLabel = if (tris >= 1000) "${"%.1f".format(tris / 1000.0)}k" else "$tris"
                            tv.text = "${fps}fps • ${dc}dc • ${trisLabel}p • ${"%.1f".format(vram)}MB"
                        } else {
                            tv.text = "HUD: waiting..."
                        }
                    }
                    mainHandler.postDelayed(this, 1000L)
                }
            }.start()
        }
    }

    private val captureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CAPTURE_VIEWPORT) {
                captureCurrentViewport(userFeedback = false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ProjectWorkspace.ensureSeeded(this)
        scenePath = intent?.getStringExtra(EXTRA_SCENE_PATH)
            ?.takeIf { it.isNotBlank() }
            ?: ProjectWorkspace.resolveMainScene(this)
        super.onCreate(savedInstanceState)
        registerCaptureReceiver()
        mainHandler.postDelayed({ attachOverlayHud() }, 350L)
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
            // Wait long enough for the first real scene frame instead of the splash screen
            mainHandler.postDelayed({ captureCurrentViewport(userFeedback = false) }, 1200L)
        }
    }

    override fun onNewIntent(newIntent: Intent) {
        scenePath = newIntent.getStringExtra(EXTRA_SCENE_PATH)
            ?.takeIf { it.isNotBlank() }
            ?: ProjectWorkspace.resolveMainScene(this)
        super.onNewIntent(newIntent)
    }

    override fun onDestroy() {
        hudDestroyed = true
        hudStatsEnabled = false
        mainHandler.removeCallbacks(statsPoller)
        if (captureReceiverRegistered) {
            runCatching { unregisterReceiver(captureReceiver) }
            captureReceiverRegistered = false
        }
        notifyService(McpForegroundService.EVENT_RUNNER_STOPPED)
        super.onDestroy()
    }

    private fun attachOverlayHud() {
        if (overlayContainer != null || isFinishing || isDestroyed) return
        val decor = window?.decorView as? ViewGroup ?: return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0.84f
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 15, 19, 28))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(120, 96, 165, 250))
            }
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val captureBtn = makePillButton("CAP", Color.rgb(56, 189, 248)).apply {
            contentDescription = "Capture frame for AI feedback"
            setOnClickListener { captureCurrentViewport(userFeedback = true) }
        }

        val fpsBtn = makePillButton("FPS", Color.rgb(148, 163, 184)).apply {
            contentDescription = "Toggle live FPS HUD"
            setOnClickListener {
                hudStatsEnabled = !hudStatsEnabled
                setTextColor(if (hudStatsEnabled) Color.rgb(74, 222, 128) else Color.rgb(148, 163, 184))
                statsLabel?.visibility = if (hudStatsEnabled) View.VISIBLE else View.GONE
                mainHandler.removeCallbacks(statsPoller)
                if (hudStatsEnabled) {
                    statsLabel?.text = "HUD: loading..."
                    mainHandler.post(statsPoller)
                }
            }
        }

        val toggleBtn = makePillButton("–", Color.rgb(203, 213, 225)).apply {
            contentDescription = "Collapse or expand overlay"
            setOnClickListener {
                hudExpanded = !hudExpanded
                expandedRow?.visibility = if (hudExpanded) View.VISIBLE else View.GONE
                if (!hudExpanded) {
                    statsLabel?.visibility = View.GONE
                } else if (hudStatsEnabled) {
                    statsLabel?.visibility = View.VISIBLE
                }
                text = if (hudExpanded) "–" else "+"
            }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(captureBtn)
            addView(fpsBtn)
        }
        expandedRow = row
        hudExpanded = true

        bar.addView(row)
        bar.addView(toggleBtn)

        val label = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.rgb(226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        statsLabel = label

        container.addView(bar)
        container.addView(label)

        // Make the pill draggable anywhere on screen without hijacking quick taps
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false
        val dragListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = container.x
                    startY = container.y
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dragging || abs(dx) > dp(10) || abs(dy) > dp(10)) {
                        dragging = true
                        container.x = (startX + dx).coerceIn(0f, (decor.width - container.width).coerceAtLeast(0).toFloat())
                        container.y = (startY + dy).coerceIn(0f, (decor.height - container.height).coerceAtLeast(0).toFloat())
                        true
                    } else false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging
                else -> false
            }
        }
        container.setOnTouchListener(dragListener)

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = dp(18)
            marginEnd = dp(14)
        }
        decor.addView(container, lp)
        overlayContainer = container
    }

    private fun makePillButton(label: String, textColor: Int): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        isClickable = true
        isFocusable = true
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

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

    private fun notifyService(eventType: String, extraFeedbackId: String? = null, extraNote: String? = null) {
        val intent = Intent(McpForegroundService.ACTION_GODOT_EVENT).apply {
            setPackage(packageName)
            putExtra(McpForegroundService.EXTRA_EVENT_TYPE, eventType)
            putExtra(EXTRA_SCENE_PATH, scenePath)
            if (extraFeedbackId != null) putExtra(McpForegroundService.EXTRA_FEEDBACK_ID, extraFeedbackId)
            if (extraNote != null) putExtra(McpForegroundService.EXTRA_FEEDBACK_NOTE, extraNote)
        }
        sendBroadcast(intent)
    }

    private fun captureCurrentViewport(userFeedback: Boolean) {
        if (isFinishing || isDestroyed) return
        val root = godotFragment?.view ?: window?.decorView ?: return
        val surfaceView = findSurfaceView(root)
        val surface = surfaceView?.holder?.surface
        if (surfaceView == null || surface == null || !surface.isValid || surfaceView.width <= 0 || surfaceView.height <= 0) {
            Log.w(TAG, "Viewport capture skipped: SurfaceView not valid/ready")
            if (userFeedback) {
                Toast.makeText(this, "Viewport not ready yet", Toast.LENGTH_SHORT).show()
            }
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
                        if (userFeedback) {
                            handleUserFeedbackCapture(bitmap)
                        } else {
                            saveBitmapAtomic(bitmap)
                        }
                    } else {
                        Log.w(TAG, "PixelCopy failed with code=$copyResult")
                        bitmap.recycle()
                        if (userFeedback) {
                            Toast.makeText(this, "Capture failed ($copyResult)", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                mainHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "PixelCopy exception", e)
            bitmap.recycle()
            if (userFeedback) {
                Toast.makeText(this, "Capture error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleUserFeedbackCapture(bitmap: Bitmap) {
        Thread {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
            val pngBytes = out.toByteArray()
            bitmap.recycle()

            // Also keep latest mcp_viewport.png synced
            runCatching {
                val target = ProjectWorkspace.viewportFile(this)
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeBytes(pngBytes)
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                ProjectWorkspace.saveCaptureHistory(this, pngBytes)
            }

            val stats = queryVibeBridgeStats()
            val camera = stats?.optJSONObject("camera")

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val input = EditText(this).apply {
                    hint = "Describe glitch or improvement (optional)..."
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    maxLines = 4
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                }
                AlertDialog.Builder(this)
                    .setTitle("Send Capture to Agent")
                    .setMessage("Captured clean viewport frame (${pngBytes.size / 1024} KB). Add an optional note for the MCP agent:")
                    .setView(input)
                    .setPositiveButton("Send to Agent") { _, _ ->
                        val note = input.text?.toString().orEmpty()
                        persistFeedback(pngBytes, note, stats, camera, notifyAgent = true)
                    }
                    .setNeutralButton("Save Only") { _, _ ->
                        persistFeedback(pngBytes, input.text?.toString().orEmpty(), stats, camera, notifyAgent = false)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }.start()
    }

    private fun persistFeedback(
        pngBytes: ByteArray,
        note: String,
        stats: JSONObject?,
        camera: JSONObject?,
        notifyAgent: Boolean
    ) {
        Thread {
            runCatching {
                val cleanStats = stats?.let { JSONObject(it.toString()).apply { remove("camera") } }
                val item = FeedbackQueue.enqueue(
                    context = this,
                    pngBytes = pngBytes,
                    projectSlug = ProjectManager.activeSlug(this),
                    scenePath = scenePath,
                    note = note,
                    runtimeStats = cleanStats,
                    camera = camera,
                    recentErrors = JSONArray()
                )
                if (notifyAgent) {
                    notifyService(McpForegroundService.EVENT_FEEDBACK_CAPTURED, item.id, item.note)
                }
                mainHandler.post {
                    val msg = if (notifyAgent) "Queued for agent (${item.id})" else "Saved capture (${item.id})"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                Log.e(TAG, "Failed saving feedback", err)
                mainHandler.post {
                    Toast.makeText(this, "Save failed: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun queryVibeBridgeStats(): JSONObject? = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", 8766), 500)
            socket.soTimeout = 700
            val out = socket.getOutputStream()
            out.write("{\"cmd\":\"stats\"}\n".toByteArray(Charsets.UTF_8))
            out.flush()
            val line = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readLine()
            if (line.isNullOrBlank()) null else JSONObject(line)
        }
    }.getOrNull()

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
                putExtra(EXTRA_SCENE_PATH, scenePath)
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
