package com.vibegodot.app.core

import android.content.Context
import com.vibegodot.app.mcp.McpState
import com.vibegodot.app.viewer.SculptEngine
import com.vibegodot.app.viewer.ScultaRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Unified command & script dispatcher used by Tab 2 (Universal Code Console).
 * Supports Auto-detection across slash commands, Sculta-Pipe CAD, GDScript, JSON physics patches,
 * and live VibeBridge expressions.
 */
object UniversalConsole {

    fun detectMode(raw: String, overrideMode: String = "Auto"): String {
        if (overrideMode != "Auto") return overrideMode
        val t = raw.trim()
        return when {
            t.startsWith("/") -> "CMD"
            t.startsWith("{") -> "JSON"
            t.startsWith("extends ") || t.startsWith("func ") || t.startsWith("@export") || t.startsWith("class_name ") -> "GDScript"
            t.contains("|") && (t.contains("box(") || t.contains("cyl(") || t.contains("sphere(") || t.contains("cut(") || t.contains("bevel(") || t.contains("shell(")) -> "Sculta"
            else -> "Eval"
        }
    }

    fun sendLiveBridge(payload: JSONObject): JSONObject {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", 8766), 900)
                socket.soTimeout = 1400
                socket.getOutputStream().write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                val line = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readLine()
                    ?: return JSONObject().put("ok", false).put("error", "Empty VibeBridge response")
                JSONObject(line)
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "VibeBridge unreachable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun execute(
        context: Context,
        raw: String,
        overrideMode: String,
        onRunScene: (String) -> Unit,
        onShowMessage: (String) -> Unit
    ): Pair<Boolean, String> {
        val text = raw.trim()
        if (text.isEmpty()) return false to "Nothing to execute"
        val mode = detectMode(text, overrideMode)
        TerminalLogBuffer.append("[Console/$mode] > ${text.lineSequence().first().take(90)}")

        return when (mode) {
            "CMD" -> handleSlashCommand(context, text, onRunScene, onShowMessage)
            "Sculta" -> {
                val rel = ProjectWorkspace.resolveCategoryPath("prop", "term_${System.currentTimeMillis() / 1000}.glb")
                val target = ProjectWorkspace.resolveSafePath(context, rel)
                val res = withContext(Dispatchers.IO) {
                    ScultaRunner.evalScript(context, text, target, strict = true, renderPreview = false)
                }
                if (res.ok) {
                    McpState.notifyWorkspaceChanged()
                    val msg = "Built res://$rel (${target.length() / 1024} KB in ${res.durationMs}ms)"
                    TerminalLogBuffer.append("[Sculta] $msg")
                    McpState.requestModelPreview("res://$rel")
                    true to msg
                } else {
                    val err = res.stderr.ifBlank { res.stdout.ifBlank { "Exit ${res.exitCode}" } }
                    TerminalLogBuffer.append("[Sculta] ERROR: $err")
                    false to err
                }
            }
            "GDScript" -> {
                val headerPath = Regex("""^#\s*path:\s*(\S+)""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
                val rel = ProjectWorkspace.resolveCategoryPath("script", headerPath ?: "console_script.gd")
                withContext(Dispatchers.IO) { ProjectWorkspace.writeTextFile(context, rel, text) }
                McpState.notifyWorkspaceChanged()
                val report = withContext(Dispatchers.IO) { ProjectValidator.validate(context) }
                val errs = report.optInt("errorCount", 0)
                val warns = report.optInt("warningCount", 0)
                if (errs > 0) {
                    val msg = "Saved res://$rel — $errs error(s)"
                    TerminalLogBuffer.append("[Validator] ERROR: $msg -> ${report.optJSONArray("errors")}")
                    false to msg
                } else {
                    val msg = "Saved res://$rel ($warns warn)"
                    TerminalLogBuffer.append("[Console] $msg")
                    true to msg
                }
            }
            "JSON" -> {
                val patch = runCatching { JSONObject(text) }.getOrNull()
                    ?: return false to "Invalid JSON".also { TerminalLogBuffer.append("[Console] ERROR: Invalid JSON patch") }
                val res = withContext(Dispatchers.IO) {
                    sendLiveBridge(JSONObject().put("cmd", "set_physics").put("params", patch))
                }
                if (res.optBoolean("ok", false)) {
                    TerminalLogBuffer.append("[Physics] Live JSON patch applied")
                    true to "Physics JSON applied"
                } else {
                    val err = res.optString("error", "Failed")
                    TerminalLogBuffer.append("[Physics] ERROR: $err")
                    false to err
                }
            }
            else -> {
                val res = withContext(Dispatchers.IO) {
                    sendLiveBridge(JSONObject().put("cmd", "eval").put("code", text))
                }
                if (res.optBoolean("ok", false)) {
                    val out = "=> ${res.opt("result")}"
                    TerminalLogBuffer.append("[VibeBridge] $out")
                    true to out
                } else {
                    val err = res.optString("error", "Failed")
                    TerminalLogBuffer.append("[VibeBridge] ERROR: $err")
                    false to err
                }
            }
        }
    }

    private suspend fun handleSlashCommand(
        context: Context,
        raw: String,
        onRunScene: (String) -> Unit,
        onShowMessage: (String) -> Unit
    ): Pair<Boolean, String> {
        val parts = raw.removePrefix("/").trim().split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()

        return when (cmd) {
            "help" -> {
                val msg = "/run | /lab <character|vehicle|prop> | /phys key=val | /sculpt <rock|pillar|lantern|cauldron|tree_trunk> | /validate | /sculta-status | /ai <msg> | /clear"
                TerminalLogBuffer.append("[Console] $msg")
                true to msg
            }
            "clear" -> {
                TerminalLogBuffer.clear()
                true to "Terminal cleared"
            }
            "run" -> {
                val scene = arg.ifBlank { ProjectWorkspace.resolveMainScene(context) }
                onRunScene(scene)
                true to "Launching $scene"
            }
            "validate" -> {
                val report = withContext(Dispatchers.IO) { ProjectValidator.validate(context) }
                val ok = report.optBoolean("ok")
                val msg = "ok=$ok (${report.optInt("errorCount")} err, ${report.optInt("warningCount")} warn)"
                TerminalLogBuffer.append("[Validator] $msg")
                report.optJSONArray("errors")?.let { for (i in 0 until it.length()) TerminalLogBuffer.append("[Validator] ERROR: ${it.getString(i)}") }
                report.optJSONArray("warnings")?.let { for (i in 0 until it.length()) TerminalLogBuffer.append("[Validator] WARN: ${it.getString(i)}") }
                ok to msg
            }
            "sculta-status", "sculta" -> {
                val st = ScultaRunner.statusJson(context)
                val msg = "available=${st.optBoolean("available")} version=${st.optString("version")}"
                TerminalLogBuffer.append("[Sculta] $msg bytes=${st.optLong("binarySizeBytes")}")
                true to msg
            }
            "lab" -> {
                val mode = arg.lowercase().ifBlank { "character" }
                val session = JSONObject().put("mode", mode).put("asset_path", "")
                withContext(Dispatchers.IO) { ProjectWorkspace.writeTextFile(context, "data/sandbox_session.json", session.toString(2)) }
                TerminalLogBuffer.append("[Sandbox] Launching $mode lab")
                onRunScene("res://scenes/sandbox/test_arena.tscn")
                true to "Launched $mode lab"
            }
            "phys" -> {
                val eq = arg.indexOf('=')
                if (eq <= 0) {
                    val live = withContext(Dispatchers.IO) { sendLiveBridge(JSONObject().put("cmd", "get_physics")) }
                    TerminalLogBuffer.append("[Physics] $live")
                    live.optBoolean("ok", false) to "Logged live physics"
                } else {
                    val k = arg.substring(0, eq).trim()
                    val v = arg.substring(eq + 1).trim().toDoubleOrNull()
                        ?: return false to "Expected number after '='"
                    val group = when (k) {
                        "move_speed", "jump_velocity", "acceleration" -> "character"
                        "engine_force", "tire_grip", "mass", "max_speed" -> "vehicle"
                        else -> "world"
                    }
                    val patch = JSONObject().put(group, JSONObject().put(k, v))
                    val res = withContext(Dispatchers.IO) { sendLiveBridge(JSONObject().put("cmd", "set_physics").put("params", patch)) }
                    val ok = res.optBoolean("ok", false)
                    val msg = if (ok) "Set $group.$k=$v" else res.optString("error", "Failed")
                    TerminalLogBuffer.append("[Physics] ${if (ok) msg else "ERROR: $msg"}")
                    ok to msg
                }
            }
            "sculpt" -> {
                val prim = arg.lowercase().ifBlank { "rock" }
                val info = withContext(Dispatchers.Default) { SculptEngine.create("Term_$prim", prim) }
                McpState.notifySculptChanged()
                val msg = "Created $prim (${info.optInt("vertexCount")}v / ${info.optInt("triangleCount")}t)"
                TerminalLogBuffer.append("[Sculpt] $msg")
                onShowMessage(msg)
                true to msg
            }
            "ai" -> {
                if (arg.isBlank()) return false to "Usage: /ai <message>"
                withContext(Dispatchers.IO) { AgentChatQueue.postUserMessage(context, arg, scenePath = McpState.state.value.activeScene) }
                TerminalLogBuffer.append("[Chat] Sent to AI inbox: $arg")
                onShowMessage("Sent to AI inbox")
                true to "Sent to AI inbox"
            }
            else -> {
                val msg = "Unknown command /$cmd (try /help)"
                TerminalLogBuffer.append("[Console] ERROR: $msg")
                false to msg
            }
        }
    }
}
