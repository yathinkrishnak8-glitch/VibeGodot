package com.vibegodot.app.mcp

import android.content.Context
import android.util.Base64
import android.util.Log
import com.vibegodot.app.core.AgentChatQueue
import com.vibegodot.app.core.AppScreenCapture
import com.vibegodot.app.core.FeedbackQueue
import com.vibegodot.app.core.ProjectManager
import com.vibegodot.app.core.ProjectValidator
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.SnapshotStore
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.core.TextureOptimizer
import com.vibegodot.app.viewer.GlbParser
import com.vibegodot.app.viewer.SculptBrush
import com.vibegodot.app.viewer.SculptEngine
import com.vibegodot.app.viewer.ScultaRunner
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

class McpHttpServer(
    private val context: Context,
    private val host: String = McpState.DEFAULT_HOST,
    private val port: Int = McpState.DEFAULT_PORT,
    private val onRunScene: (String) -> Unit,
    private val onStopScene: () -> Unit = {},
    private val onRequestViewportCapture: () -> Unit
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    val isRunning: Boolean
        get() = server != null

    fun start() {
        if (server != null) return
        val engine = embeddedServer(CIO, host = host, port = port) {
            routing {
                get("/health") {
                    val payload = JSONObject()
                        .put("ok", true)
                        .put("server", "vibegodot-mcp")
                        .put("version", "0.7.0")
                        .put("activeProject", ProjectManager.activeSlug(context))
                        .put("endpoint", "http://$host:$port/mcp")
                    call.respondText(payload.toString(), ContentType.Application.Json, HttpStatusCode.OK)
                }

                post("/mcp") {
                    val rawBody = call.receiveText()
                    val responseJson = handleJsonRpc(rawBody)
                    if (responseJson == null) {
                        call.respondText("", ContentType.Application.Json, HttpStatusCode.Accepted)
                    } else {
                        call.respondText(
                            text = responseJson.toString(),
                            contentType = ContentType.Application.Json,
                            status = HttpStatusCode.OK
                        )
                    }
                }
            }
        }
        engine.start(wait = false)
        server = engine
        Log.i(TAG, "MCP server listening at http://$host:$port/mcp")
        TerminalLogBuffer.append("[MCP] Listening on http://$host:$port/mcp")
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 400L, timeoutMillis = 1200L)
        server = null
        Log.i(TAG, "MCP server stopped")
        TerminalLogBuffer.append("[MCP] Server stopped")
    }

    private suspend fun handleJsonRpc(rawBody: String): JSONObject? {
        var requestId: Any = JSONObject.NULL
        var hasId = false
        return try {
            val req = JSONObject(rawBody)
            if (req.has("id") && !req.isNull("id")) {
                requestId = req.get("id")
                hasId = true
            }
            val method = req.optString("method", "")
            val params = req.optJSONObject("params") ?: JSONObject()

            if (method.isBlank()) {
                return rpcError(requestId, -32600, "Missing JSON-RPC method")
            }

            if (!hasId || method.startsWith("notifications/")) {
                TerminalLogBuffer.append("[MCP] <- $method (notification)")
                return null
            }

            McpState.recordRequest(method)
            TerminalLogBuffer.append("[MCP] <- $method")

            val result: JSONObject = when (method) {
                "initialize", "server/discover" -> JSONObject()
                    .put("protocolVersion", "2024-11-05")
                    .put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject().put("listChanged", false))
                            .put("resources", JSONObject().put("listChanged", false))
                            .put("prompts", JSONObject().put("listChanged", false))
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "vibegodot-mcp")
                            .put("version", "0.7.0")
                    )
                    .put("instructions", McpGuide.INSTRUCTIONS_TEXT.trim())

                "resources/list" -> JSONObject().put("resources", McpGuide.buildResourcesList())
                "resources/read" -> McpGuide.readResource(params.optString("uri", ""))
                "prompts/list" -> JSONObject().put("prompts", McpGuide.buildPromptsList())
                "prompts/get" -> McpGuide.getPrompt(
                    params.optString("name", ""),
                    params.optJSONObject("arguments") ?: JSONObject()
                )

                "ping" -> JSONObject().put("ok", true)
                "tools/list" -> JSONObject().put("tools", buildToolDefinitions())
                "tools/call" -> {
                    val toolName = params.optString("name", "")
                    val arguments = params.optJSONObject("arguments") ?: JSONObject()
                    callTool(toolName, arguments)
                }

                "write_file", "write_gdscript", "read_file", "delete_file",
                "rename_or_move_file", "search_project_files", "upload_asset",
                "list_project_files", "get_project_info", "inspect_model",
                "preview_model", "create_scene", "update_level_json",
                "run_scene", "stop_scene", "reset_starter_project",
                "get_terminal_logs", "clear_terminal_logs", "capture_viewport",
                "capture_app_screen", "navigate_tab",
                "list_captures", "list_projects", "create_project",
                "get_feedback_queue", "get_latest_feedback", "ack_feedback",
                "get_app_guide", "get_ui_map",
                "switch_project", "delete_project", "validate_project",
                "list_snapshots", "rollback_snapshot",
                "runtime_scene_tree", "runtime_get_node", "runtime_set_node",
                "runtime_move_camera", "runtime_stats", "runtime_eval",
                "sculpt_create", "sculpt_add_part", "sculpt_brush", "sculpt_op",
                "sculpt_batch", "sculpt_undo", "sculpt_redo", "sculpt_info", "sculpt_export",
                "run_sandbox", "runtime_get_physics", "runtime_set_physics",
                "runtime_get_skeleton", "runtime_set_bone", "runtime_play_anim",
                "get_agent_messages", "reply_to_agent_chat",
                "sculta_status", "sculta_eval", "sculta_inspect" -> callTool(method, params)

                else -> return rpcError(requestId, -32601, "Unknown method: $method")
            }

            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", requestId)
                .put("result", result)
        } catch (e: SecurityException) {
            Log.w(TAG, "Security error in MCP call", e)
            rpcError(requestId, -32001, e.message ?: "Access denied")
        } catch (e: Exception) {
            Log.e(TAG, "Error handling MCP call", e)
            TerminalLogBuffer.append("[MCP] ERROR: ${e.message ?: e.javaClass.simpleName}")
            rpcError(requestId, -32603, e.message ?: "Internal MCP error")
        }
    }

    private suspend fun sendBridgeCommand(payload: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(BRIDGE_HOST, BRIDGE_PORT), 1200)
                socket.soTimeout = 1800
                val out = socket.getOutputStream()
                out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine()
                    ?: return@withContext JSONObject().put("ok", false).put("error", "Empty reply from VibeBridge")
                JSONObject(line)
            }
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("error", "VibeBridge unreachable (is a scene running?): ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun callTool(name: String, args: JSONObject): JSONObject {
        val textOutput: String
        var extraImage: JSONObject? = null
        var isError = false

        when (name) {
            "write_file", "write_gdscript" -> {
                val path = args.optString("path", if (name == "write_gdscript") "MapLoader.gd" else "")
                val content = args.optString("content", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val file = withContext(Dispatchers.IO) { ProjectWorkspace.writeTextFile(context, path, content) }
                McpState.notifyWorkspaceChanged()
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                val bytes = content.toByteArray(Charsets.UTF_8).size
                TerminalLogBuffer.append("[MCP] Wrote $bytes bytes to res://$normalized")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("absolutePath", file.absolutePath)
                    .put("bytes", bytes)
                    .toString()
            }

            "read_file" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val content = withContext(Dispatchers.IO) { ProjectWorkspace.readTextFile(context, path) }
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://${ProjectWorkspace.normalizeRelativePath(path)}")
                    .put("content", content)
                    .toString()
            }

            "delete_file" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val deleted = withContext(Dispatchers.IO) { ProjectWorkspace.deleteFile(context, path) }
                McpState.notifyWorkspaceChanged()
                val norm = ProjectWorkspace.resolveCategoryPath(args.optString("category", ""), path)
                TerminalLogBuffer.append("[MCP] Delete res://$norm -> $deleted")
                textOutput = JSONObject().put("ok", true).put("path", "res://$norm").put("deleted", deleted).toString()
            }

            "rename_or_move_file" -> {
                val fromPath = args.optString("from_path", "")
                val toPath = args.optString("to_path", "")
                if (fromPath.isBlank() || toPath.isBlank()) throw IllegalArgumentException("Missing from_path / to_path")
                val moved = withContext(Dispatchers.IO) { ProjectWorkspace.renameOrMove(context, fromPath, toPath) }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("to_path", "res://${ProjectWorkspace.normalizeRelativePath(toPath)}")
                    .put("absolutePath", moved.absolutePath)
                    .toString()
            }

            "search_project_files" -> {
                val query = args.optString("query", "")
                val dir = args.optString("dir", "")
                val matches = withContext(Dispatchers.IO) { ProjectWorkspace.searchFiles(context, query, dir) }
                textOutput = JSONObject().put("query", query).put("count", matches.length()).put("matches", matches).toString()
            }

            "upload_asset" -> {
                val path = args.optString("path", "")
                val base64 = args.optString("base64", "")
                val optimize = args.optBoolean("optimize", false)
                val maxSize = args.optInt("max_size", 512)
                val quality = args.optInt("quality", 86)
                if (path.isBlank() || base64.isBlank()) throw IllegalArgumentException("Missing path / base64")
                val norm = ProjectWorkspace.resolveCategoryPath(args.optString("category", ""), path)
                val json = withContext(Dispatchers.IO) {
                    val sanitized = if (base64.contains(",")) base64.substringAfter(",") else base64
                    val rawBytes = Base64.decode(sanitized.trim(), Base64.DEFAULT)
                    if (optimize && TextureOptimizer.isImagePath(norm)) {
                        val opt = TextureOptimizer.optimize(rawBytes, norm, maxSize, quality)
                        val file = ProjectWorkspace.writeBinaryBytes(context, norm, opt.bytes)
                        JSONObject()
                            .put("ok", true)
                            .put("path", "res://$norm")
                            .put("absolutePath", file.absolutePath)
                            .put("bytes", opt.finalBytes)
                            .put("originalBytes", opt.originalBytes)
                            .put("optimized", opt.optimized)
                            .put("format", opt.format)
                            .put("dimensions", "${opt.finalWidth}x${opt.finalHeight}")
                            .put("originalDimensions", "${opt.originalWidth}x${opt.originalHeight}")
                    } else {
                        val file = ProjectWorkspace.writeBinaryBytes(context, norm, rawBytes)
                        JSONObject()
                            .put("ok", true)
                            .put("path", "res://$norm")
                            .put("absolutePath", file.absolutePath)
                            .put("bytes", rawBytes.size)
                            .put("optimized", false)
                    }
                }
                McpState.notifyWorkspaceChanged()
                TerminalLogBuffer.append("[MCP] Uploaded asset res://$norm (${json.optInt("bytes")} bytes${if (json.optBoolean("optimized")) ", optimized" else ""})")
                textOutput = json.toString()
            }

            "list_project_files" -> {
                val dir = args.optString("dir", "")
                val files = withContext(Dispatchers.IO) { ProjectWorkspace.listFiles(context, dir) }
                textOutput = JSONObject().put("dir", dir.ifBlank { "res://" }).put("files", files).toString()
            }

            "get_app_guide" -> {
                val topic = args.optString("topic", "all")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("topic", topic)
                    .put("markdown", McpGuide.getGuideMarkdown(topic))
                    .toString()
            }

            "get_ui_map" -> {
                textOutput = McpGuide.getUiMapJson(context).toString()
            }

            "get_project_info" -> {
                val ui = McpState.state.value
                textOutput = withContext(Dispatchers.IO) {
                    val scenes = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("tscn"))
                    val scripts = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("gd"))
                    val models = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("glb", "gltf", "obj"))
                    val dataFiles = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("json", "tres"))
                    JSONObject()
                        .put("ok", true)
                        .put("version", "0.4.1")
                        .put("activeProject", ProjectManager.activeSlug(context))
                        .put("workspacePath", ProjectWorkspace.projectDir(context).absolutePath)
                        .put("mainScene", ProjectWorkspace.resolveMainScene(context))
                        .put("activeScene", ui.activeScene)
                        .put("isGodotRunning", ui.isGodotRunning)
                        .put("pendingFeedbackCount", FeedbackQueue.pendingCount(context))
                        .put("scenes", JSONArray(scenes.map { "res://$it" }))
                        .put("scripts", JSONArray(scripts.map { "res://$it" }))
                        .put("models", JSONArray(models.map { "res://$it" }))
                        .put("dataFiles", JSONArray(dataFiles.map { "res://$it" }))
                        .toString()
                }
            }

            "inspect_model" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                textOutput = withContext(Dispatchers.IO) {
                    val file = ProjectWorkspace.resolveSafePath(context, path)
                    val mesh = GlbParser.parseFile(file)
                    mesh.metadata.toJson(mesh.vertexCount, mesh.triangleCount)
                        .put("ok", true)
                        .put("path", "res://${ProjectWorkspace.normalizeRelativePath(path)}")
                        .toString()
                }
            }

            "preview_model" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val norm = ProjectWorkspace.resolveCategoryPath(args.optString("category", ""), path)
                val file = withContext(Dispatchers.IO) { ProjectWorkspace.resolveSafePath(context, norm) }
                if (!file.exists() || !file.isFile) throw IllegalArgumentException("Model not found: res://$norm")
                McpState.requestModelPreview(norm)
                textOutput = JSONObject().put("ok", true).put("path", "res://$norm").put("tab", "viewer").toString()
            }

            "create_scene" -> {
                val normScene = ProjectWorkspace.normalizeRelativePath(args.optString("scene_path", "res://new_scene.tscn"))
                val rootName = args.optString("root_name", "SceneRoot").ifBlank { "SceneRoot" }
                val rootType = args.optString("root_type", "Node3D").ifBlank { "Node3D" }
                val scriptPath = args.optString("script_path", "")
                val sb = StringBuilder()
                val loadSteps = if (scriptPath.isNotBlank()) 2 else 1
                sb.append("[gd_scene load_steps=$loadSteps format=3]\n\n")
                if (scriptPath.isNotBlank()) {
                    sb.append("[ext_resource type=\"Script\" path=\"res://${ProjectWorkspace.normalizeRelativePath(scriptPath)}\" id=\"1_script\"]\n\n")
                }
                sb.append("[node name=\"$rootName\" type=\"$rootType\"]\n")
                if (scriptPath.isNotBlank()) sb.append("script = ExtResource(\"1_script\")\n")
                val file = withContext(Dispatchers.IO) { ProjectWorkspace.writeTextFile(context, normScene, sb.toString()) }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject().put("ok", true).put("scene_path", "res://$normScene").put("absolutePath", file.absolutePath).toString()
            }

            "update_level_json" -> {
                val norm = ProjectWorkspace.normalizeRelativePath(args.optString("path", "res://level.json"))
                val updated = withContext(Dispatchers.IO) {
                    val level = args.optJSONObject("level_data") ?: runCatching {
                        JSONObject(ProjectWorkspace.readTextFile(context, norm))
                    }.getOrElse { JSONObject() }

                    args.optJSONObject("camera")?.let { level.put("camera", it) }
                    args.optJSONObject("fog")?.let { level.put("fog", it) }
                    if (args.has("sun_energy") && !args.isNull("sun_energy")) level.put("sun_energy", args.getDouble("sun_energy"))

                    val removeName = args.optString("remove_name", "")
                    if (removeName.isNotBlank()) {
                        for (key in listOf("models", "props")) {
                            val arr = level.optJSONArray(key) ?: continue
                            val kept = JSONArray()
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i)
                                if (obj != null && obj.optString("name", "") != removeName) kept.put(obj)
                            }
                            level.put(key, kept)
                        }
                    }
                    args.optJSONObject("spawn_model")?.let { m ->
                        val arr = level.optJSONArray("models") ?: JSONArray()
                        arr.put(m); level.put("models", arr)
                    }
                    args.optJSONObject("spawn_prop")?.let { p ->
                        val arr = level.optJSONArray("props") ?: JSONArray()
                        arr.put(p); level.put("props", arr)
                    }
                    ProjectWorkspace.writeTextFile(context, norm, level.toString(2) + "\n")
                    level
                }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject().put("ok", true).put("path", "res://$norm").put("level", updated).toString()
            }

            "list_projects" -> {
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("active", ProjectManager.activeSlug(context))
                    .put("projects", ProjectManager.listProjectsJson(context))
                    .toString()
            }

            "create_project" -> {
                val pName = args.optString("name", "")
                if (pName.isBlank()) throw IllegalArgumentException("Missing required argument: name")
                val slug = withContext(Dispatchers.IO) { ProjectManager.createProject(context, pName) }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject().put("ok", true).put("slug", slug).put("active", true).toString()
            }

            "switch_project" -> {
                val pName = args.optString("slug", args.optString("name", ""))
                if (pName.isBlank()) throw IllegalArgumentException("Missing required argument: slug")
                val slug = withContext(Dispatchers.IO) { ProjectManager.switchProject(context, pName) }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject().put("ok", true).put("active", slug).toString()
            }

            "delete_project" -> {
                val pName = args.optString("slug", args.optString("name", ""))
                if (pName.isBlank()) throw IllegalArgumentException("Missing required argument: slug")
                val deleted = withContext(Dispatchers.IO) { ProjectManager.deleteProject(context, pName) }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject().put("ok", true).put("deleted", deleted).put("active", ProjectManager.activeSlug(context)).toString()
            }

            "validate_project" -> {
                textOutput = withContext(Dispatchers.IO) { ProjectValidator.validate(context).toString() }
            }

            "list_snapshots" -> {
                val snaps = withContext(Dispatchers.IO) { SnapshotStore.listSnapshots(context) }
                textOutput = JSONObject().put("ok", true).put("count", snaps.length()).put("snapshots", snaps).toString()
            }

            "rollback_snapshot" -> {
                val id = args.optString("id", "").ifBlank {
                    SnapshotStore.latestSnapshotId(context, args.optString("path").ifBlank { null }) ?: ""
                }
                if (id.isBlank()) throw IllegalArgumentException("No snapshot available to roll back")
                val rel = withContext(Dispatchers.IO) { SnapshotStore.rollback(context, id) }
                McpState.notifyWorkspaceChanged()
                textOutput = JSONObject().put("ok", true).put("id", id).put("restoredPath", "res://$rel").toString()
            }

            "run_scene" -> {
                val scenePath = args.optString("scene_path", "")
                    .takeIf { it.isNotBlank() }
                    ?: ProjectWorkspace.resolveMainScene(context)
                McpState.update { it.copy(activeScene = scenePath, isGodotRunning = true) }
                TerminalLogBuffer.append("[MCP] Launching :godot_runner -> $scenePath")
                onRunScene(scenePath)
                textOutput = JSONObject().put("ok", true).put("scene_path", scenePath).put("process", ":godot_runner").toString()
            }

            "stop_scene" -> {
                onStopScene()
                textOutput = JSONObject().put("ok", true).put("stopped", true).toString()
            }

            "reset_starter_project" -> {
                withContext(Dispatchers.IO) { ProjectWorkspace.ensureSeeded(context, forceReset = true) }
                McpState.notifyWorkspaceChanged()
                TerminalLogBuffer.append("[MCP] Starter project reset")
                textOutput = JSONObject().put("ok", true).put("reset", true).toString()
            }

            "get_terminal_logs" -> {
                val tail = TerminalLogBuffer.getTail(args.optInt("lines", 80))
                textOutput = JSONObject().put("count", tail.size).put("lines", JSONArray(tail)).toString()
            }

            "clear_terminal_logs" -> {
                TerminalLogBuffer.clear()
                textOutput = JSONObject().put("ok", true).put("cleared", true).toString()
            }

            "list_captures" -> {
                val files = withContext(Dispatchers.IO) { ProjectWorkspace.listCaptures(context) }
                val arr = JSONArray()
                files.forEach { f -> arr.put(JSONObject().put("name", f.name).put("sizeBytes", f.length()).put("modified", f.lastModified())) }
                textOutput = JSONObject().put("ok", true).put("captures", arr).toString()
            }

            "get_feedback_queue" -> {
                val includeAcked = args.optBoolean("include_acked", false)
                val items = withContext(Dispatchers.IO) { FeedbackQueue.listJson(context, includeAcked) }
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("pendingCount", FeedbackQueue.pendingCount(context))
                    .put("count", items.length())
                    .put("items", items)
                    .toString()
            }

            "get_latest_feedback" -> {
                val reqId = args.optString("id", "").trim()
                val includeAcked = args.optBoolean("include_acked", false)
                val pair = withContext(Dispatchers.IO) {
                    if (reqId.isNotBlank()) FeedbackQueue.getById(context, reqId)
                    else FeedbackQueue.getLatest(context, includeAcked)
                }
                if (pair == null) {
                    textOutput = JSONObject()
                        .put("ok", true)
                        .put("hasFeedback", false)
                        .put("pendingCount", FeedbackQueue.pendingCount(context))
                        .put("message", "No feedback captures in queue.")
                        .toString()
                } else {
                    val (item, pngBytes) = pair
                    val recentErrs = JSONArray()
                    TerminalLogBuffer.getTail(150)
                        .filter { it.contains("ERROR", true) || it.contains(" E/") || it.contains("WARN", true) }
                        .takeLast(15)
                        .forEach { recentErrs.put(it) }
                    val meta = item.toJson()
                        .put("ok", true)
                        .put("hasFeedback", true)
                        .put("pendingCount", FeedbackQueue.pendingCount(context))
                        .put("recentTerminalErrors", recentErrs)
                    extraImage = JSONObject()
                        .put("type", "image")
                        .put("data", Base64.encodeToString(pngBytes, Base64.NO_WRAP))
                        .put("mimeType", "image/png")
                    textOutput = meta.toString()
                }
            }

            "ack_feedback" -> {
                val id = args.optString("id", "").trim()
                if (id.isBlank()) throw IllegalArgumentException("Missing required argument: id")
                val ok = withContext(Dispatchers.IO) { FeedbackQueue.ack(context, id) }
                val remaining = FeedbackQueue.pendingCount(context)
                McpState.update { it.copy(pendingFeedbackCount = remaining) }
                TerminalLogBuffer.append("[Feedback] Acked $id -> $ok ($remaining pending)")
                textOutput = JSONObject().put("ok", ok).put("id", id).put("pendingCount", remaining).toString()
            }

            "navigate_tab" -> {
                val tabIndex = parseTabIndex(args.optString("tab", ""))
                    ?: throw IllegalArgumentException("Unknown tab (use: mcp, editor, viewer, terminal or 0-3)")
                McpState.update { it.copy(requestedTab = tabIndex) }
                textOutput = JSONObject().put("ok", true).put("tabIndex", tabIndex).put("tab", tabName(tabIndex)).toString()
            }

            "capture_app_screen" -> {
                val rawTab = args.optString("tab", "")
                if (rawTab.isNotBlank()) {
                    val tabIndex = parseTabIndex(rawTab)
                        ?: throw IllegalArgumentException("Unknown tab (use: mcp, editor, viewer, terminal or 0-3)")
                    McpState.update { it.copy(requestedTab = tabIndex) }
                    delay(args.optLong("delay_ms", 450L).coerceIn(100L, 3000L))
                }
                val bytes = AppScreenCapture.capturePngBytes(context)
                if (bytes != null && bytes.isNotEmpty()) {
                    extraImage = JSONObject()
                        .put("type", "image")
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        .put("mimeType", "image/png")
                    textOutput = JSONObject()
                        .put("ok", true)
                        .put("source", "MainActivity")
                        .put("tab", rawTab.ifBlank { "current" })
                        .put("bytes", bytes.size)
                        .put("mimeType", "image/png")
                        .toString()
                } else {
                    isError = true
                    textOutput = JSONObject()
                        .put("ok", false)
                        .put("error", "VibeGodot MainActivity is not visible in foreground. Bring the app to front (or use capture_viewport while Godot is running).")
                        .toString()
                }
            }

            "capture_viewport" -> {
                val file = ProjectWorkspace.viewportFile(context)
                val reqFlag = ProjectWorkspace.captureRequestFile(context)
                val previousTimestamp = file.lastModified()
                withContext(Dispatchers.IO) { reqFlag.writeText(System.currentTimeMillis().toString(), Charsets.UTF_8) }
                onRequestViewportCapture()

                var captured = false
                repeat(20) {
                    delay(150L)
                    if (file.exists() && file.length() > 0L && file.lastModified() > previousTimestamp) {
                        captured = true
                        return@repeat
                    }
                }
                if (captured || (file.exists() && file.length() > 0L)) {
                    val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                    val ageMs = (System.currentTimeMillis() - file.lastModified()).coerceAtLeast(0L)
                    extraImage = JSONObject()
                        .put("type", "image")
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        .put("mimeType", "image/png")
                    val meta = JSONObject()
                        .put("ok", true)
                        .put("freshCapture", captured)
                        .put("lastCaptureAgeMs", ageMs)
                        .put("isGodotRunning", McpState.state.value.isGodotRunning)
                        .put("bytes", bytes.size)
                        .put("mimeType", "image/png")
                    if (!captured) meta.put("warning", "stale_cached_frame")
                    textOutput = meta.toString()
                } else {
                    isError = true
                    textOutput = JSONObject().put("ok", false).put("error", "No viewport screenshot available yet.").toString()
                }
            }

            // Live VibeBridge runtime tools (127.0.0.1:8766)
            "runtime_scene_tree" -> {
                val res = sendBridgeCommand(JSONObject().put("cmd", "scene_tree"))
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }
            "runtime_stats" -> {
                val res = sendBridgeCommand(JSONObject().put("cmd", "stats"))
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }
            "runtime_get_node" -> {
                val payload = JSONObject()
                    .put("cmd", "get_node")
                    .put("path", args.optString("path", "."))
                    .put("prop", args.optString("prop", ""))
                val res = sendBridgeCommand(payload)
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }
            "runtime_set_node" -> {
                val payload = JSONObject()
                    .put("cmd", "set_node")
                    .put("path", args.optString("path", ""))
                    .put("prop", args.optString("prop", ""))
                if (args.has("value")) payload.put("value", args.get("value"))
                val res = sendBridgeCommand(payload)
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }
            "runtime_move_camera" -> {
                val payload = JSONObject().put("cmd", "move_camera")
                args.optJSONArray("position")?.let { payload.put("position", it) }
                args.optJSONArray("look_at")?.let { payload.put("look_at", it) }
                args.optJSONArray("rotation_deg")?.let { payload.put("rotation_deg", it) }
                val res = sendBridgeCommand(payload)
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }
            "runtime_eval" -> {
                val payload = JSONObject()
                    .put("cmd", "eval")
                    .put("code", args.optString("code", ""))
                val res = sendBridgeCommand(payload)
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            // Native offline 3D Sculpting Engine tools
            "sculpt_create", "sculpt_add_part", "sculpt_brush", "sculpt_op",
            "sculpt_undo", "sculpt_redo", "sculpt_info", "sculpt_export" -> {
                val res = withContext(Dispatchers.Default) { executeSculptAction(name, args) }
                isError = !res.optBoolean("ok", true)
                textOutput = res.toString()
            }

            "run_sandbox" -> {
                val mode = args.optString("mode", "character").trim().lowercase()
                val rawAsset = args.optString("asset_path", "").trim()
                val assetRes = if (rawAsset.isNotBlank()) {
                    "res://${ProjectWorkspace.normalizeRelativePath(rawAsset)}"
                } else ""
                val session = JSONObject()
                    .put("mode", mode)
                    .put("asset_path", assetRes)
                if (args.has("engine")) session.put("engine", args.optString("engine", "arcade_default"))
                args.optJSONObject("physics")?.let { session.put("physics", it) }
                withContext(Dispatchers.IO) {
                    ProjectWorkspace.writeTextFile(context, "data/sandbox_session.json", session.toString(2))
                }
                val scene = "res://scenes/sandbox/test_arena.tscn"
                McpState.update { it.copy(activeScene = scene) }
                TerminalLogBuffer.append("[Sandbox] Launching $mode lab (asset=${assetRes.ifBlank { "default" }})")
                onRunScene(scene)
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("scene", scene)
                    .put("mode", mode)
                    .put("asset_path", assetRes)
                    .toString()
            }

            "runtime_get_physics" -> {
                val res = sendBridgeCommand(JSONObject().put("cmd", "get_physics"))
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            "runtime_set_physics" -> {
                val paramsObj = args.optJSONObject("params") ?: JSONObject(args.toString())
                paramsObj.remove("save_preset")
                if (args.optBoolean("save_preset", false)) {
                    withContext(Dispatchers.IO) {
                        val existing = runCatching {
                            JSONObject(ProjectWorkspace.readTextFile(context, "data/physics_presets.json"))
                        }.getOrDefault(JSONObject())
                        val keys = paramsObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = paramsObj.get(k)
                            if (v is JSONObject && existing.optJSONObject(k) != null) {
                                val target = existing.getJSONObject(k)
                                val subKeys = v.keys()
                                while (subKeys.hasNext()) {
                                    val sk = subKeys.next()
                                    target.put(sk, v.get(sk))
                                }
                            } else {
                                existing.put(k, v)
                            }
                        }
                        ProjectWorkspace.writeTextFile(context, "data/physics_presets.json", existing.toString(2))
                    }
                    McpState.notifyWorkspaceChanged()
                }
                val res = sendBridgeCommand(JSONObject().put("cmd", "set_physics").put("params", paramsObj))
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            "runtime_get_skeleton" -> {
                val res = sendBridgeCommand(
                    JSONObject()
                        .put("cmd", "get_skeleton")
                        .put("path", args.optString("path", ""))
                )
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            "runtime_set_bone" -> {
                val payload = JSONObject()
                    .put("cmd", "set_bone")
                    .put("path", args.optString("path", ""))
                    .put("bone", args.optString("bone", ""))
                if (args.has("bone_index")) payload.put("bone_index", args.optInt("bone_index", -1))
                args.optJSONArray("position")?.let { payload.put("position", it) }
                args.optJSONArray("rotation_deg")?.let { payload.put("rotation_deg", it) }
                args.optJSONArray("scale")?.let { payload.put("scale", it) }
                val res = sendBridgeCommand(payload)
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            "runtime_play_anim" -> {
                val payload = JSONObject()
                    .put("cmd", "play_anim")
                    .put("path", args.optString("path", ""))
                    .put("animation", args.optString("animation", ""))
                    .put("action", args.optString("action", "play"))
                if (args.has("speed")) payload.put("speed", args.optDouble("speed", 1.0))
                if (args.has("seek")) payload.put("seek", args.optDouble("seek", 0.0))
                val res = sendBridgeCommand(payload)
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            "get_agent_messages" -> {
                val unreadOnly = args.optBoolean("unread_only", true)
                val includeImage = args.optBoolean("include_image", true)
                val limit = args.optInt("limit", 20).coerceIn(1, 60)
                val msgs = AgentChatQueue.list(context, unreadOnly = unreadOnly, limit = limit)
                val arr = JSONArray()
                msgs.forEach { arr.put(it.toJson()) }
                if (includeImage) {
                    val lastWithImg = msgs.lastOrNull { it.hasImage }
                    if (lastWithImg != null) {
                        val f = AgentChatQueue.readPngFile(context, lastWithImg.id)
                        if (f != null) {
                            val bytes = withContext(Dispatchers.IO) { f.readBytes() }
                            extraImage = JSONObject()
                                .put("type", "image")
                                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                                .put("mimeType", "image/png")
                        }
                    }
                }
                if (args.optBoolean("mark_read", false)) {
                    AgentChatQueue.markUserMessagesRead(context, msgs.map { it.id }.toSet())
                }
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("count", msgs.size)
                    .put("pendingUserCount", AgentChatQueue.pendingUserCount(context))
                    .put("messages", arr)
                    .toString()
            }

            "reply_to_agent_chat" -> {
                val msgText = args.optString("text", "").trim()
                if (msgText.isBlank()) throw IllegalArgumentException("Missing required argument: text")
                val status = args.optString("status", "applied")
                val reply = AgentChatQueue.postAgentReply(context, msgText, status)
                if (args.optBoolean("mark_user_read", true)) {
                    AgentChatQueue.markUserMessagesRead(context)
                }
                TerminalLogBuffer.append("[Chat] AI reply: $msgText")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("reply", reply.toJson())
                    .toString()
            }

            // Pure-Rust hard-surface CAD engine (Forma / Sculta)
            "sculta_status" -> {
                textOutput = ScultaRunner.statusJson(context).toString()
            }

            "sculta_eval" -> {
                val script = args.optString("script", "").trim()
                if (script.isBlank()) throw IllegalArgumentException("Missing required argument: script")
                val rawOut = args.optString("output_path", "sculta_model.glb")
                val rel = ProjectWorkspace.resolveCategoryPath(args.optString("category", "prop"), rawOut)
                val targetFile = ProjectWorkspace.resolveSafePath(context, rel)
                val strict = args.optBoolean("strict", true)
                val renderPreview = args.optBoolean("render_preview", false)
                val evalRes = withContext(Dispatchers.IO) {
                    ScultaRunner.evalScript(context, script, targetFile, strict, renderPreview)
                }
                if (evalRes.ok) {
                    McpState.notifyWorkspaceChanged()
                    if (args.optBoolean("preview", false)) {
                        McpState.requestModelPreview("res://$rel")
                    }
                    TerminalLogBuffer.append("[Sculta] Built res://$rel (${targetFile.length()} bytes, ${evalRes.durationMs}ms)")
                } else {
                    isError = true
                    TerminalLogBuffer.append("[Sculta] ERROR: ${evalRes.stderr.ifBlank { evalRes.stdout }}")
                }
                if (evalRes.renderPngBytes != null) {
                    extraImage = JSONObject()
                        .put("type", "image")
                        .put("data", ScultaRunner.encodePngBase64(evalRes.renderPngBytes))
                        .put("mimeType", "image/png")
                }
                textOutput = JSONObject()
                    .put("ok", evalRes.ok)
                    .put("path", "res://$rel")
                    .put("bytes", if (evalRes.ok) targetFile.length() else 0L)
                    .put("durationMs", evalRes.durationMs)
                    .put("exitCode", evalRes.exitCode)
                    .put("stdout", evalRes.stdout)
                    .put("stderr", evalRes.stderr)
                    .toString()
            }

            "sculta_inspect" -> {
                val path = args.optString("path", "").trim()
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val target = ProjectWorkspace.resolveSafePath(context, path)
                val res = withContext(Dispatchers.IO) { ScultaRunner.inspectMesh(context, target) }
                isError = !res.optBoolean("ok", false)
                textOutput = res.toString()
            }

            "sculpt_batch" -> {
                val ops = args.optJSONArray("ops")
                    ?: throw IllegalArgumentException("Missing required argument: ops (array of {tool, args})")
                val results = JSONArray()
                var failed = false
                withContext(Dispatchers.Default) {
                    for (i in 0 until ops.length()) {
                        val step = ops.optJSONObject(i) ?: continue
                        val tool = step.optString("tool", step.optString("op", "")).trim()
                        val stepArgs = step.optJSONObject("args") ?: step
                        val normalizedTool = if (tool.startsWith("sculpt_")) tool else "sculpt_$tool"
                        val stepRes = try {
                            executeSculptAction(normalizedTool, stepArgs)
                        } catch (e: Exception) {
                            failed = true
                            JSONObject().put("ok", false).put("step", i).put("tool", normalizedTool)
                                .put("error", e.message ?: e.javaClass.simpleName)
                        }
                        results.put(stepRes)
                        if (failed) break
                    }
                }
                val finalInfo = SculptEngine.infoJson()
                McpState.notifySculptChanged()
                isError = failed
                textOutput = JSONObject()
                    .put("ok", !failed)
                    .put("stepsExecuted", results.length())
                    .put("model", finalInfo)
                    .put("lastResult", results.optJSONObject(results.length() - 1) ?: JSONObject.NULL)
                    .toString()
            }

            else -> {
                isError = true
                textOutput = "Unknown tool: $name"
            }
        }

        val contentArray = JSONArray().put(JSONObject().put("type", "text").put("text", textOutput))
        if (extraImage != null) contentArray.put(extraImage)
        return JSONObject().put("content", contentArray).put("isError", isError)
    }

    private fun buildToolDefinitions(): JSONArray {
        return JSONArray()
            .put(toolDef("write_file", "Write a UTF-8 text file (auto-snapshots previous content).", JSONObject()
                .put("path", prop("string", "Relative or res:// path."))
                .put("content", prop("string", "UTF-8 content.")), listOf("path", "content")))
            .put(toolDef("write_gdscript", "Write a GDScript (.gd) file.", JSONObject()
                .put("path", prop("string", "GDScript path."))
                .put("content", prop("string", "Source code.")), listOf("path", "content")))
            .put(toolDef("read_file", "Read a UTF-8 text file.", JSONObject()
                .put("path", prop("string", "File path.")), listOf("path")))
            .put(toolDef("delete_file", "Delete a file or directory (auto-snapshots files).", JSONObject()
                .put("path", prop("string", "Path to delete.")), listOf("path")))
            .put(toolDef("rename_or_move_file", "Rename or move a file inside the active project.", JSONObject()
                .put("from_path", prop("string", "Source path."))
                .put("to_path", prop("string", "Destination path.")), listOf("from_path", "to_path")))
            .put(toolDef("search_project_files", "Case-insensitive text search across project files.", JSONObject()
                .put("query", prop("string", "Search query."))
                .put("dir", prop("string", "Optional subdirectory.")), listOf("query")))
            .put(toolDef("upload_asset", "Upload Base64-encoded binary asset (GLB, OBJ, PNG, JPG). Set optimize=true to resize/compress images. Use category to auto-route into Godot folders.", JSONObject()
                .put("path", prop("string", "Target path or filename."))
                .put("category", prop("string", "Optional Godot folder category: character|vehicle|prop|env|texture|audio|shader|script|scene|data."))
                .put("base64", prop("string", "Base64 bytes."))
                .put("optimize", prop("boolean", "Resize/compress JPG or PNG on upload (default false)."))
                .put("max_size", prop("integer", "Max dimension when optimize=true (default 512, 128..2048)."))
                .put("quality", prop("integer", "JPEG quality when optimize=true (default 86, 40..98).")), listOf("path", "base64")))
            .put(toolDef("list_project_files", "List files inside the active project.", JSONObject()
                .put("dir", prop("string", "Optional directory.")), emptyList()))
            .put(toolDef("get_app_guide", "Read VibeGodot architecture, workflows, schemas, or HQ open-world map playbook.", JSONObject()
                .put("topic", prop("string", "overview, workflows, schemas, open_world, or all.")), emptyList()))
            .put(toolDef("get_ui_map", "Return structured map of VibeGodot's 4 tabs, buttons, state, and endpoints.", JSONObject(), emptyList()))
            .put(toolDef("get_project_info", "Return active project summary, assets, and runner status.", JSONObject(), emptyList()))
            .put(toolDef("list_projects", "List all Godot projects stored on-device.", JSONObject(), emptyList()))
            .put(toolDef("create_project", "Create and switch to a new starter-seeded project.", JSONObject()
                .put("name", prop("string", "Project name.")), listOf("name")))
            .put(toolDef("switch_project", "Switch the active Godot project.", JSONObject()
                .put("slug", prop("string", "Project slug.")), listOf("slug")))
            .put(toolDef("delete_project", "Delete a project (refuses deleting the last project).", JSONObject()
                .put("slug", prop("string", "Project slug.")), listOf("slug")))
            .put(toolDef("validate_project", "Run offline checks on project.godot, .tscn, level.json, and .gd files.", JSONObject(), emptyList()))
            .put(toolDef("list_snapshots", "List automatic pre-write file snapshots for rollback.", JSONObject(), emptyList()))
            .put(toolDef("rollback_snapshot", "Restore a file from a snapshot id (or latest).", JSONObject()
                .put("id", prop("string", "Optional snapshot id."))
                .put("path", prop("string", "Optional relative path if id omitted.")), emptyList()))
            .put(toolDef("inspect_model", "Parse GLB v2 or OBJ and return bounds, verts, tris, mesh/material names.", JSONObject()
                .put("path", prop("string", "Model path.")), listOf("path")))
            .put(toolDef("preview_model", "Open Tab 3 (Viewer) showing a workspace GLB/OBJ model.", JSONObject()
                .put("path", prop("string", "Model path.")), listOf("path")))
            .put(toolDef("create_scene", "Create a valid Godot 4.3 .tscn scene.", JSONObject()
                .put("scene_path", prop("string", "Scene path."))
                .put("root_name", prop("string", "Root node name."))
                .put("root_type", prop("string", "Node type."))
                .put("script_path", prop("string", "Optional script path.")), listOf("scene_path")))
            .put(toolDef("update_level_json", "Atomically patch res://level.json.", JSONObject()
                .put("path", prop("string", "Optional JSON path."))
                .put("level_data", prop("object", "Full replacement."))
                .put("spawn_model", prop("object", "Model entry to append."))
                .put("spawn_prop", prop("object", "Prop entry to append."))
                .put("remove_name", prop("string", "Name to remove."))
                .put("camera", prop("object", "Camera config."))
                .put("fog", prop("object", "Fog config."))
                .put("sun_energy", prop("number", "Light energy.")), emptyList()))
            .put(toolDef("run_scene", "Launch :godot_runner with incremental PCK v2 packing.", JSONObject()
                .put("scene_path", prop("string", "Scene path.")), listOf("scene_path")))
            .put(toolDef("stop_scene", "Force-stop the running :godot_runner process.", JSONObject(), emptyList()))
            .put(toolDef("reset_starter_project", "Reset active project back to starter template.", JSONObject(), emptyList()))
            .put(toolDef("get_terminal_logs", "Read trailing logcat lines.", JSONObject()
                .put("lines", prop("integer", "Number of lines.")), emptyList()))
            .put(toolDef("clear_terminal_logs", "Clear the terminal log buffer.", JSONObject(), emptyList()))
            .put(toolDef("list_captures", "List saved viewport screenshot history.", JSONObject(), emptyList()))
            .put(toolDef("get_feedback_queue", "List user-captured in-run feedback reports (screenshot metadata, notes, camera, stats).", JSONObject()
                .put("include_acked", prop("boolean", "Include acknowledged items (default false).")), emptyList()))
            .put(toolDef("get_latest_feedback", "Fetch the latest user feedback capture (or specific id) with PNG image, note, camera, stats, and recent errors.", JSONObject()
                .put("id", prop("string", "Optional feedback id (e.g. fb_173...)."))
                .put("include_acked", prop("boolean", "Allow returning an acknowledged report if no pending ones exist.")), emptyList()))
            .put(toolDef("ack_feedback", "Mark a user feedback capture as handled/acknowledged.", JSONObject()
                .put("id", prop("string", "Feedback id to acknowledge.")), listOf("id")))
            .put(toolDef("navigate_tab", "Switch the visible VibeGodot UI tab (mcp, editor, viewer, terminal).", JSONObject()
                .put("tab", prop("string", "Target tab name or index: mcp|0, editor|1, viewer|2, terminal|3.")), listOf("tab")))
            .put(toolDef("capture_app_screen", "Capture a PNG screenshot of any VibeGodot UI tab (including GLES3 SurfaceView).", JSONObject()
                .put("tab", prop("string", "Optional tab to navigate to before capturing (mcp, editor, viewer, terminal)."))
                .put("delay_ms", prop("integer", "Wait time after switching tab (default 450 ms).")), emptyList()))
            .put(toolDef("capture_viewport", "Capture a PNG screenshot from Godot SurfaceView.", JSONObject(), emptyList()))
            .put(toolDef("runtime_scene_tree", "Query the live scene tree from running Godot (via VibeBridge).", JSONObject(), emptyList()))
            .put(toolDef("runtime_stats", "Read live FPS, draw calls, primitives/tris, frame ms, VRAM/memory, node count, and active camera.", JSONObject(), emptyList()))
            .put(toolDef("runtime_get_node", "Inspect a live node transform/property.", JSONObject()
                .put("path", prop("string", "Node path relative to current_scene."))
                .put("prop", prop("string", "Optional property name.")), listOf("path")))
            .put(toolDef("runtime_set_node", "Modify a live node property without restarting Godot.", JSONObject()
                .put("path", prop("string", "Node path relative to current_scene."))
                .put("prop", prop("string", "Property name."))
                .put("value", prop("object", "New value (number/bool/string/array).")), listOf("path", "prop")))
            .put(toolDef("runtime_move_camera", "Move and aim the active Camera3D live.", JSONObject()
                .put("position", prop("array", "[x, y, z]"))
                .put("look_at", prop("array", "[x, y, z]"))
                .put("rotation_deg", prop("array", "[x, y, z]")), emptyList()))
            .put(toolDef("runtime_eval", "Evaluate a GDScript Expression against (root, tree, cam).", JSONObject()
                .put("code", prop("string", "Expression string.")), listOf("code")))
            .put(toolDef("sculpt_create", "Start a new offline 3D sculpt mesh (sphere, icosphere, box, cylinder, cone, torus, capsule, plane, lathe, tube) and sync live to Tab 3.", JSONObject()
                .put("name", prop("string", "Model name."))
                .put("primitive", prop("string", "sphere|icosphere|box|cylinder|cone|torus|capsule|plane|lathe|tube"))
                .put("size", prop("number", "Uniform size (default 1.0)."))
                .put("radius", prop("number", "Radius for sphere/cylinder/cone/capsule/tube."))
                .put("height", prop("number", "Height for cylinder/cone/capsule."))
                .put("segments", prop("integer", "Radial segments (default 24)."))
                .put("rings", prop("integer", "Ring count (default 16)."))
                .put("subdivisions", prop("integer", "Subdivisions for icosphere (0..4) or box/plane."))
                .put("profile", prop("array", "For lathe: [[r, y], ...] profile points."))
                .put("pts", prop("array", "For tube: [[x, y, z], ...] spine points."))
                .put("radii", prop("array", "For tube: [r0, r1, ...] radii per point."))
                .put("material_name", prop("string", "Material name."))
                .put("color", prop("string", "Hex base color, e.g. #8B5A2B."))
                .put("metallic", prop("number", "0..1 metallic factor."))
                .put("roughness", prop("number", "0..1 roughness factor."))
                .put("emissive", prop("string", "Optional emissive hex color."))
                .put("emissive_strength", prop("number", "0..1 emissive intensity.")), listOf("primitive")))
            .put(toolDef("sculpt_add_part", "Add a transformed multi-material primitive, lathe profile, or tube into the active sculpt model.", JSONObject()
                .put("primitive", prop("string", "sphere|icosphere|box|cylinder|cone|torus|capsule|plane|lathe|tube"))
                .put("position", prop("array", "[x, y, z] translation."))
                .put("rotation_deg", prop("array", "[rx, ry, rz] degrees."))
                .put("scale", prop("array", "[sx, sy, sz] scale."))
                .put("size", prop("number", "Uniform size."))
                .put("radius", prop("number", "Radius."))
                .put("radius_top", prop("number", "Top radius for cylinder."))
                .put("radius_bottom", prop("number", "Bottom radius for cylinder."))
                .put("major_radius", prop("number", "Torus major radius."))
                .put("minor_radius", prop("number", "Torus minor radius."))
                .put("height", prop("number", "Height."))
                .put("segments", prop("integer", "Segments."))
                .put("rings", prop("integer", "Rings."))
                .put("subdivisions", prop("integer", "Subdivisions."))
                .put("cap", prop("boolean", "Cap cylinder/lathe ends (default true)."))
                .put("profile", prop("array", "For lathe: [[r, y], ...]."))
                .put("pts", prop("array", "For tube: [[x, y, z], ...]."))
                .put("radii", prop("array", "For tube: [r0, r1, ...]."))
                .put("material_name", prop("string", "PBR material name (creates or reuses)."))
                .put("color", prop("string", "Hex base color."))
                .put("metallic", prop("number", "0..1 metallic factor."))
                .put("roughness", prop("number", "0..1 roughness factor."))
                .put("emissive", prop("string", "Optional emissive hex color."))
                .put("emissive_strength", prop("number", "0..1 emissive intensity."))
                .put("alpha", prop("number", "0..1 opacity."))
                .put("double_sided", prop("boolean", "Enable double-sided rendering.")), listOf("primitive")))
            .put(toolDef("sculpt_brush", "Apply a 3D sculpt brush stroke with smooth falloff and optional XYZ mirror symmetry.", JSONObject()
                .put("brush", prop("string", "inflate|deflate|push|grab|smooth|flatten|pinch|crease|clay"))
                .put("center", prop("array", "[x, y, z] stroke center."))
                .put("radius", prop("number", "Brush radius."))
                .put("strength", prop("number", "Brush strength (-2..2, default 0.5)."))
                .put("direction", prop("array", "[dx, dy, dz] for push/grab."))
                .put("symmetry_x", prop("boolean", "Mirror across X axis."))
                .put("symmetry_y", prop("boolean", "Mirror across Y axis."))
                .put("symmetry_z", prop("boolean", "Mirror across Z axis.")), listOf("brush", "center")))
            .put(toolDef("sculpt_op", "Run a global mesh operation on the active sculpt model.", JSONObject()
                .put("op", prop("string", "subdivide|noise_displace|smooth_all|auto_ground|center|scale|translate|rotate|set_material|recompute_normals|rename"))
                .put("params", prop("object", "Operation parameters (e.g. amplitude/frequency/octaves/seed, iterations/factor, ground_y, value, material_name/color/metallic/roughness).")), listOf("op")))
            .put(toolDef("sculpt_batch", "Execute multiple sculpt steps in ONE MCP call (great for building detailed multi-part GLBs quickly).", JSONObject()
                .put("ops", prop("array", "Ordered list of {tool: \"create|add_part|brush|op|export\", args: {...}}.")), listOf("ops")))
            .put(toolDef("sculpt_undo", "Undo the last sculpt step.", JSONObject(), emptyList()))
            .put(toolDef("sculpt_redo", "Redo the previously undone sculpt step.", JSONObject(), emptyList()))
            .put(toolDef("sculpt_info", "Inspect current sculpt vertex/triangle count, bounds, materials, and undo depth.", JSONObject(), emptyList()))
            .put(toolDef("sculpt_export", "Export active sculpt model as multi-material GLB v2 (default) or OBJ into res://assets/ (or category subfolder).", JSONObject()
                .put("path", prop("string", "Output path or filename (e.g. dragon_pillar.glb)."))
                .put("category", prop("string", "Optional Godot folder category: character|vehicle|prop|env."))
                .put("format", prop("string", "glb (default) or obj."))
                .put("preview", prop("boolean", "Open Tab 3 viewer on exported file (default false).")), listOf("path")))
            .put(toolDef("run_sandbox", "Launch the isolated Sandbox Test Lab (character movement, vehicle crash arena, or prop scale studio).", JSONObject()
                .put("mode", prop("string", "character|vehicle|prop"))
                .put("asset_path", prop("string", "Optional res:// path to GLB/OBJ model to load inside the lab."))
                .put("engine", prop("string", "Optional physics engine profile: arcade_default|low_grav_wuxia|heavy_sim or custom."))
                .put("physics", prop("object", "Optional live physics override dictionary.")), listOf("mode")))
            .put(toolDef("runtime_get_physics", "Read live global world, character, vehicle, active_engine, and custom_sliders physics state.", JSONObject(), emptyList()))
            .put(toolDef("runtime_set_physics", "Edit ANY physics param live (gravity, time_scale, move_speed, jump_velocity, engine_force, tire_grip, mass, active_engine, custom_sliders). Set save_preset=true to persist.", JSONObject()
                .put("params", prop("object", "Nested patch object (world/character/vehicle/active_engine/custom_sliders)."))
                .put("save_preset", prop("boolean", "Also save changes into res://data/physics_presets.json (default false).")), listOf("params")))
            .put(toolDef("runtime_get_skeleton", "Inspect Skeleton3D bones (name, index, parent, pos, rot_deg) and AnimationPlayer animations on a loaded GLB.", JSONObject()
                .put("path", prop("string", "Optional node path hint.")), emptyList()))
            .put(toolDef("runtime_set_bone", "Edit a live Skeleton3D bone pose (position, rotation_deg, scale) without restarting Godot.", JSONObject()
                .put("path", prop("string", "Optional node path hint."))
                .put("bone", prop("string", "Bone name."))
                .put("bone_index", prop("integer", "Alternative bone index."))
                .put("position", prop("array", "[x, y, z]"))
                .put("rotation_deg", prop("array", "[rx, ry, rz] degrees."))
                .put("scale", prop("array", "[sx, sy, sz]")), emptyList()))
            .put(toolDef("runtime_play_anim", "Control AnimationPlayer live (play/pause/stop/speed/seek).", JSONObject()
                .put("path", prop("string", "Optional node path hint."))
                .put("animation", prop("string", "Animation name."))
                .put("action", prop("string", "play|pause|stop (default play)."))
                .put("speed", prop("number", "Playback speed scale."))
                .put("seek", prop("number", "Seek timestamp in seconds.")), emptyList()))
            .put(toolDef("get_agent_messages", "Read user messages sent from the collapsible in-run LAB CHAT sidebar (plus optional attached screenshot, camera, stats).", JSONObject()
                .put("unread_only", prop("boolean", "Only return pending unread user messages (default true)."))
                .put("include_image", prop("boolean", "Include latest attached PNG if present (default true)."))
                .put("mark_read", prop("boolean", "Mark returned messages read (default false)."))
                .put("limit", prop("integer", "Max messages (default 20).")), emptyList()))
            .put(toolDef("reply_to_agent_chat", "Send a reply directly back into the user's in-run LAB CHAT sidebar.", JSONObject()
                .put("text", prop("string", "Short clear status/fix message."))
                .put("status", prop("string", "applied|info|warning (default applied)."))
                .put("mark_user_read", prop("boolean", "Mark pending user messages as read (default true).")), listOf("text")))
            .put(toolDef("sculta_status", "Check if the pure-Rust Forma/Sculta CAD engine (libsculta.so) is bundled and report its version.", JSONObject(), emptyList()))
            .put(toolDef("sculta_eval", "Run a declarative Sculta-Pipe CAD script (Booleans, cuts, bevels, shells, lofts) and export a watertight GLB v2.", JSONObject()
                .put("script", prop("string", "Sculta-Pipe source code (e.g. box(4,2,0.4) | cut(cyl(0.5,1)))."))
                .put("output_path", prop("string", "Filename or res:// path (default sculta_model.glb)."))
                .put("category", prop("string", "Godot folder category: character|vehicle|prop|env (default prop)."))
                .put("strict", prop("boolean", "Enforce manifold geometry (default true)."))
                .put("render_preview", prop("boolean", "Attach zero-GPU 4-view studio PNG render (default false)."))
                .put("preview", prop("boolean", "Open Tab 3 viewer on exported file (default false).")), listOf("script")))
            .put(toolDef("sculta_inspect", "Run Sculta geometric feature/manifold inspection on a workspace mesh.", JSONObject()
                .put("path", prop("string", "Workspace GLB/OBJ/STL path.")), listOf("path")))
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun toolDef(name: String, description: String, props: JSONObject, required: List<String>): JSONObject {
        val reqArr = JSONArray()
        required.forEach { reqArr.put(it) }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props).put("required", reqArr))
    }

    private fun executeSculptAction(name: String, args: JSONObject): JSONObject {
        val result = when (name) {
            "sculpt_create" -> SculptEngine.create(
                name = args.optString("name", "SculptModel"),
                primitive = args.optString("primitive", "icosphere"),
                args = args
            )
            "sculpt_add_part" -> SculptEngine.addPart(
                primitive = args.optString("primitive", "sphere"),
                args = args
            )
            "sculpt_brush" -> {
                val brush = SculptBrush.fromId(args.optString("brush", "inflate"))
                val center = SculptEngine.readVec3(args.optJSONArray("center"), 0f, 0f, 0f)
                val radius = args.optDouble("radius", 0.35).toFloat()
                val strength = args.optDouble("strength", 0.5).toFloat()
                val dir = args.optJSONArray("direction")?.let { SculptEngine.readVec3(it, 0f, 1f, 0f) }
                SculptEngine.applyBrush(
                    brush = brush,
                    center = center,
                    radius = radius,
                    strength = strength,
                    direction = dir,
                    symmetryX = args.optBoolean("symmetry_x", false),
                    symmetryY = args.optBoolean("symmetry_y", false),
                    symmetryZ = args.optBoolean("symmetry_z", false),
                    recordUndo = true
                )
            }
            "sculpt_op" -> {
                val op = args.optString("op", "")
                val params = args.optJSONObject("params") ?: args
                SculptEngine.applyOp(op, params)
            }
            "sculpt_undo" -> SculptEngine.undo()
            "sculpt_redo" -> SculptEngine.redo()
            "sculpt_info" -> SculptEngine.infoJson()
            "sculpt_export" -> {
                val rawPath = args.optString("path", "res://assets/models/props/sculpt_model.glb")
                val fmt = args.optString("format", rawPath.substringAfterLast('.', "glb")).lowercase()
                val normalizedPath = if (rawPath.endsWith(".glb", true) || rawPath.endsWith(".obj", true)) {
                    rawPath
                } else {
                    "$rawPath.$fmt"
                }
                val rel = ProjectWorkspace.resolveCategoryPath(args.optString("category", ""), normalizedPath)
                val file = if (fmt == "obj") {
                    val objText = SculptEngine.exportObjString()
                    ProjectWorkspace.writeTextFile(context, rel, objText)
                } else {
                    val bytes = SculptEngine.exportGlbBytes()
                    ProjectWorkspace.writeBinaryFile(context, rel, bytes)
                }
                val sizeBytes = file.length()
                val info = SculptEngine.infoJson()
                McpState.notifyWorkspaceChanged()
                if (args.optBoolean("preview", false)) {
                    McpState.requestModelPreview("res://$rel")
                }
                TerminalLogBuffer.append("[Sculpt] Exported res://$rel ($sizeBytes bytes, ${info.optInt("triangleCount")} tris)")
                JSONObject()
                    .put("ok", true)
                    .put("path", "res://$rel")
                    .put("format", fmt)
                    .put("bytes", sizeBytes)
                    .put("vertexCount", info.optInt("vertexCount"))
                    .put("triangleCount", info.optInt("triangleCount"))
            }
            else -> throw IllegalArgumentException("Unknown sculpt tool: $name")
        }
        if (name != "sculpt_info") {
            McpState.notifySculptChanged()
        }
        return result
    }

    private fun parseTabIndex(raw: String): Int? = when (raw.trim().lowercase()) {
        "0", "mcp", "control", "server" -> 0
        "1", "editor", "script", "code" -> 1
        "2", "viewer", "model", "glb" -> 2
        "3", "terminal", "logs", "log" -> 3
        else -> null
    }

    private fun tabName(index: Int): String = when (index) {
        0 -> "mcp"
        1 -> "editor"
        2 -> "viewer"
        else -> "terminal"
    }

    private fun rpcError(id: Any, code: Int, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        private const val TAG = "VibeGodot"
        private const val BRIDGE_HOST = "127.0.0.1"
        private const val BRIDGE_PORT = 8766
    }
}
