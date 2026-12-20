package com.vibegodot.app.viewer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class ModelMetadata(
    val format: String,
    val fileSizeBytes: Long,
    val meshCount: Int,
    val materialCount: Int,
    val textureCount: Int,
    val hasEmbeddedTexture: Boolean,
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
            .put("hasEmbeddedTexture", hasEmbeddedTexture)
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

class GlbMeshData(
    val name: String,
    val vertices: FloatArray,         // packed x, y, z (normalized [-1, 1], Y-up for GL)
    val normals: FloatArray,          // packed nx, ny, nz (normalized, same vertex count)
    val uvs: FloatArray?,             // optional packed u, v (same vertex count)
    val triangles: IntArray,          // packed i0, i1, i2
    val baseColorArgb: Long = 0xFF57C8E6L,
    val baseColorTextureBytes: ByteArray? = null,
    val metadata: ModelMetadata,
    val vertexColors: FloatArray? = null // optional packed r, g, b (0..1, same vertex count)
) {
    val vertexCount: Int get() = vertices.size / 3
    val triangleCount: Int get() = triangles.size / 3
}

private class FloatBufferList(initialCap: Int = 256) {
    private var data = FloatArray(initialCap.coerceAtLeast(16))
    var size = 0
        private set

    fun add(v: Float) {
        if (size >= data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }

    fun add3(a: Float, b: Float, c: Float) {
        if (size + 3 > data.size) {
            var next = data.size * 2
            while (next < size + 3) next *= 2
            data = data.copyOf(next)
        }
        data[size++] = a
        data[size++] = b
        data[size++] = c
    }

    fun add2(a: Float, b: Float) {
        if (size + 2 > data.size) {
            var next = data.size * 2
            while (next < size + 2) next *= 2
            data = data.copyOf(next)
        }
        data[size++] = a
        data[size++] = b
    }

    fun toFloatArray(): FloatArray = data.copyOf(size)
}

private class IntBufferList(initialCap: Int = 512) {
    private var data = IntArray(initialCap.coerceAtLeast(16))
    var size = 0
        private set

    fun add(v: Int) {
        if (size >= data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }

    fun clear() {
        size = 0
    }

    operator fun get(index: Int): Int = data[index]

    fun toIntArray(): IntArray = data.copyOf(size)
}

enum class RenderMode(val label: String) {
    SHADED("Shaded"),
    WIRE("Wire"),
    BOTH("Both"),
    NORMALS("Normals")
}

object GlbParser {
    private const val GLB_MAGIC = 0x46546C67
    private const val CHUNK_JSON = 0x4E4F534A
    private const val CHUNK_BIN = 0x004E4942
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
            rawNormals = null,
            uvs = null,
            tris = tris,
            colorArgb = 0xFF57A5FFL,
            textureBytes = null,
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
        val verts = FloatBufferList(2048)
        val tris = IntBufferList(4096)
        val meshNames = ArrayList<String>()
        val materialNames = ArrayList<String>()
        val faceIdx = IntBufferList(16)

        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line[0] == '#') return@forEach
            val parts = line.split(Regex("\\s+"))
            when (parts[0]) {
                "v" -> if (parts.size >= 4) {
                    val x = parts[1].toFloatOrNull() ?: return@forEach
                    val y = parts[2].toFloatOrNull() ?: return@forEach
                    val z = parts[3].toFloatOrNull() ?: return@forEach
                    verts.add3(x, y, z)
                }
                "f" -> if (parts.size >= 4) {
                    val totalVerts = verts.size / 3
                    faceIdx.clear()
                    for (i in 1 until parts.size) {
                        val tok = parts[i]
                        val slash = tok.indexOf('/')
                        val numStr = if (slash >= 0) tok.substring(0, slash) else tok
                        val rawIdx = numStr.toIntOrNull() ?: continue
                        val resolved = if (rawIdx < 0) totalVerts + rawIdx else rawIdx - 1
                        if (resolved in 0 until totalVerts) {
                            faceIdx.add(resolved)
                        }
                    }
                    for (k in 1 until faceIdx.size - 1) {
                        tris.add(faceIdx[0])
                        tris.add(faceIdx[k])
                        tris.add(faceIdx[k + 1])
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

        require(verts.size > 0 && tris.size > 0) { "No triangle geometry found in OBJ" }
        return normalize(
            name = name,
            raw = verts.toFloatArray(),
            rawNormals = null,
            uvs = null,
            tris = tris.toIntArray(),
            colorArgb = 0xFF7CE0C3L,
            textureBytes = null,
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
        require(buf.getInt(0) == GLB_MAGIC) { "Invalid GLB header magic" }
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
                CHUNK_JSON -> jsonDoc = JSONObject(String(bytes, offset, chunkLen, Charsets.UTF_8))
                CHUNK_BIN -> {
                    binStart = offset
                    binLen = chunkLen
                }
            }
            offset += chunkLen
        }

        val doc = jsonDoc ?: throw IllegalArgumentException("GLB missing JSON chunk")
        if (binStart < 0 || binLen <= 0) throw IllegalArgumentException("GLB missing BIN chunk")

        val accessors = doc.optJSONArray("accessors") ?: throw IllegalArgumentException("GLB missing accessors")
        val bufferViews = doc.optJSONArray("bufferViews") ?: throw IllegalArgumentException("GLB missing bufferViews")
        val meshes = doc.optJSONArray("meshes") ?: throw IllegalArgumentException("GLB missing meshes")
        val materials = doc.optJSONArray("materials")
        val nodes = doc.optJSONArray("nodes")
        val textures = doc.optJSONArray("textures")
        val images = doc.optJSONArray("images")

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

        val vertBuf = FloatBufferList(4096)
        val normBuf = FloatBufferList(4096)
        val uvBuf = FloatBufferList(2048)
        val triBuf = IntBufferList(8192)
        var anyNormals = true
        var anyUvs = true
        var baseColorArgb = 0xFF57C8E6L
        var colorPicked = false
        var embeddedTexture: ByteArray? = null

        for (m in 0 until meshes.length()) {
            val meshObj = meshes.getJSONObject(m)
            val mn = meshObj.optString("name", "")
            if (mn.isNotBlank()) meshNames.add(mn)
            val prims = meshObj.optJSONArray("primitives") ?: continue
            for (p in 0 until prims.length()) {
                val prim = prims.getJSONObject(p)
                if (prim.optInt("mode", 4) != 4) continue
                val attrs = prim.optJSONObject("attributes") ?: continue
                if (!attrs.has("POSITION")) continue

                if (!colorPicked && prim.has("material") && materials != null) {
                    val matIdx = prim.optInt("material", -1)
                    if (matIdx in 0 until materials.length()) {
                        val pbr = materials.getJSONObject(matIdx).optJSONObject("pbrMetallicRoughness")
                        pbr?.optJSONArray("baseColorFactor")?.let { factor ->
                            if (factor.length() >= 3) {
                                val r = (factor.getDouble(0).coerceIn(0.0, 1.0) * 255).toInt()
                                val g = (factor.getDouble(1).coerceIn(0.0, 1.0) * 255).toInt()
                                val b = (factor.getDouble(2).coerceIn(0.0, 1.0) * 255).toInt()
                                baseColorArgb = (0xFFL shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
                                colorPicked = true
                            }
                        }
                        // Extract embedded baseColorTexture image bytes if present
                        if (embeddedTexture == null && textures != null && images != null) {
                            val texIdx = pbr?.optJSONObject("baseColorTexture")?.optInt("index", -1) ?: -1
                            if (texIdx in 0 until textures.length()) {
                                val srcIdx = textures.getJSONObject(texIdx).optInt("source", -1)
                                if (srcIdx in 0 until images.length()) {
                                    val imgBvIdx = images.getJSONObject(srcIdx).optInt("bufferView", -1)
                                    if (imgBvIdx in 0 until bufferViews.length()) {
                                        val imgBv = bufferViews.getJSONObject(imgBvIdx)
                                        val imgStart = binStart + imgBv.optInt("byteOffset", 0)
                                        val imgLen = imgBv.optInt("byteLength", 0)
                                        if (imgStart >= 0 && imgLen > 0 && imgStart + imgLen <= bytes.size) {
                                            embeddedTexture = bytes.copyOfRange(imgStart, imgStart + imgLen)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val posAcc = accessors.getJSONObject(attrs.getInt("POSITION"))
                val posBv = bufferViews.getJSONObject(posAcc.getInt("bufferView"))
                val posBase = binStart + posBv.optInt("byteOffset", 0) + posAcc.optInt("byteOffset", 0)
                val posStride = posBv.optInt("byteStride", 12).let { if (it <= 0) 12 else it }
                val posCount = posAcc.getInt("count")
                val vOffset = vertBuf.size / 3

                for (i in 0 until posCount) {
                    val b = posBase + i * posStride
                    if (b + 12 > bytes.size) break
                    vertBuf.add3(buf.getFloat(b), buf.getFloat(b + 4), buf.getFloat(b + 8))
                }

                if (attrs.has("NORMAL")) {
                    val nAcc = accessors.getJSONObject(attrs.getInt("NORMAL"))
                    val nBv = bufferViews.getJSONObject(nAcc.getInt("bufferView"))
                    val nBase = binStart + nBv.optInt("byteOffset", 0) + nAcc.optInt("byteOffset", 0)
                    val nStride = nBv.optInt("byteStride", 12).let { if (it <= 0) 12 else it }
                    for (i in 0 until posCount) {
                        val b = nBase + i * nStride
                        if (b + 12 > bytes.size) break
                        normBuf.add3(buf.getFloat(b), buf.getFloat(b + 4), buf.getFloat(b + 8))
                    }
                } else {
                    anyNormals = false
                }

                if (attrs.has("TEXCOORD_0")) {
                    val tAcc = accessors.getJSONObject(attrs.getInt("TEXCOORD_0"))
                    val tBv = bufferViews.getJSONObject(tAcc.getInt("bufferView"))
                    val tBase = binStart + tBv.optInt("byteOffset", 0) + tAcc.optInt("byteOffset", 0)
                    val tStride = tBv.optInt("byteStride", 8).let { if (it <= 0) 8 else it }
                    for (i in 0 until posCount) {
                        val b = tBase + i * tStride
                        if (b + 8 > bytes.size) break
                        uvBuf.add2(buf.getFloat(b), buf.getFloat(b + 4))
                    }
                } else {
                    anyUvs = false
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
                        triBuf.add(vOffset + readIdx(k))
                        triBuf.add(vOffset + readIdx(k + 1))
                        triBuf.add(vOffset + readIdx(k + 2))
                        k += 3
                    }
                } else {
                    var k = 0
                    while (k + 2 < posCount) {
                        triBuf.add(vOffset + k)
                        triBuf.add(vOffset + k + 1)
                        triBuf.add(vOffset + k + 2)
                        k += 3
                    }
                }
            }
        }

        require(vertBuf.size > 0 && triBuf.size > 0) { "No triangle mesh found in GLB" }
        val finalVerts = vertBuf.toFloatArray()
        val finalNorms = if (anyNormals && normBuf.size == finalVerts.size) normBuf.toFloatArray() else null
        val finalUvs = if (anyUvs && uvBuf.size == (finalVerts.size / 3) * 2) uvBuf.toFloatArray() else null

        return normalize(
            name = name,
            raw = finalVerts,
            rawNormals = finalNorms,
            uvs = finalUvs,
            tris = triBuf.toIntArray(),
            colorArgb = baseColorArgb,
            textureBytes = embeddedTexture,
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

    private fun computeSmoothNormals(verts: FloatArray, tris: IntArray): FloatArray {
        val norms = FloatArray(verts.size)
        var t = 0
        while (t + 2 < tris.size) {
            val i0 = tris[t] * 3
            val i1 = tris[t + 1] * 3
            val i2 = tris[t + 2] * 3
            t += 3
            if (i0 + 2 >= verts.size || i1 + 2 >= verts.size || i2 + 2 >= verts.size) continue
            val e1x = verts[i1] - verts[i0]
            val e1y = verts[i1 + 1] - verts[i0 + 1]
            val e1z = verts[i1 + 2] - verts[i0 + 2]
            val e2x = verts[i2] - verts[i0]
            val e2y = verts[i2 + 1] - verts[i0 + 1]
            val e2z = verts[i2 + 2] - verts[i0 + 2]
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            norms[i0] += nx; norms[i0 + 1] += ny; norms[i0 + 2] += nz
            norms[i1] += nx; norms[i1 + 1] += ny; norms[i1 + 2] += nz
            norms[i2] += nx; norms[i2 + 1] += ny; norms[i2 + 2] += nz
        }
        var i = 0
        while (i + 2 < norms.size) {
            val len = hypot(hypot(norms[i], norms[i + 1]), norms[i + 2])
            if (len > 0.00001f) {
                norms[i] /= len
                norms[i + 1] /= len
                norms[i + 2] /= len
            } else {
                norms[i + 1] = 1f
            }
            i += 3
        }
        return norms
    }

    private fun normalize(
        name: String,
        raw: FloatArray,
        rawNormals: FloatArray?,
        uvs: FloatArray?,
        tris: IntArray,
        colorArgb: Long,
        textureBytes: ByteArray?,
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
            val x = raw[i]; val y = raw[i + 1]; val z = raw[i + 2]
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
            out[i + 1] = (raw[i + 1] - cy) * scale // Y-up for GLES 3.0
            out[i + 2] = (raw[i + 2] - cz) * scale
            i += 3
        }

        val norms = rawNormals ?: computeSmoothNormals(out, tris)
        val metadata = ModelMetadata(
            format = format,
            fileSizeBytes = fileSizeBytes,
            meshCount = meshCount,
            materialCount = materialCount,
            textureCount = textureCount,
            hasEmbeddedTexture = textureBytes != null,
            nodeNames = nodeNames,
            meshNames = meshNames,
            materialNames = materialNames,
            minX = minX, minY = minY, minZ = minZ,
            maxX = maxX, maxY = maxY, maxZ = maxZ
        )
        return GlbMeshData(name, out, norms, uvs, tris, colorArgb, textureBytes, metadata)
    }
}
