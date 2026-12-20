package com.vibegodot.app.core

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

object ProjectWorkspace {
    private const val STARTER_ASSET_ROOT = "starter_project"
    private const val PROJECT_PCK_NAME = "project.pck"
    private const val VIEWPORT_FILE_NAME = "mcp_viewport.png"
    private const val CAPTURE_REQUEST_FLAG = "mcp_capture.req"
    private const val CAPTURES_DIR_NAME = "captures"
    private const val MAX_CAPTURES = 10

    fun projectDir(context: Context): File = ProjectManager.activeProjectDir(context)

    fun projectPckFile(context: Context): File = File(context.filesDir, PROJECT_PCK_NAME)

    fun invalidatePckCache(context: Context) {
        File(context.filesDir, "$PROJECT_PCK_NAME.meta").delete()
    }

    @Synchronized
    fun buildProjectPck(context: Context, forceRebuild: Boolean = false): File {
        val root = ensureSeeded(context)
        return PckPacker.packDirectory(root, projectPckFile(context), forceRebuild).pckFile
    }

    fun viewportFile(context: Context): File = File(context.filesDir, VIEWPORT_FILE_NAME)

    fun captureRequestFile(context: Context): File = File(context.filesDir, CAPTURE_REQUEST_FLAG)

    fun capturesDir(context: Context): File = File(context.filesDir, CAPTURES_DIR_NAME)

    fun saveCaptureHistory(context: Context, bytes: ByteArray): File {
        val dir = capturesDir(context)
        dir.mkdirs()
        val out = File(dir, "capture_${System.currentTimeMillis()}.png")
        out.writeBytes(bytes)
        val all = dir.listFiles { f -> f.extension.lowercase() == "png" }
            ?.sortedByDescending { it.name }
            ?: emptyList()
        all.drop(MAX_CAPTURES).forEach { it.delete() }
        return out
    }

