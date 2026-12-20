package com.vibegodot.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Fast offline pre-launch checks for project.godot, .tscn, level.json, and .gd scripts.
 */
object ProjectValidator {

    fun validate(context: Context): JSONObject {
        val root = ProjectWorkspace.ensureSeeded(context)
        val errors = JSONArray()
        val warnings = JSONArray()

        // 1. project.godot
        val projectGodot = File(root, "project.godot")
        if (!projectGodot.exists()) {
            errors.put("Missing res://project.godot")
        } else {
            val txt = projectGodot.readText(Charsets.UTF_8)
            if (!txt.contains("config_version=5")) {
                warnings.put("project.godot missing config_version=5")
            }
            val mainSceneMatch = Regex("""run/main_scene="res://([^"]+)"""").find(txt)
            if (mainSceneMatch != null) {
                val sceneFile = File(root, mainSceneMatch.groupValues[1])
                if (!sceneFile.exists()) {
                    errors.put("run/main_scene target missing: res://${mainSceneMatch.groupValues[1]}")
                }
            } else {
                warnings.put("project.godot has no run/main_scene entry")
            }
        }

        // 2. .tscn files
        val extResRegex = Regex("""path="res://([^"]+)"""")
        root.walkTopDown().filter { it.isFile && it.extension.lowercase() == "tscn" }.forEach { scene ->
            val rel = scene.relativeTo(root).path.replace(File.separatorChar, '/')
            val txt = scene.readText(Charsets.UTF_8)
            val headerMatch = Regex("""\[gd_scene\s+load_steps=(\d+)""").find(txt)
            if (headerMatch != null) {
                val declared = headerMatch.groupValues[1].toInt()
                val extCount = Regex("""^\[ext_resource\s""", RegexOption.MULTILINE).findAll(txt).count()
                val subCount = Regex("""^\[sub_resource\s""", RegexOption.MULTILINE).findAll(txt).count()
                val expected = extCount + subCount + 1
                if (declared != expected) {
                    warnings.put("res://$rel: load_steps=$declared (expected $expected)")
                }
            }
            extResRegex.findAll(txt).forEach { m ->
                val refPath = m.groupValues[1]
                if (!File(root, refPath).exists()) {
                    errors.put("res://$rel references missing file: res://$refPath")
                }
            }
        }

        // 3. level.json
        val levelFile = File(root, "level.json")
        if (levelFile.exists()) {
            runCatching {
                val level = JSONObject(levelFile.readText(Charsets.UTF_8))
                val models = level.optJSONArray("models")
                if (models != null) {
                    for (i in 0 until models.length()) {
                        val entry = models.optJSONObject(i) ?: continue
                        val mp = entry.optString("path", "").removePrefix("res://").trimStart('/')
                        if (mp.isNotBlank() && !File(root, mp).exists()) {
                            warnings.put("level.json model missing: res://$mp")
                        }
                    }
                }
            }.onFailure {
                errors.put("Invalid JSON in res://level.json: ${it.message}")
            }
        }

        // 4. .gd basic checks
        root.walkTopDown().filter { it.isFile && it.extension.lowercase() == "gd" }.forEach { script ->
            val rel = script.relativeTo(root).path.replace(File.separatorChar, '/')
            val txt = script.readText(Charsets.UTF_8)
            if (!txt.contains(Regex("""^\s*extends\s+""", RegexOption.MULTILINE))) {
                warnings.put("res://$rel has no top-level 'extends' statement")
            }
            var parens = 0
            var brackets = 0
            var inStr = false
            var strChar = '"'
            var escaped = false
            for (line in txt.lineSequence()) {
                for (ch in line) {
                    if (inStr) {
                        if (escaped) {
                            escaped = false
                        } else if (ch == '\\') {
                            escaped = true
                        } else if (ch == strChar) {
                            inStr = false
                        }
                    } else {
                        if (ch == '#') break
                        when (ch) {
                            '"', '\'' -> { inStr = true; strChar = ch }
                            '(' -> parens++
                            ')' -> parens--
                            '[' -> brackets++
                            ']' -> brackets--
                        }
                    }
                }
                escaped = false
            }
            if (parens != 0) errors.put("res://$rel has unbalanced parentheses ($parens)")
            if (brackets != 0) errors.put("res://$rel has unbalanced brackets ($brackets)")
        }

        // 5. Soft Godot folder-organization check for stray root files
        val allowedRootFiles = setOf(
            "project.godot", "main.tscn", "level.json", "icon.svg", "icon.png",
            "VibeBridge.gd", "MapLoader.gd", "README.md", "project.binary"
        )
        root.listFiles()?.filter { it.isFile }?.forEach { f ->
            if (f.name !in allowedRootFiles) {
                val ext = f.extension.lowercase()
                val hint = when (ext) {
                    "glb", "obj" -> "assets/models/<characters|vehicles|props|env>/"
                    "png", "jpg", "jpeg", "webp" -> "assets/textures/"
                    "wav", "ogg", "mp3" -> "assets/audio/"
                    "gdshader" -> "shaders/"
                    "gd" -> "scripts/<core|actors|world>/"
                    "tscn" -> "scenes/"
                    "json" -> "data/"
                    else -> null
                }
                if (hint != null) {
                    warnings.put("Folder org tip: move root file res://${f.name} into res://$hint")
                }
            }
        }

        return JSONObject()
            .put("ok", errors.length() == 0)
            .put("errorCount", errors.length())
            .put("warningCount", warnings.length())
            .put("errors", errors)
            .put("warnings", warnings)
    }
}
