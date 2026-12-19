package com.vibegodot.app.viewer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

data class ModelMetadata(
    val format: String,
    val fileSizeBytes: Long,
    val meshCount: Int,
    val materialCount: Int,
    val textureCount: Int,
    val nodeNames: List<String>,
    val meshNames: List<String>,
    val materialNames: List<String>,
    val minX: Float, val minY: Float, val minZ: Float,
    val maxX: Float, val maxY: Float, val maxZ: Float
) {
    val sizeX: Float get() = (maxX - minX).coerceAtLeast(0f)
    val sizeY: Float get() = (maxY - minY).coerceAtLeast(0f)
    val sizeZ: Float get() = (maxZ - minZ).coerceAtLeast(0f)

    fun toJson(vertexCount: Int, triangleCount: Int): JSONObject {
        return JSONObject()
            .put("format", format)
            .put("fileSizeBytes", fileSizeBytes)
            .put("vertexCount", vertexCount)
            .put("triangleCount", triangleCount)
            .put("meshCount", meshCount)
            .put("materialCount", materialCount)
            .put("textureCount", textureCount)
            .put("nodeNames", JSONArray(nodeNames))
            .put("meshNames", JSONArray(meshNames))
            .put("materialNames", JSONArray(materialNames))
            .put(
                "bounds",
                JSONObject()
                    .put("min", JSONArray(listOf(minX.toDouble(), minY.toDouble(), minZ.toDouble())))
                    .put("max", JSONArray(listOf(maxX.toDouble(), maxY.toDouble(), maxZ.toDouble())))
                    .put("size", JSONArray(listOf(sizeX.toDouble(), sizeY.toDouble(), sizeZ.toDouble())))
            )
    }
}

data class GlbMeshData(
    val name: String,
    val vertices: FloatArray, // packed x, y, z (normalized to fit [-1, 1], Y flipped for screen)
    val triangles: IntArray,  // packed i0, i1, i2
    val baseColorArgb: Long = 0xFF57C8E6L,
    val metadata: ModelMetadata
) {
    val vertexCount: Int get() = vertices.size / 3
    val triangleCount: Int get() = triangles.size / 3
}

object GlbParser {
    private const val GLB_MAGIC = 0x46546C67 // "glTF"
    private const val CHUNK_JSON = 0x4E4F534A // "JSON"
    private const val CHUNK_BIN = 0x004E4942  // "BIN\0"
    private const val COMPONENT_UBYTE = 5121
    private const val COMPONENT_USHORT = 5123

    fun defaultCube(): GlbMeshData {
        val rawVerts = floatArrayOf(
            -1f, -1f, -1f,  1f, -1f, -1f,  1f,  1f, -1f, -1f,  1f, -1f,
            -1f, -1f,  1f,  1f, -1f,  1f,  1f,  1f,  1f, -1f,  1f,  1f
        )
        val tris = intArrayOf(
            0, 2, 1,  0, 3, 2,
            4, 5, 6,  4, 6, 7,
            0, 1, 5,  0, 5, 4,
            2, 3, 7,  2, 7, 6,
            0, 4, 7,  0, 7, 3,
            1, 2, 6,  1, 6, 5
        )
        return normalize(
            name = "Starter Cube",
            raw = rawVerts,
            tris = tris,
            colorArgb = 0xFF57A5FFL,
            format = "Built-in",
            fileSizeBytes = 0L,
            meshCount = 1,
            materialCount = 1,
            textureCount = 0,
            nodeNames = listOf("StarterCube"),
            meshNames = listOf("CubeMesh"),
            materialNames = listOf("DefaultBlue")
        )
    }

    fun parseFile(file: File): GlbMeshData {
        val ext = file.extension.lowercase()
        val bytes = file.readBytes()
        return when (ext) {
            "obj" -> parseObjBytes(bytes, file.name)
            "glb" -> parseBytes(bytes, file.name)
            else -> throw IllegalArgumentException("Unsupported model format .$ext (supported: .glb, .obj)")
        }
    }

    fun parseObjBytes(bytes: ByteArray, name: String): GlbMeshData {
        val text = String(bytes, Charsets.UTF_8)
        val vertList = ArrayList<Float>()
        val triList = ArrayList<Int>()
        val meshNames = ArrayList<String>()
        val materialNames = ArrayList<String>()

        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val parts = line.split(Regex("\\s+"))
            when (parts[0]) {
                "v" -> if (parts.size >= 4) {
                    val x = parts[1].toFloatOrNull() ?: return@forEach
                    val y = parts[2].toFloatOrNull() ?: return@forEach
                    val z = parts[3].toFloatOrNull() ?: return@forEach
                    vertList.add(x); vertList.add(y); vertList.add(z)
                }
                "f" -> if (parts.size >= 4) {
                    val totalVerts = vertList.size / 3
                    val faceIdx = ArrayList<Int>(parts.size - 1)
                    for (i in 1 until parts.size) {
                        val token = parts[i].substringBefore('/')
                        val rawIdx = token.toIntOrNull() ?: continue
                        val resolved = if (rawIdx < 0) totalVerts + rawIdx else rawIdx - 1
                        if (resolved in 0 until totalVerts) {
                            faceIdx.add(resolved)
                        }
                    }
                    for (k in 1 until faceIdx.size - 1) {
                        triList.add(faceIdx[0])
                        triList.add(faceIdx[k])
                        triList.add(faceIdx[k + 1])
                    }
                }
                "o", "g" -> if (parts.size >= 2) {
                    val n = parts.drop(1).joinToString(" ")
                    if (n !in meshNames) meshNames.add(n)
                }
                "usemtl" -> if (parts.size >= 2) {
                    val m = parts.drop(1).joinToString(" ")
                    if (m !in materialNames) materialNames.add(m)
                }
            }
        }

