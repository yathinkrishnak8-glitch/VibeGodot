package com.vibegodot.app

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
 * Hosts an inset-safe, draggable overlay pill via `window.addContentView(...)` with:
 * - Always-visible `CAP` button (clean PixelCopy frame + VibeBridge v2 stats/camera/tree + note dialog)
 * - Toggleable `FPS` telemetry readout (FPS, draw calls, primitives, VRAM, frame ms, cam pos)
 * - Drag handle (`⋮⋮`) separated cleanly from button clicks so buttons never accidentally collapse/hide
 * - Safe clamping on rotation / configuration changes so the pill can never drift off-screen
 */
class GodotRunnerActivity : GodotActivity() {

    private var scenePath: String = DEFAULT_SCENE
    private var captureReceiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayContainer: LinearLayout? = null
    private var statsLabel: TextView? = null
    private var fpsBtn: TextView? = null
    private var hudStatsEnabled = false
    private var hudDestroyed = false
    private var safeTopPx = 0
    private var safeLeftPx = 0
    private var safeRightPx = 0
    private var safeBottomPx = 0

    private val statsPoller = object : Runnable {
        override fun run() {
            if (hudDestroyed || !hudStatsEnabled) return
            Thread {
                val stats = queryVibeBridge(JSONObject().put("cmd", "stats"))
                if (!hudDestroyed && hudStatsEnabled) {
                    mainHandler.post {
                        val tv = statsLabel ?: return@post
                        if (stats != null && stats.optBoolean("ok", false)) {
                            val fps = stats.optInt("fps", 0)
                            val dc = stats.optInt("draw_calls", 0)
                            val prims = stats.optInt("primitives", 0)
                            val pMs = stats.optDouble("frame_process_ms", 0.0)
                            val vram = stats.optDouble("video_mem_mb", 0.0)
                            val primLabel = if (prims >= 1000) "${"%.1f".format(prims / 1000.0)}k" else "$prims"
                            val cam = stats.optJSONObject("camera")?.optJSONArray("position")
                            val camStr = if (cam != null && cam.length() >= 3) {
                                "cam(${"%.1f".format(cam.optDouble(0))},${"%.1f".format(cam.optDouble(1))},${"%.1f".format(cam.optDouble(2))})"
                            } else "cam(n/a)"
                            tv.text = "${fps}fps • ${dc}dc • ${primLabel}p • ${"%.1f".format(pMs)}ms • ${"%.1f".format(vram)}MB\n$camStr • $scenePath"
                        } else {
                            tv.text = "Telemetry: waiting for VibeBridge..."
                        }
                    }
                    mainHandler.postDelayed(this, 900L)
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
        // Attach using addContentView so it sits reliably above GodotFragment & survives insets
        mainHandler.post { attachOverlayHud() }
        Log.i(TAG, "GodotRunnerActivity created in :godot_runner for scene=$scenePath")
    }

    override fun onResume() {
        super.onResume()
        mainHandler.post {
            if (overlayContainer == null) {
                attachOverlayHud()
            } else {
                overlayContainer?.visibility = View.VISIBLE
                overlayContainer?.bringToFront()
                clampOverlayIntoSafeBounds()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.postDelayed({
            overlayContainer?.bringToFront()
            clampOverlayIntoSafeBounds()
        }, 120L)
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
        mainHandler.post {
            overlayContainer?.bringToFront()
            clampOverlayIntoSafeBounds()
        }
        if (ProjectWorkspace.captureRequestFile(this).exists()) {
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
        val contentRoot = findViewById<ViewGroup>(android.R.id.content) ?: return

        safeTopPx = dp(12)
        safeLeftPx = dp(10)
        safeRightPx = dp(10)
        safeBottomPx = dp(10)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0.90f
            elevation = dp(24).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.argb(220, 13, 18, 28))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(170, 56, 189, 248))
            }
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dragHandle = TextView(this).apply {
            text = "⋮⋮"
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(6), dp(5), dp(6), dp(5))
            contentDescription = "Drag overlay"
        }

        // Always-visible primary Capture & Send button
        val captureBtn = TextView(this).apply {
            text = "CAPTURE"
            setTextColor(Color.rgb(10, 16, 24))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.rgb(56, 189, 248))
                cornerRadius = dp(11).toFloat()
            }
            contentDescription = "Capture frame and send to AI agent"
            isClickable = true
            isFocusable = true
            setOnClickListener { captureCurrentViewport(userFeedback = true) }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(6), 1)
        }

