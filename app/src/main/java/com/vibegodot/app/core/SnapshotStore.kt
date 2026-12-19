package com.vibegodot.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps rolling pre-write snapshots of overwritten text files per project
 * so users and AI can safely roll back broken edits.
 */
object SnapshotStore {
    private const val SNAPSHOTS_ROOT = "snapshots"
    private const val MAX_SNAPSHOTS_PER_PROJECT = 30
    private val TRACKED_EXTS = setOf("gd", "tscn", "tres", "json", "godot", "cfg")
    private val stampFmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    private fun projectSnapshotDir(context: Context): File {
        val slug = ProjectManager.activeSlug(context)
        return File(File(context.filesDir, SNAPSHOTS_ROOT), slug)
    }

    fun recordBeforeWrite(context: Context, relativePath: String, existingFile: File) {
        if (!existingFile.exists() || !existingFile.isFile) return
        val ext = existingFile.extension.lowercase()
        if (ext !in TRACKED_EXTS || existingFile.length() > 1_000_000L) return

        runCatching {
            val dir = projectSnapshotDir(context)
            dir.mkdirs()
            val id = synchronized(stampFmt) { stampFmt.format(Date()) }
            val meta = JSONObject()
                .put("id", id)
                .put("relativePath", relativePath)
                .put("timestamp", System.currentTimeMillis())
                .put("sizeBytes", existingFile.length())
            File(dir, "$id.bak").writeBytes(existingFile.readBytes())
            File(dir, "$id.meta.json").writeText(meta.toString(), Charsets.UTF_8)
            prune(dir)
        }
    }

    fun listSnapshots(context: Context): JSONArray {
        val dir = projectSnapshotDir(context)
        val arr = JSONArray()
        if (!dir.isDirectory) return arr
        dir.listFiles { f -> f.name.endsWith(".meta.json") }
            ?.sortedByDescending { it.name }
            ?.forEach { metaFile ->
                runCatching { arr.put(JSONObject(metaFile.readText(Charsets.UTF_8))) }
            }
        return arr
    }

    fun latestSnapshotId(context: Context, relativePath: String? = null): String? {
        val arr = listSnapshots(context)
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (relativePath == null || obj.optString("relativePath") == relativePath) {
                return obj.optString("id")
            }
        }
        return null
    }

    fun rollback(context: Context, snapshotId: String): String {
        val dir = projectSnapshotDir(context)
        val safeId = snapshotId.replace(Regex("[^a-zA-Z0-9_]"), "")
        val metaFile = File(dir, "$safeId.meta.json")
        val bakFile = File(dir, "$safeId.bak")
        require(metaFile.exists() && bakFile.exists()) { "Snapshot not found: $snapshotId" }

        val meta = JSONObject(metaFile.readText(Charsets.UTF_8))
        val rel = meta.getString("relativePath")
        val target = ProjectWorkspace.resolveSafePath(context, rel)
        target.parentFile?.mkdirs()
        target.writeBytes(bakFile.readBytes())
        return rel
    }

    private fun prune(dir: File) {
        val metas = dir.listFiles { f -> f.name.endsWith(".meta.json") }
            ?.sortedByDescending { it.name }
            ?: return
        if (metas.size <= MAX_SNAPSHOTS_PER_PROJECT) return
        metas.drop(MAX_SNAPSHOTS_PER_PROJECT).forEach { meta ->
            val id = meta.name.removeSuffix(".meta.json")
            meta.delete()
            File(dir, "$id.bak").delete()
        }
    }
}
