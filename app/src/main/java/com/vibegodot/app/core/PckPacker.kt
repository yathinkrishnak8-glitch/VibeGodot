package com.vibegodot.app.core

import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Packs a directory tree into a standalone Godot 4.3 PCK (format version 2) file
 * with incremental manifest caching and 4-byte aligned file data offsets.
 */
object PckPacker {
    private const val PACK_HEADER_MAGIC = 0x43504447 // "GDPC" little-endian
    private const val PACK_FORMAT_VERSION = 2
    private const val GODOT_MAJOR = 4
    private const val GODOT_MINOR = 3
    private const val GODOT_PATCH = 0
    private const val PACK_FLAGS = 0
    private const val RESERVED_INTS = 16
    private const val FILE_FLAG_NONE = 0

    private data class Entry(
        val file: File,
        val paddedPathBytes: ByteArray,
        val relativeOffset: Long,
        val size: Long,
        val md5: ByteArray,
        val padAfter: Int
    )

    data class PackResult(val pckFile: File, val cacheHit: Boolean, val fileCount: Int)

    fun packDirectory(sourceDir: File, outputPck: File, forceRebuild: Boolean = false): PackResult {
        require(sourceDir.isDirectory) { "Project directory does not exist: ${sourceDir.absolutePath}" }

        val files = sourceDir.walkTopDown()
            .filter { file ->
                if (!file.isFile) return@filter false
                val lower = file.name.lowercase()
                !lower.endsWith(".tmp") && !lower.endsWith(".bak") && !lower.endsWith(".meta")
            }
            .sortedBy { it.relativeTo(sourceDir).path.replace(File.separatorChar, '/') }
            .toList()

        val manifestHash = computeManifestHash(sourceDir, files)
        val metaFile = File(outputPck.parentFile, "${outputPck.name}.meta")
        if (!forceRebuild && outputPck.exists() && outputPck.length() > 100L && metaFile.exists()) {
            val cached = runCatching { metaFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            if (cached == manifestHash) {
                return PackResult(outputPck, cacheHit = true, fileCount = files.size)
            }
        }

        val entries = ArrayList<Entry>(files.size)
        var currentOffset = 0L
        var dirTableSize = 0L

        for (file in files) {
            val rel = file.relativeTo(sourceDir).path.replace(File.separatorChar, '/')
            val rawPathBytes = "res://$rel".toByteArray(Charsets.UTF_8)
            val paddedLen = ((rawPathBytes.size + 3) / 4) * 4
            val paddedPath = rawPathBytes.copyOf(paddedLen)

            val size = file.length()
            val padAfter = ((4 - (size % 4).toInt()) % 4)
            val md5 = computeMd5(file)
            entries.add(Entry(file, paddedPath, currentOffset, size, md5, padAfter))

            // Entry layout: uint32 pathLen + paddedPath + uint64 ofs + uint64 size + 16-byte md5 + uint32 flags
            dirTableSize += 4L + paddedLen + 8L + 8L + 16L + 4L
            currentOffset += size + padAfter
        }

        val headerSize = 4L + 4L + 4L + 4L + 4L + 4L + 8L + (RESERVED_INTS * 4L) + 4L
        val fileBase = headerSize + dirTableSize

        val tmpFile = File(outputPck.parentFile, "${outputPck.name}.tmp")
        outputPck.parentFile?.mkdirs()

        BufferedOutputStream(tmpFile.outputStream(), 64 * 1024).use { out ->
            val header = ByteBuffer.allocate(headerSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            header.putInt(PACK_HEADER_MAGIC)
            header.putInt(PACK_FORMAT_VERSION)
            header.putInt(GODOT_MAJOR)
            header.putInt(GODOT_MINOR)
            header.putInt(GODOT_PATCH)
            header.putInt(PACK_FLAGS)
            header.putLong(fileBase)
            repeat(RESERVED_INTS) { header.putInt(0) }
            header.putInt(entries.size)
            out.write(header.array())

            val metaBuf = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
            for (entry in entries) {
                metaBuf.clear()
                metaBuf.putInt(entry.paddedPathBytes.size)
                out.write(metaBuf.array(), 0, 4)
                out.write(entry.paddedPathBytes)

                metaBuf.clear()
                metaBuf.putLong(entry.relativeOffset)
                metaBuf.putLong(entry.size)
                metaBuf.put(entry.md5)
                metaBuf.putInt(FILE_FLAG_NONE)
                out.write(metaBuf.array(), 0, 36)
            }

            val copyBuf = ByteArray(64 * 1024)
            val zeros = ByteArray(4)
            for (entry in entries) {
                entry.file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(copyBuf)
                        if (read <= 0) break
                        out.write(copyBuf, 0, read)
                    }
                }
                if (entry.padAfter > 0) {
                    out.write(zeros, 0, entry.padAfter)
                }
            }
            out.flush()
        }

        if (outputPck.exists()) {
            outputPck.delete()
        }
        if (!tmpFile.renameTo(outputPck)) {
            tmpFile.copyTo(outputPck, overwrite = true)
            tmpFile.delete()
        }
        runCatching { metaFile.writeText(manifestHash, Charsets.UTF_8) }
        return PackResult(outputPck, cacheHit = false, fileCount = entries.size)
    }

    private fun computeManifestHash(root: File, files: List<File>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (file in files) {
            val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
            val line = "$rel:${file.length()}:${file.lastModified()}\n"
            md.update(line.toByteArray(Charsets.UTF_8))
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computeMd5(file: File): ByteArray {
        val digest = MessageDigest.getInstance("MD5")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest()
    }
}