        require(vertList.isNotEmpty() && triList.isNotEmpty()) { "No triangle geometry found in OBJ" }
        return normalize(
            name = name,
            raw = vertList.toFloatArray(),
            tris = triList.toIntArray(),
            colorArgb = 0xFF7CE0C3L,
            format = "OBJ",
            fileSizeBytes = bytes.size.toLong(),
            meshCount = meshNames.size.coerceAtLeast(1),
            materialCount = materialNames.size,
            textureCount = 0,
            nodeNames = meshNames.ifEmpty { listOf(name.substringBeforeLast('.')) },
            meshNames = meshNames.ifEmpty { listOf(name.substringBeforeLast('.')) },
            materialNames = materialNames
        )
    }

    fun parseBytes(bytes: ByteArray, name: String): GlbMeshData {
        require(bytes.size >= 20) { "GLB file too small" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.getInt(0)
        require(magic == GLB_MAGIC) { "Invalid GLB header magic" }
        val version = buf.getInt(4)
        require(version == 2) { "Unsupported GLB version: $version" }

        var offset = 12
        var jsonDoc: JSONObject? = null
        var binStart = -1
        var binLen = 0

        while (offset + 8 <= bytes.size) {
            val chunkLen = buf.getInt(offset)
            val chunkType = buf.getInt(offset + 4)
            offset += 8
            if (chunkLen < 0 || offset + chunkLen > bytes.size) break
            when (chunkType) {
                CHUNK_JSON -> {
                    val text = String(bytes, offset, chunkLen, Charsets.UTF_8)
                    jsonDoc = JSONObject(text)
                }
                CHUNK_BIN -> {
                    binStart = offset
                    binLen = chunkLen
                }
            }
            offset += chunkLen
        }

        val doc = jsonDoc ?: throw IllegalArgumentException("GLB missing JSON chunk")
        if (binStart < 0 || binLen <= 0) {
            throw IllegalArgumentException("GLB missing BIN chunk")
        }

        val accessors = doc.optJSONArray("accessors") ?: throw IllegalArgumentException("GLB missing accessors")
        val bufferViews = doc.optJSONArray("bufferViews") ?: throw IllegalArgumentException("GLB missing bufferViews")
        val meshes = doc.optJSONArray("meshes") ?: throw IllegalArgumentException("GLB missing meshes")
        val materials = doc.optJSONArray("materials")
        val nodes = doc.optJSONArray("nodes")
        val textures = doc.optJSONArray("textures")

        val nodeNames = ArrayList<String>()
        if (nodes != null) {
            for (i in 0 until nodes.length()) {
                val n = nodes.optJSONObject(i)?.optString("name", "") ?: ""
                if (n.isNotBlank()) nodeNames.add(n)
            }
        }
        val meshNames = ArrayList<String>()
        val materialNames = ArrayList<String>()
        if (materials != null) {
            for (i in 0 until materials.length()) {
                val mn = materials.optJSONObject(i)?.optString("name", "") ?: ""
                if (mn.isNotBlank()) materialNames.add(mn)
            }
        }

        val vertList = ArrayList<Float>()
        val triList = ArrayList<Int>()
        var baseColorArgb = 0xFF57C8E6L
        var colorPicked = false

        for (m in 0 until meshes.length()) {
            val meshObj = meshes.getJSONObject(m)
            val mn = meshObj.optString("name", "")
            if (mn.isNotBlank()) meshNames.add(mn)
            val prims = meshObj.optJSONArray("primitives") ?: continue
            for (p in 0 until prims.length()) {
                val prim = prims.getJSONObject(p)
                if (prim.optInt("mode", 4) != 4) continue // TRIANGLES only
                val attrs = prim.optJSONObject("attributes") ?: continue
                if (!attrs.has("POSITION")) continue

                if (!colorPicked && prim.has("material") && materials != null) {
                    val matIdx = prim.optInt("material", -1)
                    if (matIdx in 0 until materials.length()) {
                        val factor = materials.getJSONObject(matIdx)
                            .optJSONObject("pbrMetallicRoughness")
                            ?.optJSONArray("baseColorFactor")
                        if (factor != null && factor.length() >= 3) {
                            val r = (factor.getDouble(0).coerceIn(0.0, 1.0) * 255).toInt()
                            val g = (factor.getDouble(1).coerceIn(0.0, 1.0) * 255).toInt()
                            val b = (factor.getDouble(2).coerceIn(0.0, 1.0) * 255).toInt()
                            baseColorArgb = (0xFFL shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
                            colorPicked = true
                        }
                    }
                }

                val posAcc = accessors.getJSONObject(attrs.getInt("POSITION"))
                val posBv = bufferViews.getJSONObject(posAcc.getInt("bufferView"))
                val posBase = binStart + posBv.optInt("byteOffset", 0) + posAcc.optInt("byteOffset", 0)
                val posStride = posBv.optInt("byteStride", 12).let { if (it <= 0) 12 else it }
                val posCount = posAcc.getInt("count")
                val vOffset = vertList.size / 3

                for (i in 0 until posCount) {
                    val b = posBase + i * posStride
                    if (b + 12 > bytes.size) break
                    vertList.add(buf.getFloat(b))
                    vertList.add(buf.getFloat(b + 4))
                    vertList.add(buf.getFloat(b + 8))
                }

                if (prim.has("indices")) {
                    val idxAcc = accessors.getJSONObject(prim.getInt("indices"))
                    val idxBv = bufferViews.getJSONObject(idxAcc.getInt("bufferView"))
                    val idxBase = binStart + idxBv.optInt("byteOffset", 0) + idxAcc.optInt("byteOffset", 0)
                    val idxCount = idxAcc.getInt("count")
                    val ct = idxAcc.getInt("componentType")

                    fun readIdx(k: Int): Int = when (ct) {
                        COMPONENT_UBYTE -> bytes[idxBase + k].toInt() and 0xFF
                        COMPONENT_USHORT -> buf.getShort(idxBase + k * 2).toInt() and 0xFFFF
                        else -> buf.getInt(idxBase + k * 4)
                    }

                    var k = 0
                    while (k + 2 < idxCount) {
                        triList.add(vOffset + readIdx(k))
                        triList.add(vOffset + readIdx(k + 1))
                        triList.add(vOffset + readIdx(k + 2))
                        k += 3
                    }
                } else {
                    var k = 0
                    while (k + 2 < posCount) {
                        triList.add(vOffset + k)
                        triList.add(vOffset + k + 1)
                        triList.add(vOffset + k + 2)
                        k += 3
                    }
                }
            }
        }

        require(vertList.isNotEmpty() && triList.isNotEmpty()) { "No triangle mesh found in GLB" }
        return normalize(
            name = name,
            raw = vertList.toFloatArray(),
            tris = triList.toIntArray(),
            colorArgb = baseColorArgb,
            format = "GLB v2",
            fileSizeBytes = bytes.size.toLong(),
            meshCount = meshes.length(),
            materialCount = materials?.length() ?: 0,
            textureCount = textures?.length() ?: 0,
            nodeNames = nodeNames,
            meshNames = meshNames,
            materialNames = materialNames
        )
    }

    private fun normalize(
        name: String,
        raw: FloatArray,
        tris: IntArray,
        colorArgb: Long,
        format: String,
        fileSizeBytes: Long,
        meshCount: Int,
        materialCount: Int,
        textureCount: Int,
        nodeNames: List<String>,
        meshNames: List<String>,
        materialNames: List<String>
    ): GlbMeshData {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        var i = 0
        while (i + 2 < raw.size) {
            val x = raw[i]
            val y = raw[i + 1]
            val z = raw[i + 2]
            minX = min(minX, x); maxX = max(maxX, x)
            minY = min(minY, y); maxY = max(maxY, y)
            minZ = min(minZ, z); maxZ = max(maxZ, z)
            i += 3
        }

        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val cz = (minZ + maxZ) * 0.5f
        val span = max(max(maxX - minX, maxY - minY), max(maxZ - minZ, 0.0001f))
        val scale = 2.0f / span

        val out = FloatArray(raw.size)
        i = 0
        while (i + 2 < raw.size) {
            out[i] = (raw[i] - cx) * scale
            out[i + 1] = -(raw[i + 1] - cy) * scale // flip Y for screen coords
            out[i + 2] = (raw[i + 2] - cz) * scale
            i += 3
        }

        val metadata = ModelMetadata(
            format = format,
            fileSizeBytes = fileSizeBytes,
            meshCount = meshCount,
            materialCount = materialCount,
            textureCount = textureCount,
            nodeNames = nodeNames,
            meshNames = meshNames,
            materialNames = materialNames,
            minX = minX, minY = minY, minZ = minZ,
            maxX = maxX, maxY = maxY, maxZ = maxZ
        )
        return GlbMeshData(name, out, tris, colorArgb, metadata)
    }
}
