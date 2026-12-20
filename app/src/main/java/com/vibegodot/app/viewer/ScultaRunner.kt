package com.vibegodot.app.viewer

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Wraps the optional pure-Rust `libsculta.so` CLI binary bundled in
 * `applicationInfo.nativeLibraryDir` (extracted by Android 15 via `useLegacyPackaging = true`).
 *
 * Allows both AI agents (via MCP `sculta_eval` / `sculta_inspect`) and users (via Tab 3 paste box)
 * to run declarative Sculta-Pipe CAD scripts (Boolean cuts, bevels, shells, lofts) and export
 * watertight multi-material GLB v2 meshes in milliseconds.
 */
object ScultaRunner {
    private const val BINARY_NAME = "libsculta.so"
    private const val TIMEOUT_SECONDS = 15L

    fun binaryFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)

    fun isAvailable(context: Context): Boolean {
        val bin = binaryFile(context)
        return bin.exists() && bin.canExecute()
    }

    fun statusJson(context: Context): JSONObject {
        val bin = binaryFile(context)
        val avail = bin.exists() && bin.canExecute()
        val version = if (avail) {
            runCatching {
                val p = ProcessBuilder(bin.absolutePath, "--version")
                    .redirectErrorStream(true)
                    .start()
                val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
                p.waitFor(4, TimeUnit.SECONDS)
                out.ifBlank { "unknown" }
            }.getOrDefault("unknown")
        } else ""
        return JSONObject()
            .put("ok", true)
            .put("available", avail)
            .put("binaryPath", bin.absolutePath)
            .put("binarySizeBytes", if (bin.exists()) bin.length() else 0L)
            .put("version", version)
            .put(
                "tip",
                if (avail) "Use sculta_eval(script, category?, output_path?, render_preview?) for crisp hard-surface Booleans/bevels/vehicles/architecture."
                else "libsculta.so is not bundled in this build; use sculpt_batch for offline GLB creation."
            )
    }

    data class EvalResult(
        val ok: Boolean,
        val outputFile: File?,
        val renderPngBytes: ByteArray?,
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
        val durationMs: Long
    )

    fun evalScript(
        context: Context,
        script: String,
        outputFile: File,
        strict: Boolean = true,
        renderPreview: Boolean = false
    ): EvalResult {
        val bin = binaryFile(context)
        if (!bin.exists() || !bin.canExecute()) {
            return EvalResult(
                ok = false,
                outputFile = null,
                renderPngBytes = null,
                stdout = "",
                stderr = "Sculta binary not bundled in this APK (libsculta.so missing).",
                exitCode = -1,
                durationMs = 0L
            )
        }

        val startMs = System.currentTimeMillis()
        outputFile.parentFile?.mkdirs()
        val renderFile = if (renderPreview) File(context.cacheDir, "sculta_preview_${startMs}.png") else null

        val cmd = mutableListOf(bin.absolutePath, "eval")
        if (strict) cmd.add("--strict")
        cmd.add("--out")
        cmd.add(outputFile.absolutePath)
        if (renderFile != null) {
            cmd.add("--render")
            cmd.add(renderFile.absolutePath)
        }

        return try {
            val proc = ProcessBuilder(cmd)
                .directory(outputFile.parentFile ?: context.filesDir)
                .start()

            proc.outputStream.use { os ->
                os.write(script.toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
            val finished = proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return EvalResult(false, null, null, stdout, "Sculta timed out after ${TIMEOUT_SECONDS}s", -2, System.currentTimeMillis() - startMs)
            }

            val code = proc.exitValue()
            val pngBytes = if (renderFile != null && renderFile.isFile && renderFile.length() > 0L) {
                runCatching { renderFile.readBytes() }.getOrNull().also { renderFile.delete() }
            } else {
                renderFile?.delete()
                null
            }
            val ok = code == 0 && outputFile.isFile && outputFile.length() > 0L
            EvalResult(ok, if (ok) outputFile else null, pngBytes, stdout.trim(), stderr.trim(), code, System.currentTimeMillis() - startMs)
        } catch (e: Exception) {
            renderFile?.delete()
            EvalResult(false, null, null, "", e.message ?: e.javaClass.simpleName, -3, System.currentTimeMillis() - startMs)
        }
    }

    fun inspectMesh(context: Context, meshFile: File): JSONObject {
        val bin = binaryFile(context)
        if (!bin.exists() || !bin.canExecute()) {
            return JSONObject().put("ok", false).put("error", "libsculta.so not bundled in this APK")
        }
        if (!meshFile.isFile) {
            return JSONObject().put("ok", false).put("error", "Mesh file not found: ${meshFile.name}")
        }
        return runCatching {
            val proc = ProcessBuilder(bin.absolutePath, "inspect", meshFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            val finished = proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return JSONObject().put("ok", false).put("error", "sculta inspect timed out")
            }
            val code = proc.exitValue()
            JSONObject()
                .put("ok", code == 0)
                .put("exitCode", code)
                .put("output", out)
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName)
        }
    }

    fun encodePngBase64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}
