package com.vibegodot.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class ProjectSummary(
    val slug: String,
    val path: String,
    val fileCount: Int,
    val sizeBytes: Long,
    val isActive: Boolean
)

/**
 * Manages multiple isolated Godot projects under `filesDir/projects/<slug>/`
 * with automatic migration from legacy single-project `filesDir/project/`.
 */
object ProjectManager {
    const val DEFAULT_SLUG = "starter"
    private const val PROJECTS_ROOT_NAME = "projects"
    private const val LEGACY_PROJECT_NAME = "project"
    private const val ACTIVE_POINTER_NAME = "active_project.txt"

    fun projectsRoot(context: Context): File = File(context.filesDir, PROJECTS_ROOT_NAME)

    private fun activePointerFile(context: Context): File = File(context.filesDir, ACTIVE_POINTER_NAME)

    fun sanitizeSlug(raw: String): String {
        val cleaned = raw.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_', '-')
        return cleaned.ifBlank { DEFAULT_SLUG }.take(40)
    }

    @Synchronized
    fun ensureMigrated(context: Context) {
        val root = projectsRoot(context)
        if (!root.exists()) {
            root.mkdirs()
        }
        val legacy = File(context.filesDir, LEGACY_PROJECT_NAME)
        val defaultDir = File(root, DEFAULT_SLUG)
        if (legacy.isDirectory && !defaultDir.exists()) {
            if (!legacy.renameTo(defaultDir)) {
                legacy.copyRecursively(defaultDir, overwrite = true)
                legacy.deleteRecursively()
            }
        }
        val pointer = activePointerFile(context)
        if (!pointer.exists()) {
            pointer.writeText(DEFAULT_SLUG, Charsets.UTF_8)
        }
    }

    @Synchronized
    fun activeSlug(context: Context): String {
        ensureMigrated(context)
        val raw = runCatching { activePointerFile(context).readText(Charsets.UTF_8) }.getOrDefault(DEFAULT_SLUG)
        val slug = sanitizeSlug(raw)
        val dir = File(projectsRoot(context), slug)
        return if (dir.isDirectory) slug else DEFAULT_SLUG
    }

    fun activeProjectDir(context: Context): File {
        ensureMigrated(context)
        return File(projectsRoot(context), activeSlug(context))
    }

    @Synchronized
    fun listProjects(context: Context): List<ProjectSummary> {
        ensureMigrated(context)
        val active = activeSlug(context)
        val dirs = projectsRoot(context).listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: emptyList()
        return dirs.map { dir ->
            var count = 0
            var bytes = 0L
            dir.walkTopDown().filter { it.isFile }.forEach {
                count++
                bytes += it.length()
            }
            ProjectSummary(
                slug = dir.name,
                path = dir.absolutePath,
                fileCount = count,
                sizeBytes = bytes,
                isActive = dir.name == active
            )
        }
    }

    fun listProjectsJson(context: Context): JSONArray {
        val arr = JSONArray()
        listProjects(context).forEach { p ->
            arr.put(
                JSONObject()
                    .put("slug", p.slug)
                    .put("fileCount", p.fileCount)
                    .put("sizeBytes", p.sizeBytes)
                    .put("isActive", p.isActive)
            )
        }
        return arr
    }

    @Synchronized
    fun createProject(context: Context, name: String, seedStarter: Boolean = true): String {
        ensureMigrated(context)
        val slug = sanitizeSlug(name)
        val target = File(projectsRoot(context), slug)
        require(!target.exists()) { "Project '$slug' already exists" }
        target.mkdirs()
        if (seedStarter) {
            ProjectWorkspace.seedIntoDirectory(context, target)
        }
        activePointerFile(context).writeText(slug, Charsets.UTF_8)
        // Force PCK rebuild on next launch
        ProjectWorkspace.invalidatePckCache(context)
        return slug
    }

    @Synchronized
    fun switchProject(context: Context, name: String): String {
        ensureMigrated(context)
        val slug = sanitizeSlug(name)
        val target = File(projectsRoot(context), slug)
        require(target.isDirectory) { "Project '$slug' not found" }
        activePointerFile(context).writeText(slug, Charsets.UTF_8)
        ProjectWorkspace.invalidatePckCache(context)
        return slug
    }

    @Synchronized
    fun deleteProject(context: Context, name: String): Boolean {
        ensureMigrated(context)
        val slug = sanitizeSlug(name)
        val all = projectsRoot(context).listFiles()?.filter { it.isDirectory } ?: emptyList()
        require(all.size > 1) { "Cannot delete the last remaining project" }
        val target = File(projectsRoot(context), slug)
        if (!target.exists()) return false
        val deleted = target.deleteRecursively()
        if (activeSlug(context) == slug) {
            val fallback = projectsRoot(context).listFiles()?.firstOrNull { it.isDirectory }?.name ?: DEFAULT_SLUG
            activePointerFile(context).writeText(fallback, Charsets.UTF_8)
        }
        ProjectWorkspace.invalidatePckCache(context)
        return deleted
    }

    fun exportProjectZip(context: Context, slug: String, outputStream: OutputStream) {
        ensureMigrated(context)
        val safeSlug = sanitizeSlug(slug)
        val projectDir = File(projectsRoot(context), safeSlug)
        require(projectDir.isDirectory) { "Project '$safeSlug' not found" }

        ZipOutputStream(outputStream).use { zos ->
            projectDir.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(projectDir).path }
                .forEach { file ->
                    val rel = file.relativeTo(projectDir).path.replace(File.separatorChar, '/')
                    zos.putNextEntry(ZipEntry(rel))
                    file.inputStream().use { input -> input.copyTo(zos) }
                    zos.closeEntry()
                }
        }
    }

    fun importProjectZip(context: Context, desiredName: String, inputStream: InputStream): String {
        ensureMigrated(context)
        var slug = sanitizeSlug(desiredName)
        var target = File(projectsRoot(context), slug)
        var suffix = 2
        while (target.exists()) {
            slug = "${sanitizeSlug(desiredName).take(34)}_$suffix"
            target = File(projectsRoot(context), slug)
            suffix++
        }
        target.mkdirs()
        val canonicalRoot = target.canonicalFile
        val rootPrefix = if (canonicalRoot.path.endsWith(File.separator)) canonicalRoot.path else canonicalRoot.path + File.separator

        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.replace('\\', '/').trimStart('/')
                if (name.isBlank() || name.contains("..")) {
                    zis.closeEntry()
                    continue
                }
                val dest = File(canonicalRoot, name).canonicalFile
                if (!dest.path.startsWith(rootPrefix)) {
                    zis.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    dest.mkdirs()
                } else {
                    dest.parentFile?.mkdirs()
                    dest.outputStream().use { out -> zis.copyTo(out) }
                }
                zis.closeEntry()
            }
        }
        activePointerFile(context).writeText(slug, Charsets.UTF_8)
        ProjectWorkspace.invalidatePckCache(context)
        return slug
    }
}
