package com.vibegodot.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class FeedbackItem(
    val id: String,
    val timestampMs: Long,
    val projectSlug: String,
    val scenePath: String,
    val note: String,
    val status: String,
    val pngSizeBytes: Long,
    val runtimeStats: JSONObject?,
    val camera: JSONObject?,
    val recentErrors: JSONArray?
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("timestampMs", timestampMs)
        .put("projectSlug", projectSlug)
        .put("scenePath", scenePath)
        .put("note", note)
        .put("status", status)
        .put("pngSizeBytes", pngSizeBytes)
        .apply {
            if (runtimeStats != null) put("runtimeStats", runtimeStats)
            if (camera != null) put("camera", camera)
            if (recentErrors != null) put("recentErrors", recentErrors)
        }
}

/**
 * Atomic persistent queue of user-captured in-run screenshots + runtime telemetry + notes,
 * shared safely between `:godot_runner` and `com.vibegodot.app` via `filesDir/feedback_queue/`.
 */
object FeedbackQueue {
    private const val DIR_NAME = "feedback_queue"
    private const val MAX_ITEMS = 20
    const val STATUS_PENDING = "pending"
    const val STATUS_ACKED = "acked"

    fun queueDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    @Synchronized
    fun enqueue(
        context: Context,
        pngBytes: ByteArray,
        projectSlug: String,
        scenePath: String,
        note: String,
        runtimeStats: JSONObject? = null,
        camera: JSONObject? = null,
        recentErrors: JSONArray? = null
    ): FeedbackItem {
        val dir = queueDir(context)
        val ts = System.currentTimeMillis()
        val id = "fb_${ts}"
        val pngFile = File(dir, "$id.png")
        val pngTmp = File(dir, "$id.png.tmp")
        pngTmp.writeBytes(pngBytes)
        if (pngFile.exists()) pngFile.delete()
        if (!pngTmp.renameTo(pngFile)) {
            pngTmp.copyTo(pngFile, overwrite = true)
            pngTmp.delete()
        }

        val item = FeedbackItem(
            id = id,
            timestampMs = ts,
            projectSlug = projectSlug,
            scenePath = scenePath,
            note = note.trim(),
            status = STATUS_PENDING,
            pngSizeBytes = pngFile.length(),
            runtimeStats = runtimeStats,
            camera = camera,
            recentErrors = recentErrors
        )
        writeJsonAtomic(File(dir, "$id.json"), item.toJson())
        pruneOldest(dir)
        return item
    }

    @Synchronized
    fun list(context: Context, includeAcked: Boolean = false): List<FeedbackItem> {
        val dir = queueDir(context)
        val jsonFiles = dir.listFiles { f -> f.isFile && f.extension.lowercase() == "json" }
            ?.sortedByDescending { it.name }
            ?: return emptyList()
        val out = ArrayList<FeedbackItem>(jsonFiles.size)
        for (jf in jsonFiles) {
            val item = readItem(jf) ?: continue
            if (includeAcked || item.status != STATUS_ACKED) {
                out.add(item)
            }
        }
        return out
    }

    @Synchronized
    fun listJson(context: Context, includeAcked: Boolean = false): JSONArray {
        val arr = JSONArray()
        list(context, includeAcked).forEach { arr.put(it.toJson()) }
        return arr
    }

    @Synchronized
    fun getById(context: Context, id: String): Pair<FeedbackItem, ByteArray>? {
        val safeId = sanitizeId(id) ?: return null
        val dir = queueDir(context)
        val jf = File(dir, "$safeId.json")
        val pf = File(dir, "$safeId.png")
        if (!jf.isFile || !pf.isFile) return null
        val item = readItem(jf) ?: return null
        return item to pf.readBytes()
    }

    @Synchronized
    fun getLatest(context: Context, includeAcked: Boolean = false): Pair<FeedbackItem, ByteArray>? {
        val first = list(context, includeAcked).firstOrNull() ?: return null
        return getById(context, first.id)
    }

    @Synchronized
    fun ack(context: Context, id: String): Boolean {
        val safeId = sanitizeId(id) ?: return false
        val jf = File(queueDir(context), "$safeId.json")
        if (!jf.isFile) return false
        val obj = runCatching { JSONObject(jf.readText(Charsets.UTF_8)) }.getOrNull() ?: return false
        obj.put("status", STATUS_ACKED)
        writeJsonAtomic(jf, obj)
        return true
    }

    @Synchronized
    fun pendingCount(context: Context): Int = list(context, includeAcked = false).size

    @Synchronized
    fun deleteAll(context: Context) {
        val dir = queueDir(context)
        dir.listFiles()?.forEach { it.delete() }
    }

    fun readPngFile(context: Context, id: String): File? {
        val safeId = sanitizeId(id) ?: return null
        val f = File(queueDir(context), "$safeId.png")
        return if (f.isFile) f else null
    }

    private fun readItem(jsonFile: File): FeedbackItem? {
        return runCatching {
            val obj = JSONObject(jsonFile.readText(Charsets.UTF_8))
            val id = obj.optString("id", jsonFile.nameWithoutExtension)
            val pngFile = File(jsonFile.parentFile, "$id.png")
            FeedbackItem(
                id = id,
                timestampMs = obj.optLong("timestampMs", jsonFile.lastModified()),
                projectSlug = obj.optString("projectSlug", ""),
                scenePath = obj.optString("scenePath", ""),
                note = obj.optString("note", ""),
                status = obj.optString("status", STATUS_PENDING),
                pngSizeBytes = if (pngFile.isFile) pngFile.length() else obj.optLong("pngSizeBytes", 0L),
                runtimeStats = obj.optJSONObject("runtimeStats"),
                camera = obj.optJSONObject("camera"),
                recentErrors = obj.optJSONArray("recentErrors")
            )
        }.getOrNull()
    }

    private fun pruneOldest(dir: File) {
        val jsonFiles = dir.listFiles { f -> f.isFile && f.extension.lowercase() == "json" }
            ?.sortedByDescending { it.name }
            ?: return
        if (jsonFiles.size <= MAX_ITEMS) return
        jsonFiles.drop(MAX_ITEMS).forEach { jf ->
            val id = jf.nameWithoutExtension
            jf.delete()
            File(dir, "$id.png").delete()
        }
    }

    private fun writeJsonAtomic(target: File, obj: JSONObject) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(obj.toString(2) + "\n", Charsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun sanitizeId(raw: String): String? {
        val cleaned = raw.trim()
        if (cleaned.isEmpty() || !cleaned.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) return null
        return cleaned
    }
}
