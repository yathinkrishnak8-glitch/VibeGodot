package com.vibegodot.app.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibegodot.app.core.AgentChatQueue
import com.vibegodot.app.core.ErrorClassifier
import com.vibegodot.app.core.ProjectValidator
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.mcp.McpState
import com.vibegodot.app.viewer.SculptEngine
import com.vibegodot.app.viewer.ScultaRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

private fun sendLiveBridge(payload: JSONObject): JSONObject {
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

private fun detectInputMode(raw: String, overrideMode: String): String {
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

@Composable
fun LiveTerminalTab(
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs by TerminalLogBuffer.lines.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()

    var autoScroll by rememberSaveable { mutableStateOf(true) }
    var filter by rememberSaveable { mutableStateOf("All") }
    var search by rememberSaveable { mutableStateOf("") }
    var consoleInput by rememberSaveable { mutableStateOf("") }
    var inputMode by rememberSaveable { mutableStateOf("Auto") }
    var expandedInput by rememberSaveable { mutableStateOf(false) }
    var dismissedErrorLine by remember { mutableStateOf<String?>(null) }
    val history = remember { mutableStateListOf<String>() }

    val latestErrorLine = remember(logs) {
        logs.lastOrNull { ErrorClassifier.isErrorLine(it) }
    }
    val pinnedError = remember(latestErrorLine, dismissedErrorLine) {
        if (latestErrorLine != null && latestErrorLine != dismissedErrorLine) {
            ErrorClassifier.diagnose(latestErrorLine)
        } else null
    }

    val filtered = remember(logs, filter, search) {
        val needle = search.trim().lowercase()
        logs.filter { line ->
            val matchesFilter = when (filter) {
                "Errors" -> ErrorClassifier.isErrorLine(line) || ErrorClassifier.isWarningLine(line)
                "MCP" -> line.contains("[MCP]") || line.contains("[Projects]")
                "Godot" -> line.contains("godot", true) || line.contains("[Runner]") || line.contains("VibeBridge")
                "Sculta" -> line.contains("[Sculta]", true) || line.contains("[Sculpt]", true)
                "Lab" -> line.contains("[Sandbox]", true) || line.contains("[Chat]", true) || line.contains("[Physics]", true)
                else -> true
            }
            val matchesSearch = needle.isEmpty() || line.lowercase().contains(needle)
            matchesFilter && matchesSearch
        }
    }

    fun sendErrorToAi(errorLine: String) {
        val report = ErrorClassifier.buildAiReport(errorLine, logs)
        scope.launch(Dispatchers.IO) {
            AgentChatQueue.postUserMessage(context, report, scenePath = McpState.state.value.activeScene)
            withContext(Dispatchers.Main) {
                TerminalLogBuffer.append("[Chat] Sent error report to AI inbox")
                onShowMessage("Error sent to AI inbox")
            }
        }
    }

    fun runConsoleInput(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        if (history.isEmpty() || history.first() != text) {
            history.add(0, text)
            while (history.size > 10) history.removeAt(history.lastIndex)
        }
        val mode = detectInputMode(text, inputMode)
        consoleInput = ""
        TerminalLogBuffer.append("[Console/$mode] > ${text.lineSequence().first().take(90)}")

        scope.launch {
            when (mode) {
                "CMD" -> handleSlashCommand(context, text, onRunScene, onShowMessage)
                "Sculta" -> {
                    val rel = ProjectWorkspace.resolveCategoryPath("prop", "term_${System.currentTimeMillis() / 1000}.glb")
                    val target = ProjectWorkspace.resolveSafePath(context, rel)
                    val res = withContext(Dispatchers.IO) {
                        ScultaRunner.evalScript(context, text, target, strict = true, renderPreview = false)
                    }
                    if (res.ok) {
                        McpState.notifyWorkspaceChanged()
                        TerminalLogBuffer.append("[Sculta] Built res://$rel (${target.length()} bytes, ${res.durationMs}ms)")
                        McpState.requestModelPreview("res://$rel")
                    } else {
                        val err = res.stderr.ifBlank { res.stdout.ifBlank { "Exit ${res.exitCode}" } }
                        TerminalLogBuffer.append("[Sculta] ERROR: $err")
                    }
                }
                "GDScript" -> {
                    val headerPath = Regex("""^#\s*path:\s*(\S+)""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
                    val rel = ProjectWorkspace.resolveCategoryPath("script", headerPath ?: "console_script.gd")
                    withContext(Dispatchers.IO) {
                        ProjectWorkspace.writeTextFile(context, rel, text)
                    }
                    McpState.notifyWorkspaceChanged()
                    TerminalLogBuffer.append("[Console] Saved GDScript to res://$rel")
                    val report = withContext(Dispatchers.IO) { ProjectValidator.validate(context) }
                    val errs = report.optInt("errorCount", 0)
                    if (errs > 0) {
                        TerminalLogBuffer.append("[Validator] ERROR: $errs error(s) -> ${report.optJSONArray("errors")}")
                    } else {
                        TerminalLogBuffer.append("[Validator] OK (${report.optInt("warningCount", 0)} warnings)")
                    }
                }
                "JSON" -> {
                    val patch = runCatching { JSONObject(text) }.getOrNull()
                    if (patch == null) {
                        TerminalLogBuffer.append("[Console] ERROR: Invalid JSON patch")
                        return@launch
                    }
                    val res = withContext(Dispatchers.IO) {
                        sendLiveBridge(JSONObject().put("cmd", "set_physics").put("params", patch))
                    }
                    if (res.optBoolean("ok", false)) {
                        TerminalLogBuffer.append("[Physics] Live JSON patch applied")
                    } else {
                        TerminalLogBuffer.append("[Physics] ERROR: ${res.optString("error", "Failed")}")
                    }
                }
                else -> {
                    val res = withContext(Dispatchers.IO) {
                        sendLiveBridge(JSONObject().put("cmd", "eval").put("code", text))
                    }
                    if (res.optBoolean("ok", false)) {
                        TerminalLogBuffer.append("[VibeBridge] => ${res.opt("result")}")
                    } else {
                        TerminalLogBuffer.append("[VibeBridge] ERROR: ${res.optString("error", "Failed")}")
                    }
                }
            }
        }
    }

    LaunchedEffect(filtered.size, autoScroll) {
        if (autoScroll && filtered.isNotEmpty()) {
            listState.animateScrollToItem(filtered.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Filter bar + quick actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                listOf("All", "Errors", "MCP", "Godot", "Sculta", "Lab").forEach { tag ->
                    FilterChip(
                        selected = filter == tag,
                        onClick = { filter = tag },
                        label = { Text(tag, fontSize = 11.sp) }
                    )
                }
                FilterChip(
                    selected = autoScroll,
                    onClick = { autoScroll = !autoScroll },
                    label = { Text("Scroll", fontSize = 11.sp) }
                )
            }
            IconButton(onClick = { onRunScene(ProjectWorkspace.resolveMainScene(context)) }) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Run scene")
            }
            IconButton(onClick = {
                clipboard.setText(AnnotatedString(filtered.joinToString("\n")))
                onShowMessage("Copied ${filtered.size} log lines")
            }) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy logs")
            }
            IconButton(onClick = {
                TerminalLogBuffer.clear()
                dismissedErrorLine = null
                onShowMessage("Terminal cleared")
            }) {
                Icon(Icons.Default.Delete, contentDescription = "Clear logs")
            }
        }

        // Pinned latest diagnosed error banner
        pinnedError?.let { err ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF2B1418))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "⚠ ${err.title}",
                        color = Color(0xFFFF7B7B),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { sendErrorToAi(err.rawLine) }) {
                        Text("Send to AI", fontSize = 11.sp, color = Color(0xFF7CE0C3))
                    }
                    TextButton(onClick = { dismissedErrorLine = err.rawLine }) {
                        Text("Dismiss", fontSize = 11.sp, color = Color(0xFFADB6C8))
                    }
                }
                Text(err.hint, color = Color(0xFFE6C8CD), fontSize = 11.sp)
            }
        }

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Filter logs...") },
            singleLine = true
        )

        // Color-coded log stream (tap any error line to send to AI!)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0D12), MaterialTheme.shapes.medium)
                .padding(10.dp)
        ) {
            if (filtered.isEmpty()) {
                Text(
                    text = if (logs.isEmpty()) "Waiting for output... Type /help below for console commands." else "No matching lines.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(filtered) { line ->
                        val isErr = ErrorClassifier.isErrorLine(line)
                        val color = when {
                            isErr -> Color(0xFFFF6B6B)
                            ErrorClassifier.isWarningLine(line) -> Color(0xFFFFC857)
                            line.contains("[Sculta]", true) || line.contains("[Sculpt]", true) -> Color(0xFF7CE0C3)
                            line.contains("[Sandbox]", true) || line.contains("[Physics]", true) || line.contains("[Chat]", true) -> Color(0xFFFFB74D)
                            line.contains("[MCP]") || line.contains("[Projects]") -> Color(0xFF57A5FF)
                            line.contains("[Runner]") || line.contains("[Viewer") || line.contains("VibeBridge") || line.contains("Godot", true) -> Color(0xFFA8DADC)
                            else -> Color(0xFFD5DCE8)
                        }
                        Text(
                            text = line,
                            color = color,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            modifier = if (isErr) Modifier.clickable { sendErrorToAi(line) } else Modifier
                        )
                    }
                }
            }
        }

        // Command history chips
        if (history.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                history.take(5).forEach { cmd ->
                    FilterChip(
                        selected = false,
                        onClick = { consoleInput = cmd },
                        label = { Text(cmd.lineSequence().first().take(20), fontSize = 10.sp) }
                    )
                }
            }
        }

        // Smart unified console bar (CMD / Sculta / GDScript / JSON / Eval)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf("Auto", "CMD", "Sculta", "GDScript", "JSON").forEach { m ->
                FilterChip(
                    selected = inputMode == m,
                    onClick = { inputMode = m },
                    label = { Text(m, fontSize = 10.sp) }
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom
        ) {
            OutlinedTextField(
                value = consoleInput,
                onValueChange = { consoleInput = it },
                modifier = Modifier.weight(1f),
                label = {
                    val detected = if (consoleInput.isNotBlank()) detectInputMode(consoleInput, inputMode) else inputMode
                    Text("Paste script or /cmd ($detected)")
                },
                singleLine = !expandedInput,
                minLines = if (expandedInput) 5 else 1,
                maxLines = if (expandedInput) 10 else 1
            )
            Spacer(modifier = Modifier.width(4.dp))
            IconButton(onClick = { expandedInput = !expandedInput }) {
                Icon(
                    if (expandedInput) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                    contentDescription = "Toggle multi-line paste"
                )
            }
            OutlinedButton(onClick = { runConsoleInput(consoleInput) }) {
                Icon(Icons.Default.Send, contentDescription = "Execute")
            }
        }
    }
}

private suspend fun handleSlashCommand(
    context: Context,
    raw: String,
    onRunScene: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val parts = raw.removePrefix("/").trim().split(Regex("\\s+"), limit = 2)
    val cmd = parts[0].lowercase()
    val arg = parts.getOrNull(1)?.trim().orEmpty()

    when (cmd) {
        "help" -> TerminalLogBuffer.append(
            "[Console] Commands: /run | /lab <character|vehicle|prop> | /phys key=val | /sculpt <rock|pillar|lantern|cauldron|tree_trunk> | /validate | /sculta-status | /ai <msg> | /clear\n" +
                "Or paste Sculta-Pipe (box(...)|cut(...)), GDScript (extends ...), or JSON physics patch ({...})."
        )
        "clear" -> TerminalLogBuffer.clear()
        "run" -> onRunScene(arg.ifBlank { ProjectWorkspace.resolveMainScene(context) })
        "validate" -> {
            val report = withContext(Dispatchers.IO) { ProjectValidator.validate(context) }
            TerminalLogBuffer.append("[Validator] ok=${report.optBoolean("ok")} errors=${report.optInt("errorCount")} warnings=${report.optInt("warningCount")}")
            report.optJSONArray("errors")?.let { for (i in 0 until it.length()) TerminalLogBuffer.append("[Validator] ERROR: ${it.getString(i)}") }
            report.optJSONArray("warnings")?.let { for (i in 0 until it.length()) TerminalLogBuffer.append("[Validator] WARN: ${it.getString(i)}") }
        }
        "sculta-status", "sculta" -> {
            val st = ScultaRunner.statusJson(context)
            TerminalLogBuffer.append("[Sculta] available=${st.optBoolean("available")} version=${st.optString("version")} bytes=${st.optLong("binarySizeBytes")}")
        }
        "lab" -> {
            val mode = arg.lowercase().ifBlank { "character" }
            val session = JSONObject().put("mode", mode).put("asset_path", "")
            withContext(Dispatchers.IO) { ProjectWorkspace.writeTextFile(context, "data/sandbox_session.json", session.toString(2)) }
            TerminalLogBuffer.append("[Sandbox] Launching $mode lab")
            onRunScene("res://scenes/sandbox/test_arena.tscn")
        }
        "phys" -> {
            val eq = arg.indexOf('=')
            if (eq <= 0) {
                val live = withContext(Dispatchers.IO) { sendLiveBridge(JSONObject().put("cmd", "get_physics")) }
                TerminalLogBuffer.append("[Physics] $live")
            } else {
                val k = arg.substring(0, eq).trim()
                val v = arg.substring(eq + 1).trim().toDoubleOrNull()
                if (v == null) {
                    TerminalLogBuffer.append("[Physics] ERROR: Expected number after '=' (e.g. /phys gravity=4.8)")
                    return
                }
                val group = when (k) {
                    "move_speed", "jump_velocity", "acceleration" -> "character"
                    "engine_force", "tire_grip", "mass", "max_speed" -> "vehicle"
                    else -> "world"
                }
                val patch = JSONObject().put(group, JSONObject().put(k, v))
                val res = withContext(Dispatchers.IO) { sendLiveBridge(JSONObject().put("cmd", "set_physics").put("params", patch)) }
                TerminalLogBuffer.append("[Physics] ${if (res.optBoolean("ok")) "Set $group.$k=$v" else "ERROR: ${res.optString("error")}"}")
            }
        }
        "sculpt" -> {
            val prim = arg.lowercase().ifBlank { "rock" }
            val info = withContext(Dispatchers.Default) { SculptEngine.create("Term_$prim", prim) }
            McpState.notifySculptChanged()
            TerminalLogBuffer.append("[Sculpt] Created $prim (${info.optInt("vertexCount")}v / ${info.optInt("triangleCount")}t)")
            onShowMessage("Created $prim in Sculpt tab")
        }
        "ai" -> {
            if (arg.isBlank()) {
                TerminalLogBuffer.append("[Chat] ERROR: Usage: /ai <message>")
                return
            }
            withContext(Dispatchers.IO) { AgentChatQueue.postUserMessage(context, arg, scenePath = McpState.state.value.activeScene) }
            TerminalLogBuffer.append("[Chat] Sent to AI inbox: $arg")
            onShowMessage("Sent to AI inbox")
        }
        else -> TerminalLogBuffer.append("[Console] ERROR: Unknown command /$cmd (try /help)")
    }
}
