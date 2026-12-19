package com.vibegodot.app.core

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

/**
 * Captures screenshots of any visible screen inside MainActivity via PixelCopy,
 * compositing hardware SurfaceView layers (such as GlbGlSurfaceView) on top so AI
 * can inspect MCP, Editor, Viewer, and Terminal tabs without MediaProjection or root.
 */
object AppScreenCapture {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    fun attach(activity: Activity) {
        currentActivityRef = WeakReference(activity)
    }

    fun detach(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
            currentActivityRef = null
        }
    }

    fun hasActiveActivity(): Boolean {
        val act = currentActivityRef?.get() ?: return false
        return !act.isFinishing && !act.isDestroyed
    }

    suspend fun capturePngBytes(context: Context): ByteArray? {
        val activity = currentActivityRef?.get() ?: return null
        if (activity.isFinishing || activity.isDestroyed) return null
        val window = activity.window ?: return null
        val decor = window.decorView
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0) return null

        val baseBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val winOk = copyWindow(window, baseBitmap)
        if (!winOk) {
            baseBitmap.recycle()
            return null
        }

        // Composite any visible SurfaceView (e.g., GLES 3.0 model viewer) over its window rect
        val surfaces = withContext(Dispatchers.Main) {
            val found = ArrayList<SurfaceView>()
            collectSurfaceViews(decor, found)
            found.mapNotNull { sv ->
                if (!sv.isShown || sv.width <= 0 || sv.height <= 0 || !sv.holder.surface.isValid) {
                    null
                } else {
                    val loc = IntArray(2)
                    sv.getLocationInWindow(loc)
                    Triple(sv, loc[0], loc[1])
                }
            }
        }

        if (surfaces.isNotEmpty()) {
            val canvas = Canvas(baseBitmap)
            for ((sv, left, top) in surfaces) {
                val svBmp = Bitmap.createBitmap(sv.width, sv.height, Bitmap.Config.ARGB_8888)
                if (copySurfaceView(sv, svBmp)) {
                    canvas.drawBitmap(svBmp, left.toFloat(), top.toFloat(), null)
                }
                svBmp.recycle()
            }
        }

        return withContext(Dispatchers.IO) {
            try {
                val baos = ByteArrayOutputStream()
                baseBitmap.compress(Bitmap.CompressFormat.PNG, 90, baos)
                val bytes = baos.toByteArray()
                File(context.filesDir, "mcp_app_screen.png").writeBytes(bytes)
                ProjectWorkspace.saveCaptureHistory(context, bytes)
                bytes
            } finally {
                baseBitmap.recycle()
            }
        }
    }

    private suspend fun copyWindow(window: android.view.Window, target: Bitmap): Boolean =
        suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(window, target, { result ->
                    if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
                }, mainHandler)
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(false)
            }
        }

    private suspend fun copySurfaceView(surfaceView: SurfaceView, target: Bitmap): Boolean =
        suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(surfaceView, target, { result ->
                    if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
                }, mainHandler)
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(false)
            }
        }

    private fun collectSurfaceViews(view: View, out: MutableList<SurfaceView>) {
        if (view is SurfaceView) {
            out.add(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectSurfaceViews(view.getChildAt(i), out)
            }
        }
    }
}