        val statsBtn = TextView(this).apply {
            text = "INFO"
            setTextColor(Color.rgb(203, 213, 225))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(180, 30, 41, 59))
                cornerRadius = dp(11).toFloat()
            }
            contentDescription = "Toggle live FPS, draw call, triangle, VRAM and camera telemetry"
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hudStatsEnabled = !hudStatsEnabled
                setTextColor(if (hudStatsEnabled) Color.rgb(74, 222, 128) else Color.rgb(203, 213, 225))
                statsLabel?.visibility = if (hudStatsEnabled) View.VISIBLE else View.GONE
                mainHandler.removeCallbacks(statsPoller)
                if (hudStatsEnabled) {
                    statsLabel?.text = "Telemetry: loading..."
                    mainHandler.post(statsPoller)
                }
                mainHandler.post { clampOverlayIntoSafeBounds() }
            }
        }
        fpsBtn = statsBtn

        bar.addView(dragHandle)
        bar.addView(captureBtn)
        bar.addView(spacer)
        bar.addView(statsBtn)

        val label = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.rgb(226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(6), dp(5), dp(6), dp(2))
        }
        statsLabel = label

        container.addView(bar)
        container.addView(label)

        // Dedicated drag listener ONLY on the ⋮⋮ handle so button taps never misfire
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = container.x
                    startY = container.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > dp(2) || abs(dy) > dp(2)) {
                        container.x = startX + dx
                        container.y = startY + dy
                        clampOverlayIntoSafeBounds()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    clampOverlayIntoSafeBounds()
                    true
                }
                else -> false
            }
        }

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = safeTopPx + dp(6)
            marginEnd = safeRightPx + dp(6)
        }

        window.addContentView(container, lp)
        container.bringToFront()
        overlayContainer = container

        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            safeTopPx = bars.top + dp(8)
            safeLeftPx = bars.left + dp(8)
            safeRightPx = bars.right + dp(8)
            safeBottomPx = bars.bottom + dp(8)
            val params = container.layoutParams as? FrameLayout.LayoutParams
            if (params != null && container.translationX == 0f && container.translationY == 0f) {
                params.topMargin = safeTopPx
                params.marginEnd = safeRightPx
                container.layoutParams = params
            }
            clampOverlayIntoSafeBounds()
            insets
        }
        ViewCompat.requestApplyInsets(contentRoot)
        Log.i(TAG, "Overlay HUD attached via addContentView (CAPTURE + INFO)")
    }

    private fun clampOverlayIntoSafeBounds() {
        val c = overlayContainer ?: return
        val parent = c.parent as? View ?: return
        if (parent.width <= 0 || parent.height <= 0 || c.width <= 0 || c.height <= 0) return
        val minX = safeLeftPx.toFloat()
        val minY = safeTopPx.toFloat()
        val maxX = (parent.width - c.width - safeRightPx).toFloat().coerceAtLeast(minX)
        val maxY = (parent.height - c.height - safeBottomPx).toFloat().coerceAtLeast(minY)
        c.x = c.x.coerceIn(minX, maxX)
        c.y = c.y.coerceIn(minY, maxY)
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

            runCatching {
                val target = ProjectWorkspace.viewportFile(this)
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeBytes(pngBytes)
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                ProjectWorkspace.saveCaptureHistory(this, pngBytes)
            }

            // Gather full live diagnostics for the MCP agent
            val stats = queryVibeBridge(JSONObject().put("cmd", "stats"))
            val tree = queryVibeBridge(JSONObject().put("cmd", "scene_tree"))
            val camera = stats?.optJSONObject("camera")

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val input = EditText(this).apply {
                    hint = "Describe glitch or improvement (optional)..."
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    maxLines = 4
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                }
                val statsLine = if (stats != null && stats.optBoolean("ok", false)) {
                    "\nStats: ${stats.optInt("fps")}fps • ${stats.optInt("draw_calls")}dc • ${stats.optInt("primitives")} prims • ${"%.1f".format(stats.optDouble("video_mem_mb", 0.0))} MB VRAM"
                } else ""
                AlertDialog.Builder(this)
                    .setTitle("Capture & Send to Agent")
                    .setMessage("Captured clean frame (${pngBytes.size / 1024} KB) + telemetry + scene tree.$statsLine")
                    .setView(input)
                    .setPositiveButton("Send to Agent") { _, _ ->
                        persistFeedback(pngBytes, input.text?.toString().orEmpty(), stats, camera, tree, notifyAgent = true)
                    }
                    .setNeutralButton("Save Only") { _, _ ->
                        persistFeedback(pngBytes, input.text?.toString().orEmpty(), stats, camera, tree, notifyAgent = false)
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
        tree: JSONObject?,
        notifyAgent: Boolean
    ) {
        Thread {
            runCatching {
                val cleanStats = stats?.let {
                    JSONObject(it.toString()).apply {
                        remove("camera")
                        if (tree != null && tree.optBoolean("ok", false)) {
                            put("scene_tree_summary", summarizeTree(tree.optJSONObject("tree"), 3))
                        }
                    }
                }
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
                    val msg = if (notifyAgent) "Sent to agent inbox (${item.id})" else "Saved (${item.id})"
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

    private fun summarizeTree(node: JSONObject?, maxDepth: Int, depth: Int = 0): JSONArray {
        val arr = JSONArray()
        if (node == null || depth > maxDepth) return arr
        val name = node.optString("name", "")
        val type = node.optString("type", "")
        arr.put("$name ($type)")
        if (depth < maxDepth) {
            val kids = node.optJSONArray("children")
            if (kids != null) {
                for (i in 0 until kids.length().coerceAtMost(24)) {
                    val child = kids.optJSONObject(i) ?: continue
                    val sub = summarizeTree(child, maxDepth, depth + 1)
                    for (j in 0 until sub.length()) {
                        if (arr.length() < 60) arr.put("  ".repeat(depth + 1) + sub.optString(j))
                    }
                }
            }
        }
        return arr
    }

    private fun queryVibeBridge(payload: JSONObject): JSONObject? = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", 8766), 500)
            socket.soTimeout = 700
            val out = socket.getOutputStream()
            out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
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
