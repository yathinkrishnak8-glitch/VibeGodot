package com.vibegodot.app.mcp

import android.content.Context
import android.util.Base64
import android.util.Log
import com.vibegodot.app.core.ProjectWorkspace
import com.vibegodot.app.core.TerminalLogBuffer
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

            // Per JSON-RPC 2.0 / MCP Streamable HTTP: notifications (no id) get 202 Accepted.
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
                            .put("version", "0.1.2")
                    )

                "ping" -> JSONObject().put("ok", true)

                "tools/list" -> JSONObject().put("tools", buildToolDefinitions())

                "tools/call" -> {
                    val toolName = params.optString("name", "")
                    val arguments = params.optJSONObject("arguments") ?: JSONObject()
                    callTool(toolName, arguments)
                }

                // Direct JSON-RPC tool method convenience
                "write_file",
                "write_gdscript",
                "read_file",
                "delete_file",
                "upload_asset",
                "run_scene",
                "get_terminal_logs",
                "capture_viewport",
                "list_project_files" -> callTool(method, params)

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
                if (path.isBlank()) {
                    throw IllegalArgumentException("Missing required argument: path")
                }
                val file = withContext(Dispatchers.IO) {
                    ProjectWorkspace.writeTextFile(context, path, content)
                }
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                val msg = "Wrote ${content.toByteArray(Charsets.UTF_8).size} bytes to res://$normalized"
                TerminalLogBuffer.append("[MCP] $msg")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("absolutePath", file.absolutePath)
                    .put("bytes", content.toByteArray(Charsets.UTF_8).size)
                    .toString()
            }

            "read_file" -> {
                val path = args.optString("path", "")
                if (path.isBlank()) {
                    throw IllegalArgumentException("Missing required argument: path")
                }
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
                if (path.isBlank()) {
                    throw IllegalArgumentException("Missing required argument: path")
                }
                val deleted = withContext(Dispatchers.IO) {
                    ProjectWorkspace.deleteFile(context, path)
                }
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                TerminalLogBuffer.append("[MCP] Delete res://$normalized -> $deleted")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("deleted", deleted)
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
                val normalized = ProjectWorkspace.normalizeRelativePath(path)
                TerminalLogBuffer.append("[MCP] Uploaded asset res://$normalized ($size bytes)")
                textOutput = JSONObject()
                    .put("ok", true)
                    .put("path", "res://$normalized")
                    .put("absolutePath", file.absolutePath)
                    .put("bytes", size)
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
            .put(
                toolDef(
                    name = "write_file",
                    description = "Write a text file into the VibeGodot project workspace.",
                    props = JSONObject()
                        .put("path", prop("string", "Relative path or res:// path inside project."))
                        .put("content", prop("string", "UTF-8 file content.")),
                    required = listOf("path", "content")
                )
            )
            .put(
                toolDef(
                    name = "write_gdscript",
                    description = "Write a GDScript (.gd) file into the VibeGodot project workspace.",
                    props = JSONObject()
                        .put("path", prop("string", "GDScript path, e.g. res://MapLoader.gd"))
                        .put("content", prop("string", "GDScript source code.")),
                    required = listOf("path", "content")
                )
            )
            .put(
                toolDef(
                    name = "read_file",
                    description = "Read a UTF-8 text file from the VibeGodot project workspace.",
                    props = JSONObject()
                        .put("path", prop("string", "Relative path or res:// path inside project.")),
                    required = listOf("path")
                )
            )
            .put(
                toolDef(
                    name = "delete_file",
                    description = "Delete a file or directory inside the VibeGodot project workspace.",
                    props = JSONObject()
                        .put("path", prop("string", "Relative path or res:// path to delete.")),
                    required = listOf("path")
                )
            )
            .put(
                toolDef(
                    name = "upload_asset",
                    description = "Upload a binary asset (GLB, PNG, etc.) encoded in Base64 into the project workspace.",
                    props = JSONObject()
                        .put("path", prop("string", "Target path inside project, e.g. res://assets/level.glb"))
                        .put("base64", prop("string", "Base64-encoded binary content.")),
                    required = listOf("path", "base64")
                )
            )
            .put(
                toolDef(
                    name = "run_scene",
                    description = "Launch the isolated :godot_runner process for the given scene path.",
                    props = JSONObject()
                        .put("scene_path", prop("string", "Scene path, e.g. res://main.tscn")),
                    required = listOf("scene_path")
                )
            )
            .put(
                toolDef(
                    name = "get_terminal_logs",
                    description = "Retrieve recent Godot runtime logcat output lines.",
                    props = JSONObject()
                        .put("lines", prop("integer", "Number of trailing lines to return (default 80).")),
                    required = emptyList()
                )
            )
            .put(
                toolDef(
                    name = "capture_viewport",
                    description = "Capture a PNG screenshot from the active Godot SurfaceView for visual inspection.",
                    props = JSONObject(),
                    required = emptyList()
                )
            )
            .put(
                toolDef(
                    name = "list_project_files",
                    description = "List files and directories inside the VibeGodot project workspace.",
                    props = JSONObject()
                        .put("dir", prop("string", "Optional relative directory or res:// path.")),
                    required = emptyList()
                )
            )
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
