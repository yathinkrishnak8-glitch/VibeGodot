package com.vibegodot.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AgentChatMessage(
    val id: String,
    val sender: String, // "user" | "agent"
    val timestampMs: Long,
    val text: String,
    val status: String, // "pending" | "read" | "applied" | "info"
    val scenePath: String = "",
    val mode: String = "",
    val assetPath: String = "",
    val hasImage: Boolean = false,
    val runtimeStats: JSONObject? = null,
    val camera: JSONObject? = null,
    val sceneTreeSummary: JSONObject? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("sender", sender)
        .put("timestampMs", timestampMs)
        .put("text", text)
        .put("status", status)
        .put("scenePath", scenePath)
        .put("mode", mode)
        .put("assetPath", assetPath)
        .put("hasImage", hasImage)
        .apply {
            if (runtimeStats != null) put("runtimeStats", runtimeStats)
            if (camera != null) put("camera", camera)
            if (sceneTreeSummary != null) put("sceneTreeSummary", sceneTreeSummary)
        }

    companion object {
        fun fromJson(obj: JSONObject): AgentChatMessage = AgentChatMessage(
            id = obj.optString("id", ""),
            sender = obj.optString("sender", "user"),
            timestampMs = obj.optLong("timestampMs", 0L),
            text = obj.optString("text", ""),
            status = obj.optString("status", "pending"),
            scenePath = obj.optString("scenePath", ""),
            mode = obj.optString("mode", ""),
            assetPath = obj.optString("assetPath", ""),
            hasImage = obj.optBoolean("hasImage", false),
            runtimeStats = obj.optJSONObject("runtimeStats"),
            camera = obj.optJSONObject("camera"),
            sceneTreeSummary = obj.optJSONObject("sceneTreeSummary")
        )
    }
}

/**
 * Lightweight, process-safe 2-way chat queue stored on disk (`filesDir/agent_chat/`) so the
 * collapsible sidebar inside `:godot_runner` and the MCP server in the main process stay synced
 * with minimal memory and zero network overhead.
 */
object AgentChatQueue {
    private const val DIR_NAME = "agent_chat"
    private const val INDEX_FILE = "messages.json"
    private const val MAX_MESSAGES = 60

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }
    private fun indexFile(context: Context): File = File(dir(context), INDEX_FILE)

    @Synchronized
    fun postUserMessage(
        context: Context,
        text: String,
        scenePath: String = "",
        mode: String = "",
        assetPath: String = "",
        pngBytes: ByteArray? = null,
        runtimeStats: JSONObject? = null,
        camera: JSONObject? = null,
        sceneTreeSummary: JSONObject? = null
    ): AgentChatMessage {
        val now = System.currentTimeMillis()
        val id = "msg_${now}_${(Math.random() * 999).toInt()}"
        var hasImg = false
        if (pngBytes != null && pngBytes.isNotEmpty()) {
            val imgFile = File(dir(context), "$id.png")
            imgFile.writeBytes(pngBytes)
            hasImg = true
        }
        val msg = AgentChatMessage(
            id = id,
            sender = "user",
            timestampMs = now,
            text = text.trim(),
            status = "pending",
            scenePath = scenePath,
            mode = mode,
            assetPath = assetPath,
            hasImage = hasImg,
            runtimeStats = runtimeStats,
            camera = camera,
            sceneTreeSummary = sceneTreeSummary
        )
        appendMessage(context, msg)
        return msg
    }

    @Synchronized
    fun postAgentReply(
        context: Context,
        text: String,
        status: String = "applied"
    ): AgentChatMessage {
        val now = System.currentTimeMillis()
        val id = "rep_${now}_${(Math.random() * 999).toInt()}"
        val msg = AgentChatMessage(
            id = id,
            sender = "agent",
            timestampMs = now,
            text = text.trim(),
            status = status
        )
        appendMessage(context, msg)
        return msg
    }

    @Synchronized
    fun list(context: Context, unreadOnly: Boolean = false, limit: Int = 30): List<AgentChatMessage> {
        val all = readAll(context)
        val filtered = if (unreadOnly) {
            all.filter { it.sender == "user" && it.status == "pending" }
        } else {
            all
        }
        return if (filtered.size > limit) filtered.takeLast(limit) else filtered
    }

    @Synchronized
    fun markUserMessagesRead(context: Context, ids: Set<String>? = null): Int {
        val all = readAll(context).toMutableList()
        var changed = 0
        for (i in all.indices) {
            val m = all[i]
            if (m.sender == "user" && m.status == "pending" && (ids == null || m.id in ids)) {
                all[i] = m.copy(status = "read")
                changed++
            }
        }
        if (changed > 0) writeAll(context, all)
        return changed
    }

    @Synchronized
    fun pendingUserCount(context: Context): Int =
        readAll(context).count { it.sender == "user" && it.status == "pending" }

    @Synchronized
    fun clear(context: Context) {
        val d = dir(context)
        d.listFiles()?.forEach { it.delete() }
    }

    fun readPngFile(context: Context, id: String): File? {
        if (id.isBlank() || id.contains('/') || id.contains("..")) return null
        val f = File(dir(context), "$id.png")
        return if (f.isFile && f.length() > 0L) f else null
    }

    private fun appendMessage(context: Context, msg: AgentChatMessage) {
        val all = readAll(context).toMutableList()
        all.add(msg)
        while (all.size > MAX_MESSAGES) {
            val dropped = all.removeAt(0)
            if (dropped.hasImage) {
                File(dir(context), "${dropped.id}.png").delete()
            }
        }
        writeAll(context, all)
    }

    private fun readAll(context: Context): List<AgentChatMessage> {
        val f = indexFile(context)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = ArrayList<AgentChatMessage>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(AgentChatMessage.fromJson(it)) }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun writeAll(context: Context, list: List<AgentChatMessage>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val target = indexFile(context)
        val tmp = File(dir(context), "$INDEX_FILE.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
