package com.vibegodot.app.mcp

import android.content.Context
import android.util.Base64
import android.util.Log
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
import com.vibegodot.app.viewer.GlbParser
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
                        .put("version", "0.2.0")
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
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "vibegodot-mcp")
                            .put("version", "0.2.0")
                    )

                "ping" -> JSONObject().put("ok", true)

                "tools/list" -> JSONObject().put("tools", buildToolDefinitions())

                "tools/call" -> {
                    val toolName = params.optString("name", "")
                    val arguments = params.optJSONObject("arguments") ?: JSONObject()
                    callTool(toolName, arguments)
                }

                // Direct JSON-RPC method convenience for all tools
                "write_file",
                "write_gdscript",
                "read_file",
                "delete_file",
                "rename_or_move_file",
                "search_project_files",
                "upload_asset",
                "list_project_files",
                "get_project_info",
                "inspect_model",
                "preview_model",
                "create_scene",
                "update_level_json",
                "run_scene",
                "stop_scene",
                "reset_starter_project",
                "get_terminal_logs",
                "clear_terminal_logs",
                "capture_viewport" -> callTool(method, params)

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

    private suspend fun callTool(name: String, args: JSONObject): JSONObject {
        val textOutput: String
        var extraImage: JSONObject? = null
        var isError = false

        when (name) {
            "write_file", "write_gdscript" -> {
                val path = args.optString("path", if (name == "write_gdscript") "MapLoader.gd" else "")
                val content = args.optString("content", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val file = withContext(Dispatchers.IO) {
                    ProjectWorkspace.writeTextFile(context, path, content)
                }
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
                val content = withContext(Dispatchers.IO) {
                    ProjectWorkspace.readTextFile(context, path)
                }
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("content", content)
                    .toString()
            }

            "delete_file" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val deleted = withContext(Dispatchers.IO) {
                    ProjectWorkspace.deleteFile(context, path)
                }
                McpState.notifyWorkspaceChanged()
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                TerminalLogBuffer.append("[MCP] Delete res://$normalized -> $deleted")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("deleted", deleted)
                    .toString()
            }

            "rename_or_move_file" -> {
                val fromPath = args.optString("from_path", "")
                val toPath = args.optString("to_path", "")
                if (fromPath.isBlank() || toPath.isBlank()) {
                    throw IllegalArgumentException("Missing required arguments: from_path, to_path")
                }
                val moved = withContext(Dispatchers.IO) {
                    ProjectWorkspace.renameOrMove(context, fromPath, toPath)
                }
                McpState.notifyWorkspaceChanged()
                val normTo = ProjectWorkspace.normalizeRelativePath(toPath)
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("to_path", "res://$normTo")
                    .put("absolutePath", moved.absolutePath)
                    .toString()
            }

            "search_project_files" -> {
                val query = args.optString("query", "")
                val dir = args.optString("dir", "")
                val matches = withContext(Dispatchers.IO) {
                    ProjectWorkspace.searchFiles(context, query, dir)
                }
                textOutput = JSONObject()
                    .put("query", query)
                    .put("count", matches.length())
                    .put("matches", matches)
                    .toString()
            }

            "upload_asset" -> {
                val path = args.optString("path", "")
                val base64 = args.optString("base64", "")
                if (path.isBlank() || base64.isBlank()) {
                    throw IllegalArgumentException("Missing required arguments: path, base64")
                }
                val (file, size) = withContext(Dispatchers.IO) {
                    ProjectWorkspace.writeBinaryBase64(context, path, base64)
                }
                McpState.notifyWorkspaceChanged()
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                TerminalLogBuffer.append("[MCP] Uploaded asset res://$normalized ($size bytes)")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("absolutePath", file.absolutePath)
                    .put("bytes", size)
                    .toString()
            }

            "list_project_files" -> {
                val dir = args.optString("dir", "")
                val files = withContext(Dispatchers.IO) {
                    ProjectWorkspace.listFiles(context, dir)
                }
                textOutput = JSONObject()
                    .put("dir", dir.ifBlank { "res://" })
                    .put("files", files)
                    .toString()
            }

            "get_project_info" -> {
                val ui = McpState.state.value
                val info = withContext(Dispatchers.IO) {
                    val scenes = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("tscn"))
                    val scripts = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("gd"))
                    val models = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("glb", "gltf", "obj"))
                    val dataFiles = ProjectWorkspace.listRelativeFilesByExtension(context, setOf("json", "tres"))
                    JSONObject()
                        .put("ok", true)
                        .put("version", "0.2.0")
                        .put("workspacePath", ProjectWorkspace.projectDir(context).absolutePath)
                        .put("activeScene", ui.activeScene)
                        .put("isGodotRunning", ui.isGodotRunning)
                        .put("requestCount", ui.requestCount)
                        .put("scenes", JSONArray(scenes.map { "res://$it" }))
                        .put("scripts", JSONArray(scripts.map { "res://$it" }))
                        .put("models", JSONArray(models.map { "res://$it" }))
                        .put("dataFiles", JSONArray(dataFiles.map { "res://$it" }))
                }
                textOutput = info.toString()
            }

            "inspect_model" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val metaJson = withContext(Dispatchers.IO) {
                    val file = ProjectWorkspace.resolveSafePath(context, path)
                    val mesh = GlbParser.parseFile(file)
                    val normalized = ProjectWorkspace.normalizeRelativePath(path)
                    mesh.metadata.toJson(mesh.vertexCount, mesh.triangleCount)
                        .put("ok", true)
                        .put("path", "res://$normalized")
                }
                textOutput = metaJson.toString()
            }

            "preview_model" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) throw IllegalArgumentException("Missing required argument: path")
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                val file = withContext(Dispatchers.IO) {
                    ProjectWorkspace.resolveSafePath(context, normalized)
                }
                if (!file.exists() || !file.isFile) {
                    throw IllegalArgumentException("Model not found: res://$normalized")
                }
                McpState.requestModelPreview(normalized)
                TerminalLogBuffer.append("[MCP] Opening Viewer tab for res://$normalized")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("tab", "viewer")
                    .toString()
            }

            "create_scene" -> {
                val scenePath = args.optString("scene_path", "res://new_scene.tscn")
                val rootName = args.optString("root_name", "SceneRoot").ifBlank { "SceneRoot" }
                val rootType = args.optString("root_type", "Node3D").ifBlank { "Node3D" }
                val scriptPath = args.optString("script_path", "")
                val normScene = ProjectWorkspace.normalizeRelativePath(scenePath)
                val sb = StringBuilder()
                val loadSteps = if (scriptPath.isNotBlank()) 2 else 1
                sb.append("[gd_scene load_steps=$loadSteps format=3]\n\n")
                if (scriptPath.isNotBlank()) {
                    val normScript = ProjectWorkspace.normalizeRelativePath(scriptPath)
                    sb.append("[ext_resource type=\"Script\" path=\"res://$normScript\" id=\"1_script\"]\n\n")
                }
                sb.append("[node name=\"$rootName\" type=\"$rootType\"]\n")
                if (scriptPath.isNotBlank()) {
                    sb.append("script = ExtResource(\"1_script\")\n")
                }
                val file = withContext(Dispatchers.IO) {
                    ProjectWorkspace.writeTextFile(context, normScene, sb.toString())
                }
                McpState.notifyWorkspaceChanged()
                TerminalLogBuffer.append("[MCP] Created scene res://$normScene")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("scene_path", "res://$normScene")
                    .put("absolutePath", file.absolutePath)
                    .toString()
            }

            "update_level_json" -> {
                val normalized = ProjectWorkspace.normalizeRelativePath(args.optString("path", "res://level.json"))
                val updatedJson = withContext(Dispatchers.IO) {
                    val fullReplace = args.optJSONObject("level_data")
                    val level = fullReplace ?: runCatching {
                        JSONObject(ProjectWorkspace.readTextFile(context, normalized))
                    }.getOrElse { JSONObject() }

                    args.optJSONObject("camera")?.let { level.put("camera", it) }
                    args.optJSONObject("fog")?.let { level.put("fog", it) }
                    if (args.has("sun_energy") && !args.isNull("sun_energy")) {
                        level.put("sun_energy", args.getDouble("sun_energy"))
                    }

                    val removeName = args.optString("remove_name", "")
                    if (removeName.isNotBlank()) {
                        for (key in listOf("models", "props")) {
                            val arr = level.optJSONArray(key) ?: continue
                            val kept = JSONArray()
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i)
                                if (obj != null && obj.optString("name", "") != removeName) {
                                    kept.put(obj)
                                }
                            }
                            level.put(key, kept)
                        }
                    }

                    args.optJSONObject("spawn_model")?.let { model ->
                        val arr = level.optJSONArray("models") ?: JSONArray()
                        arr.put(model)
                        level.put("models", arr)
                    }

                    args.optJSONObject("spawn_prop")?.let { prop ->
                        val arr = level.optJSONArray("props") ?: JSONArray()
                        arr.put(prop)
                        level.put("props", arr)
                    }

                    ProjectWorkspace.writeTextFile(context, normalized, level.toString(2) + "\n")
                    level
                }
                McpState.notifyWorkspaceChanged()
                TerminalLogBuffer.append("[MCP] Updated res://$normalized")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("level", updatedJson)
                    .toString()
            }

            "run_scene" -> {
                val scenePath = args.optString("scene_path", "res://main.tscn").ifBlank { "res://main.tscn" }
                McpState.update { it.copy(activeScene = scenePath, isGodotRunning = true) }
                TerminalLogBuffer.append("[MCP] Launching :godot_runner -> $scenePath")
                onRunScene(scenePath)
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("scene_path", scenePath)
                    .put("process", ":godot_runner")
                    .toString()
            }

            "stop_scene" -> {
                onStopScene()
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("stopped", true)
                    .toString()
            }

            "reset_starter_project" -> {
                withContext(Dispatchers.IO) {
                    ProjectWorkspace.ensureSeeded(context, forceReset = true)
                }
                McpState.notifyWorkspaceChanged()
                TerminalLogBuffer.append("[MCP] Starter project reset")
                textOutput = JSONObject().put("ok", true).put("reset", true).toString()
            }

            "get_terminal_logs" -> {
                val lines = args.optInt("lines", 80)
                val tail = TerminalLogBuffer.getTail(lines)
                val arr = JSONArray()
                tail.forEach { arr.put(it) }
                textOutput = JSONObject()
                    .put("count", tail.size)
                    .put("lines", arr)
                    .toString()
            }

            "clear_terminal_logs" -> {
                TerminalLogBuffer.clear()
                textOutput = JSONObject().put("ok", true).put("cleared", true).toString()
            }

            "capture_viewport" -> {
                val file = ProjectWorkspace.viewportFile(context)
                val reqFlag = ProjectWorkspace.captureRequestFile(context)
                val previousTimestamp = file.lastModified()
                withContext(Dispatchers.IO) {
                    reqFlag.writeText(System.currentTimeMillis().toString(), Charsets.UTF_8)
                }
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
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    extraImage = JSONObject()
                        .put("type", "image")
                        .put("data", b64)
                        .put("mimeType", "image/png")
                    textOutput = JSONObject()
                        .put("ok", true)
                        .put("freshCapture", captured)
                        .put("bytes", bytes.size)
                        .put("mimeType", "image/png")
                        .toString()
                } else {
                    isError = true
                    textOutput = JSONObject()
                        .put("ok", false)
                        .put("error", "No viewport screenshot available yet. Launch a scene via run_scene first.")
                        .toString()
                }
            }

            else -> {
                isError = true
                textOutput = "Unknown tool: $name"
            }
        }

        val contentArray = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", textOutput)
        )
        if (extraImage != null) {
            contentArray.put(extraImage)
        }
        return JSONObject()
            .put("content", contentArray)
            .put("isError", isError)
    }

    private fun buildToolDefinitions(): JSONArray {
        return JSONArray()
            .put(toolDef("write_file", "Write a UTF-8 text file into the VibeGodot workspace.", JSONObject()
                .put("path", prop("string", "Relative or res:// path inside project."))
                .put("content", prop("string", "UTF-8 file content.")), listOf("path", "content")))
            .put(toolDef("write_gdscript", "Write a GDScript (.gd) file into the workspace.", JSONObject()
                .put("path", prop("string", "GDScript path, e.g. res://MapLoader.gd"))
                .put("content", prop("string", "GDScript source code.")), listOf("path", "content")))
            .put(toolDef("read_file", "Read a UTF-8 text file from the workspace.", JSONObject()
                .put("path", prop("string", "Relative or res:// path.")), listOf("path")))
            .put(toolDef("delete_file", "Delete a file or directory inside the workspace.", JSONObject()
                .put("path", prop("string", "Relative or res:// path to delete.")), listOf("path")))
            .put(toolDef("rename_or_move_file", "Rename or move a file inside the workspace.", JSONObject()
                .put("from_path", prop("string", "Source path."))
                .put("to_path", prop("string", "Destination path.")), listOf("from_path", "to_path")))
            .put(toolDef("search_project_files", "Case-insensitive text search across project scripts, scenes, and data.", JSONObject()
                .put("query", prop("string", "Search query."))
                .put("dir", prop("string", "Optional subdirectory.")), listOf("query")))
            .put(toolDef("upload_asset", "Upload a Base64-encoded binary asset (GLB, OBJ, PNG, etc.).", JSONObject()
                .put("path", prop("string", "Target path, e.g. res://assets/model.glb"))
                .put("base64", prop("string", "Base64 binary content.")), listOf("path", "base64")))
            .put(toolDef("list_project_files", "List files and directories inside the workspace.", JSONObject()
                .put("dir", prop("string", "Optional relative directory or res:// path.")), emptyList()))
            .put(toolDef("get_project_info", "Return project summary: scenes, scripts, models, active scene, and runner status.", JSONObject(), emptyList()))
            .put(toolDef("inspect_model", "Parse a GLB v2 or OBJ model and return vertex/triangle counts, mesh/material names, and bounds.", JSONObject()
                .put("path", prop("string", "Model path, e.g. res://assets/sculpt.glb")), listOf("path")))
            .put(toolDef("preview_model", "Switch the VibeGodot Viewer tab (Tab 3) to preview a workspace GLB/OBJ model.", JSONObject()
                .put("path", prop("string", "Model path, e.g. res://assets/sculpt.glb")), listOf("path")))
            .put(toolDef("create_scene", "Create a valid Godot 4.3 .tscn scene file with optional attached script.", JSONObject()
                .put("scene_path", prop("string", "Scene path, e.g. res://level2.tscn"))
                .put("root_name", prop("string", "Root node name."))
                .put("root_type", prop("string", "Godot node type, e.g. Node3D, Control, CharacterBody3D."))
                .put("script_path", prop("string", "Optional script path to attach.")), listOf("scene_path")))
            .put(toolDef("update_level_json", "Atomically patch res://level.json (spawn/remove models or props, tune camera, fog, sun).", JSONObject()
                .put("path", prop("string", "Optional JSON path (defaults to res://level.json)."))
                .put("level_data", prop("object", "Optional full replacement level object."))
                .put("spawn_model", prop("object", "Model entry to append: {name, path, position, rotation_deg, scale, auto_ground}."))
                .put("spawn_prop", prop("object", "Primitive prop entry to append: {name, type, position, size, color}."))
                .put("remove_name", prop("string", "Remove any model or prop matching this name."))
                .put("camera", prop("object", "Camera config: {position, look_at or yaw_deg/pitch_deg}."))
                .put("fog", prop("object", "Fog config: {enabled, density, color}."))
                .put("sun_energy", prop("number", "DirectionalLight3D energy.")), emptyList()))
            .put(toolDef("run_scene", "Launch the isolated :godot_runner process for the given scene.", JSONObject()
                .put("scene_path", prop("string", "Scene path, e.g. res://main.tscn")), listOf("scene_path")))
            .put(toolDef("stop_scene", "Force-stop the running :godot_runner process.", JSONObject(), emptyList()))
            .put(toolDef("reset_starter_project", "Reset the workspace back to the starter Godot project.", JSONObject(), emptyList()))
            .put(toolDef("get_terminal_logs", "Retrieve recent Godot runtime logcat output lines.", JSONObject()
                .put("lines", prop("integer", "Number of trailing lines (default 80).")), emptyList()))
            .put(toolDef("clear_terminal_logs", "Clear the in-app terminal log buffer before a fresh test run.", JSONObject(), emptyList()))
            .put(toolDef("capture_viewport", "Capture a PNG screenshot from the active Godot SurfaceView.", JSONObject(), emptyList()))
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun toolDef(
        name: String,
        description: String,
        props: JSONObject,
        required: List<String>
    ): JSONObject {
        val reqArr = JSONArray()
        required.forEach { reqArr.put(it) }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "inputSchema",
                JSONObject()
                    .put("type", "object")
                    .put("properties", props)
                    .put("required", reqArr)
            )
    }

    private fun rpcError(id: Any, code: Int, message: String): JSONObject {
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "error",
                JSONObject()
                    .put("code", code)
                    .put("message", message)
            )
    }

    companion object {
        private const val TAG = "VibeGodot"
    }
}
