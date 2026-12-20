package com.vibegodot.app.core

data class DiagnosedError(
    val title: String,
    val hint: String,
    val rawLine: String
)

/**
 * Lightweight offline error classifier for Godot 4.3, GDScript, Sculta, GLB, MCP, and Android logs.
 * Turns cryptic engine errors into short actionable hints + clean AI bug reports.
 */
object ErrorClassifier {

    fun isErrorLine(line: String): Boolean =
        line.contains("ERROR", ignoreCase = true) ||
            line.contains("SCRIPT ERROR", ignoreCase = true) ||
            line.contains("Parse Error", ignoreCase = true) ||
            line.contains(" E/", ignoreCase = false) ||
            line.contains("AndroidRuntime", ignoreCase = true) ||
            line.contains("FATAL EXCEPTION", ignoreCase = true)

    fun isWarningLine(line: String): Boolean =
        !isErrorLine(line) && (line.contains("WARN", ignoreCase = true) || line.contains(" W/", ignoreCase = false))

    fun diagnose(line: String): DiagnosedError {
        val low = line.lowercase()
        return when {
            "cannot infer the type" in low ->
                DiagnosedError(
                    "GDScript Type Inference Error",
                    "Add explicit `: float`, `: int`, or `: String` type annotation on that variable.",
                    line
                )
            "parse error" in low || "script error" in low ->
                DiagnosedError(
                    "GDScript Parse / Runtime Error",
                    "Check syntax, indentation (tabs vs spaces), or missing node paths on the referenced line.",
                    line
                )
            "couldn't load file 'res://project.binary'" in low || ".pck file missing" in low ->
                DiagnosedError(
                    "Project PCK Missing / Unpacked",
                    "Run the scene from VibeGodot (it rebuilds project.pck automatically).",
                    line
                )
            "sculta binary not bundled" in low || "libsculta.so missing" in low ->
                DiagnosedError(
                    "Sculta Binary Not Bundled",
                    "This APK was built without libsculta.so — use Sculpt tab or sculpt_batch meanwhile.",
                    line
                )
            "[sculta]" in low && ("error" in low || "timed out" in low) ->
                DiagnosedError(
                    "Sculta-Pipe CAD Error",
                    "Check pipe syntax (e.g. box(2,2,1) | cut(cyl(0.4,2))) or non-manifold cuts.",
                    line
                )
            "vibebridge unreachable" in low ->
                DiagnosedError(
                    "VibeBridge Not Connected",
                    "Make sure a Godot scene is actively running before sending live commands.",
                    line
                )
            "failed to parse" in low || "invalid glb" in low ->
                DiagnosedError(
                    "3D Model Parse Error",
                    "Verify the file is a valid GLB v2 binary or Wavefront OBJ.",
                    line
                )
            "outofmemory" in low || "out of memory" in low ->
                DiagnosedError(
                    "Out of Memory",
                    "Reduce texture sizes (optimize=true, max_size=512) or mesh triangle count.",
                    line
                )
            "file not found" in low || "missing" in low ->
                DiagnosedError(
                    "Missing File / Resource",
                    "Run /validate to check broken res:// paths.",
                    line
                )
            else ->
                DiagnosedError(
                    "Runtime Error",
                    "Tap 'Send to AI' to attach this error and surrounding log lines to the agent inbox.",
                    line
                )
        }
    }

    fun buildAiReport(errorLine: String, allLines: List<String>, contextWindow: Int = 8): String {
        val diag = diagnose(errorLine)
        val idx = allLines.lastIndexOf(errorLine)
        val snippet = if (idx >= 0) {
            val from = (idx - contextWindow).coerceAtLeast(0)
            val to = (idx + 3).coerceAtMost(allLines.size)
            allLines.subList(from, to).joinToString("\n")
        } else {
            errorLine
        }
        return "Fix this ${diag.title}:\n${diag.hint}\n\nLog context:\n$snippet"
    }
}