    fun listCaptures(context: Context): List<File> {
        val dir = capturesDir(context)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.extension.lowercase() == "png" }
            ?.sortedByDescending { it.name }
            ?: emptyList()
    }

    @Synchronized
    fun ensureSeeded(context: Context, forceReset: Boolean = false): File {
        val root = ProjectManager.activeProjectDir(context)
        val marker = File(root, "project.godot")
        if (forceReset && root.exists()) {
            root.deleteRecursively()
        }
        if (!marker.exists()) {
            root.mkdirs()
            seedIntoDirectory(context, root)
        }
        ensureGodotSupportFiles(context, root)
        if (forceReset) {
            invalidatePckCache(context)
        }
        return root
    }

    fun seedIntoDirectory(context: Context, targetDir: File) {
        copyAssetDir(context, STARTER_ASSET_ROOT, targetDir)
        ensureGodotSupportFiles(context, targetDir)
    }

    private fun ensureGodotSupportFiles(context: Context, root: File) {
        val scriptCache = File(root, ".godot/global_script_class_cache.cfg")
        if (!scriptCache.exists()) {
            scriptCache.parentFile?.mkdirs()
            scriptCache.writeText("list=[]\n", Charsets.UTF_8)
        }
        // Seed or upgrade VibeBridge.gd when missing or outdated (< BRIDGE_VERSION 3)
        val bridgeFile = File(root, "VibeBridge.gd")
        val needsBridgeUpgrade = !bridgeFile.exists() || runCatching {
            !bridgeFile.readText(Charsets.UTF_8).contains("BRIDGE_VERSION := 3")
        }.getOrDefault(false)
        if (needsBridgeUpgrade) {
            runCatching {
                context.assets.open("$STARTER_ASSET_ROOT/VibeBridge.gd").use { input ->
                    bridgeFile.outputStream().use { out -> input.copyTo(out) }
                }
            }
        }
        // Seed Sandbox Test Lab templates & PhysicsRig without overwriting user edits
        val supportAssets = listOf(
            "data/physics_presets.json",
            "scripts/core/PhysicsRig.gd",
            "scripts/actors/SandboxManager.gd",
            "scenes/sandbox/test_arena.tscn"
        )
        for (rel in supportAssets) {
            val dest = File(root, rel)
            if (!dest.exists()) {
                runCatching {
                    dest.parentFile?.mkdirs()
                    context.assets.open("$STARTER_ASSET_ROOT/$rel").use { input ->
                        dest.outputStream().use { out -> input.copyTo(out) }
                    }
                }
            }
        }
        // Ensure Godot-standard folders exist for AI organization
        listOf(
            "scenes/sandbox",
            "scripts/core",
            "scripts/actors",
            "scripts/world",
            "assets/models/characters",
            "assets/models/vehicles",
            "assets/models/props",
            "assets/models/env",
            "assets/textures",
            "assets/audio",
            "shaders",
            "data"
        ).forEach { File(root, it).mkdirs() }

        // Ensure VibeBridge autoload is registered in project.godot
        val projectGodot = File(root, "project.godot")
        if (projectGodot.exists() && bridgeFile.exists()) {
            val txt = projectGodot.readText(Charsets.UTF_8)
            if (!txt.contains("VibeBridge=")) {
                val addition = "\n[autoload]\n\nVibeBridge=\"*res://VibeBridge.gd\"\n"
                projectGodot.writeText(txt.trimEnd() + "\n" + addition, Charsets.UTF_8)
            }
        }
    }

    /**
     * Routes an asset/file name into the canonical Godot 4.3 subfolder when a `category` hint is provided.
     * Example: category="vehicle", rawPath="rally_car.glb" -> "assets/models/vehicles/rally_car.glb"
     */
    fun resolveCategoryPath(category: String?, rawPath: String): String {
        val clean = normalizeRelativePath(rawPath)
        val cat = category?.trim()?.lowercase().orEmpty()
        if (cat.isBlank() || clean.contains('/')) return clean
        val folder = when (cat) {
            "character", "characters", "player", "npc", "actor" -> "assets/models/characters"
            "vehicle", "vehicles", "car", "cars", "ship" -> "assets/models/vehicles"
            "prop", "props", "item", "weapon" -> "assets/models/props"
            "env", "environment", "terrain", "tree", "rock", "building" -> "assets/models/env"
            "model", "models", "glb", "obj" -> "assets/models/props"
            "texture", "textures", "tex", "image" -> "assets/textures"
            "audio", "sfx", "music", "sound" -> "assets/audio"
            "shader", "shaders" -> "shaders"
            "script", "scripts", "gd" -> "scripts/actors"
            "scene", "scenes" -> "scenes"
            "sandbox" -> "scenes/sandbox"
            "data", "json", "config" -> "data"
            else -> return clean
        }
        return "$folder/$clean"
    }

    /**
     * Parses `run/main_scene="res://..."` from active `project.godot`, verifying the scene exists.
     * Falls back cleanly to `"res://main.tscn"` if unset or missing.
     */
    fun resolveMainScene(context: Context): String {
        val root = ensureSeeded(context).canonicalFile
        val projectGodot = File(root, "project.godot")
        if (projectGodot.isFile) {
            val text = runCatching { projectGodot.readText(Charsets.UTF_8) }.getOrDefault("")
            val match = Regex("""(?m)^\s*run/main_scene\s*=\s*"([^"]+)"""").find(text)
            val candidate = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.startsWith("res://") && candidate.endsWith(".tscn", ignoreCase = true)) {
                val rel = normalizeRelativePath(candidate)
                if (File(root, rel).isFile) {
                    return "res://$rel"
                }
            }
        }
        return "res://main.tscn"
    }

    private fun copyAssetDir(context: Context, assetPath: String, targetDir: File) {
        val entries = context.assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            targetDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                targetDir.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        targetDir.mkdirs()
        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val childTarget = File(targetDir, entry)
            val subEntries = context.assets.list(childAsset)
            if (subEntries != null && subEntries.isNotEmpty()) {
                copyAssetDir(context, childAsset, childTarget)
            } else {
                context.assets.open(childAsset).use { input ->
                    childTarget.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }

    fun normalizeRelativePath(rawPath: String): String {
        return rawPath
            .trim()
            .removePrefix("res://")
            .trimStart('/', '\\')
            .replace('\\', '/')
    }

    fun resolveSafePath(context: Context, rawPath: String): File {
        val root = ensureSeeded(context).canonicalFile
        val normalized = normalizeRelativePath(rawPath)
        if (normalized.isEmpty()) return root
        val candidate = File(root, normalized).canonicalFile
        val rootPrefix = if (root.path.endsWith(File.separator)) root.path else root.path + File.separator
        if (candidate.path != root.path && !candidate.path.startsWith(rootPrefix)) {
            throw SecurityException("Path escapes project workspace: $rawPath")
        }
        return candidate
    }

    fun writeTextFile(context: Context, path: String, content: String): File {
        val target = resolveSafePath(context, path)
        val root = ensureSeeded(context).canonicalFile
        if (target == root) {
            throw IllegalArgumentException("Invalid file path: $path")
        }
        val rel = target.relativeTo(root).path.replace(File.separatorChar, '/')
        SnapshotStore.recordBeforeWrite(context, rel, target)
        target.parentFile?.mkdirs()
        target.writeText(content, Charsets.UTF_8)
        return target
    }

    fun writeBinaryFile(context: Context, path: String, bytes: ByteArray): File {
        val target = resolveSafePath(context, path)
        val root = ensureSeeded(context).canonicalFile
        if (target == root) {
            throw IllegalArgumentException("Invalid file path: $path")
        }
        val rel = target.relativeTo(root).path.replace(File.separatorChar, '/')
        SnapshotStore.recordBeforeWrite(context, rel, target)
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return target
    }

    fun readTextFile(context: Context, path: String): String {
        val target = resolveSafePath(context, path)
        if (!target.exists() || !target.isFile) {
            throw IOException("File not found: $path")
        }
        return target.readText(Charsets.UTF_8)
    }

    fun deleteFile(context: Context, path: String): Boolean {
        val root = ensureSeeded(context).canonicalFile
        val target = resolveSafePath(context, path)
        if (target == root) {
            throw IllegalArgumentException("Refusing to delete project root")
        }
        if (!target.exists()) return false
        if (target.isFile) {
            val rel = target.relativeTo(root).path.replace(File.separatorChar, '/')
            SnapshotStore.recordBeforeWrite(context, rel, target)
        }
        return if (target.isDirectory) target.deleteRecursively() else target.delete()
    }

    fun renameOrMove(context: Context, fromPath: String, toPath: String): File {
        val root = ensureSeeded(context).canonicalFile
        val src = resolveSafePath(context, fromPath)
        val dst = resolveSafePath(context, toPath)
        if (src == root || dst == root) {
            throw IllegalArgumentException("Refusing to move project root")
        }
        if (!src.exists()) {
            throw IOException("Source does not exist: $fromPath")
        }
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.deleteRecursively()
        if (!src.renameTo(dst)) {
            src.copyRecursively(dst, overwrite = true)
            src.deleteRecursively()
        }
        return dst
    }

    fun searchFiles(context: Context, query: String, dir: String = ""): JSONArray {
        val root = ensureSeeded(context).canonicalFile
        val start = resolveSafePath(context, dir)
        val results = JSONArray()
        if (query.isBlank() || !start.exists()) return results

        val textExts = setOf("gd", "tscn", "tres", "json", "godot", "cfg", "txt", "md", "obj")
        val needle = query.lowercase()
        start.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in textExts && it.length() < 2_000_000L }
            .forEach { file ->
                val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEachIndexed { idx, line ->
                        if (line.lowercase().contains(needle) && results.length() < 100) {
                            results.put(
                                JSONObject()
                                    .put("path", "res://$rel")
                                    .put("line", idx + 1)
                                    .put("text", line.trim().take(180))
                            )
                        }
                    }
                }
            }
        return results
    }

    fun importFromBytes(context: Context, fileName: String, bytes: ByteArray): File {
        val cleanName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "model.glb" }
        val target = resolveSafePath(context, "assets/$cleanName")
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return target
    }

    fun listRelativeFilesByExtension(context: Context, extensions: Set<String>): List<String> {
        val root = ensureSeeded(context).canonicalFile
        val normalized = extensions.map { it.lowercase() }.toSet()
        return root.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(root).path.replace(File.separatorChar, '/') }
            .filter { rel ->
                val dot = rel.lastIndexOf('.')
                dot >= 0 && rel.substring(dot + 1).lowercase() in normalized
            }
            .sorted()
            .toList()
    }

    fun writeBinaryBase64(context: Context, path: String, base64Data: String): Pair<File, Int> {
        val sanitized = if (base64Data.contains(",")) {
            base64Data.substringAfter(",")
        } else {
            base64Data
        }.trim()
        val bytes = Base64.decode(sanitized, Base64.DEFAULT)
        val target = writeBinaryBytes(context, path, bytes)
        return target to bytes.size
    }

    fun writeBinaryBytes(context: Context, path: String, bytes: ByteArray): File {
        val target = resolveSafePath(context, path)
        if (target == ensureSeeded(context).canonicalFile) {
            throw IllegalArgumentException("Invalid asset path: $path")
        }
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return target
    }

    fun listFiles(context: Context, dir: String = ""): JSONArray {
        val root = ensureSeeded(context).canonicalFile
        val start = resolveSafePath(context, dir)
        val result = JSONArray()
        if (!start.exists()) return result
        if (start.isFile) {
            result.put(fileToJson(root, start))
            return result
        }
        start.walkTopDown()
            .filter { it != root }
            .sortedBy { it.relativeTo(root).path }
            .forEach { entry -> result.put(fileToJson(root, entry)) }
        return result
    }

    private fun fileToJson(root: File, entry: File): JSONObject {
        val rel = entry.relativeTo(root).path.replace(File.separatorChar, '/')
        return JSONObject()
            .put("path", "res://$rel")
            .put("relativePath", rel)
            .put("type", if (entry.isDirectory) "directory" else "file")
            .put("sizeBytes", if (entry.isFile) entry.length() else 0L)
    }
}
