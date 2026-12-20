package com.vibegodot.app.viewer

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin, zero-dependency exporter for multi-material GLB v2 (binary glTF 2.0)
 * and Wavefront OBJ meshes. Compatible with Godot 4.3 GLTFDocument and GlbParser.
 */
object GlbWriter {
    private const val GLB_MAGIC = 0x46546C67 // "glTF"
    private const val GLB_VERSION = 2
    private const val CHUNK_JSON = 0x4E4F534A // "JSON"
    private const val CHUNK_BIN = 0x004E4942  // "BIN\0"

    private const val COMPONENT_UNSIGNED_SHORT = 5123
    private const val COMPONENT_UNSIGNED_INT = 5125
    private const val COMPONENT_FLOAT = 5126

    private const val TARGET_ARRAY_BUFFER = 34962
    private const val TARGET_ELEMENT_ARRAY_BUFFER = 34963

    fun exportGlb(
        name: String,
        vertices: FloatArray,
        normals: FloatArray,
        triangles: IntArray,
        triMaterials: IntArray,
        materials: List<SculptMaterial>
    ): ByteArray {
        val triCount = triangles.size / 3
        require(vertices.size >= 3 && triCount > 0) { "Cannot export empty mesh" }

        val safeMaterials = if (materials.isEmpty()) listOf(SculptMaterial.defaultMaterial()) else materials

        // Group triangles by material index
        val grouped = LinkedHashMap<Int, ArrayList<Int>>()
        for (t in 0 until triCount) {
            val rawMat = if (t < triMaterials.size) triMaterials[t] else 0
            val matIdx = rawMat.coerceIn(0, safeMaterials.lastIndex)
            val list = grouped.getOrPut(matIdx) { ArrayList() }
            list.add(triangles[t * 3])
            list.add(triangles[t * 3 + 1])
            list.add(triangles[t * 3 + 2])
        }

        val bin = ByteArrayOutputStream()
        val bufferViews = JSONArray()
        val accessors = JSONArray()
        val primitives = JSONArray()

        fun align4() {
            val rem = bin.size() % 4
            if (rem != 0) {
                repeat(4 - rem) { bin.write(0) }
            }
        }

        fun writeFloatBufferView(arr: FloatArray): Pair<Int, Int> {
            align4()
            val offset = bin.size()
            val bb = ByteBuffer.allocate(arr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in arr) bb.putFloat(v)
            val bytes = bb.array()
            bin.write(bytes)
            val bvIdx = bufferViews.length()
            bufferViews.put(
                JSONObject()
                    .put("buffer", 0)
                    .put("byteOffset", offset)
                    .put("byteLength", bytes.size)
                    .put("target", TARGET_ARRAY_BUFFER)
            )
            return bvIdx to arr.size
        }

        fun writeIndexBufferView(indices: IntArray, useUInt32: Boolean): Pair<Int, Int> {
            align4()
            val offset = bin.size()
            val bytes = if (useUInt32) {
                val bb = ByteBuffer.allocate(indices.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (i in indices) bb.putInt(i)
                bb.array()
            } else {
                val bb = ByteBuffer.allocate(indices.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in indices) bb.putShort(i.toShort())
                bb.array()
            }
            bin.write(bytes)
            val bvIdx = bufferViews.length()
            bufferViews.put(
                JSONObject()
                    .put("buffer", 0)
                    .put("byteOffset", offset)
                    .put("byteLength", bytes.size)
                    .put("target", TARGET_ELEMENT_ARRAY_BUFFER)
            )
            return bvIdx to indices.size
        }

        val vTotal = vertices.size / 3
        for ((matIdx, globalIndices) in grouped) {
            // Compact vertex buffer per material primitive
            val remap = HashMap<Int, Int>(min(vTotal, globalIndices.size))
            val localPosList = ArrayList<Float>(globalIndices.size)
            val localNormList = ArrayList<Float>(globalIndices.size)
            val localUvList = ArrayList<Float>((globalIndices.size / 3) * 2)
            val localIdx = IntArray(globalIndices.size)

            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var minZ = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            var maxZ = Float.NEGATIVE_INFINITY

            for (k in globalIndices.indices) {
                val g = globalIndices[k].coerceIn(0, vTotal - 1)
                val mapped = remap[g] ?: run {
                    val newIdx = localPosList.size / 3
                    remap[g] = newIdx
                    val px = vertices[g * 3]
                    val py = vertices[g * 3 + 1]
                    val pz = vertices[g * 3 + 2]
                    localPosList.add(px)
                    localPosList.add(py)
                    localPosList.add(pz)
                    minX = min(minX, px); maxX = max(maxX, px)
                    minY = min(minY, py); maxY = max(maxY, py)
                    minZ = min(minZ, pz); maxZ = max(maxZ, pz)

                    val nx = if (g * 3 + 2 < normals.size) normals[g * 3] else 0f
                    val ny = if (g * 3 + 2 < normals.size) normals[g * 3 + 1] else 1f
                    val nz = if (g * 3 + 2 < normals.size) normals[g * 3 + 2] else 0f
                    localNormList.add(nx)
                    localNormList.add(ny)
                    localNormList.add(nz)
                    // Triplanar box UV projection so exported GLBs accept PBR textures in Godot
                    val anx = kotlin.math.abs(nx)
                    val any = kotlin.math.abs(ny)
                    val anz = kotlin.math.abs(nz)
                    if (any >= anx && any >= anz) {
                        localUvList.add(px * 0.5f + 0.5f)
                        localUvList.add(pz * 0.5f + 0.5f)
                    } else if (anx >= anz) {
                        localUvList.add(pz * 0.5f + 0.5f)
                        localUvList.add(py * 0.5f + 0.5f)
                    } else {
                        localUvList.add(px * 0.5f + 0.5f)
                        localUvList.add(py * 0.5f + 0.5f)
                    }
                    newIdx
                }
                localIdx[k] = mapped
            }

            val localVertCount = localPosList.size / 3
            val posArr = FloatArray(localPosList.size) { localPosList[it] }
            val normArr = FloatArray(localNormList.size) { localNormList[it] }
            val uvArr = FloatArray(localUvList.size) { localUvList[it] }

            val (posBv, _) = writeFloatBufferView(posArr)
            val posAccIdx = accessors.length()
            accessors.put(
                JSONObject()
                    .put("bufferView", posBv)
                    .put("componentType", COMPONENT_FLOAT)
                    .put("count", localVertCount)
                    .put("type", "VEC3")
                    .put("min", JSONArray(listOf(minX.toDouble(), minY.toDouble(), minZ.toDouble())))
                    .put("max", JSONArray(listOf(maxX.toDouble(), maxY.toDouble(), maxZ.toDouble())))
            )

            val (normBv, _) = writeFloatBufferView(normArr)
            val normAccIdx = accessors.length()
            accessors.put(
                JSONObject()
                    .put("bufferView", normBv)
                    .put("componentType", COMPONENT_FLOAT)
                    .put("count", localVertCount)
                    .put("type", "VEC3")
            )

            val (uvBv, _) = writeFloatBufferView(uvArr)
            val uvAccIdx = accessors.length()
            accessors.put(
                JSONObject()
                    .put("bufferView", uvBv)
                    .put("componentType", COMPONENT_FLOAT)
                    .put("count", localVertCount)
                    .put("type", "VEC2")
            )

            val useUInt32 = localVertCount > 65535
            val (idxBv, idxCount) = writeIndexBufferView(localIdx, useUInt32)
            val idxAccIdx = accessors.length()
            accessors.put(
                JSONObject()
                    .put("bufferView", idxBv)
                    .put("componentType", if (useUInt32) COMPONENT_UNSIGNED_INT else COMPONENT_UNSIGNED_SHORT)
                    .put("count", idxCount)
                    .put("type", "SCALAR")
            )

            primitives.put(
                JSONObject()
                    .put(
                        "attributes",
                        JSONObject()
                            .put("POSITION", posAccIdx)
                            .put("NORMAL", normAccIdx)
                            .put("TEXCOORD_0", uvAccIdx)
                    )
                    .put("indices", idxAccIdx)
                    .put("material", matIdx)
                    .put("mode", 4)
            )
        }

        align4()
        val binBytes = bin.toByteArray()

        val matsJson = JSONArray()
        for (m in safeMaterials) {
            val (r, g, b) = parseHexRgb(m.baseColorHex)
            val pbr = JSONObject()
                .put("baseColorFactor", JSONArray(listOf(r, g, b, m.alpha.coerceIn(0.0, 1.0))))
                .put("metallicFactor", m.metallic.coerceIn(0.0, 1.0))
                .put("roughnessFactor", m.roughness.coerceIn(0.0, 1.0))

            val matObj = JSONObject()
                .put("name", m.name)
                .put("pbrMetallicRoughness", pbr)
                .put("doubleSided", m.doubleSided)

            if (m.alpha < 0.999) {
                matObj.put("alphaMode", "BLEND")
            }
            if (m.emissiveStrength > 0.0) {
                val (er, eg, eb) = parseHexRgb(m.emissiveHex)
                val s = m.emissiveStrength.coerceIn(0.0, 1.0)
                matObj.put("emissiveFactor", JSONArray(listOf(er * s, eg * s, eb * s)))
            }
            matsJson.put(matObj)
        }

        val gltf = JSONObject()
            .put("asset", JSONObject().put("version", "2.0").put("generator", "VibeGodot SculptEngine"))
            .put("scene", 0)
            .put("scenes", JSONArray().put(JSONObject().put("nodes", JSONArray().put(0))))
            .put("nodes", JSONArray().put(JSONObject().put("name", name).put("mesh", 0)))
            .put("meshes", JSONArray().put(JSONObject().put("name", name).put("primitives", primitives)))
            .put("materials", matsJson)
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", binBytes.size)))
            .put("bufferViews", bufferViews)
            .put("accessors", accessors)

        val jsonRaw = gltf.toString().toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - (jsonRaw.size % 4)) % 4
        val jsonChunkLen = jsonRaw.size + jsonPad
        val totalLen = 12 + 8 + jsonChunkLen + 8 + binBytes.size

        val out = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(GLB_MAGIC)
        out.putInt(GLB_VERSION)
        out.putInt(totalLen)

        out.putInt(jsonChunkLen)
        out.putInt(CHUNK_JSON)
        out.put(jsonRaw)
        repeat(jsonPad) { out.put(0x20.toByte()) } // space padding required by GLB spec

        out.putInt(binBytes.size)
        out.putInt(CHUNK_BIN)
        out.put(binBytes)

        return out.array()
    }

    fun exportObj(
        name: String,
        vertices: FloatArray,
        normals: FloatArray,
        triangles: IntArray,
        triMaterials: IntArray,
        materials: List<SculptMaterial>
    ): String {
        val sb = StringBuilder(vertices.size * 12)
        sb.append("# Exported by VibeGodot SculptEngine\n")
        sb.append("o ").append(name.ifBlank { "SculptModel" }).append('\n')

        val vCount = vertices.size / 3
        for (i in 0 until vCount) {
            sb.append(
                String.format(
                    Locale.US,
                    "v %.5f %.5f %.5f\n",
                    vertices[i * 3], vertices[i * 3 + 1], vertices[i * 3 + 2]
                )
            )
        }
        val nCount = normals.size / 3
        for (i in 0 until nCount) {
            sb.append(
                String.format(
                    Locale.US,
                    "vn %.5f %.5f %.5f\n",
                    normals[i * 3], normals[i * 3 + 1], normals[i * 3 + 2]
                )
            )
        }

        var lastMat = -1
        val triCount = triangles.size / 3
        for (t in 0 until triCount) {
            val matIdx = if (t < triMaterials.size) triMaterials[t] else 0
            if (matIdx != lastMat && matIdx in materials.indices) {
                sb.append("usemtl ").append(materials[matIdx].name).append('\n')
                lastMat = matIdx
            }
            val a = triangles[t * 3] + 1
            val b = triangles[t * 3 + 1] + 1
            val c = triangles[t * 3 + 2] + 1
            if (nCount >= vCount) {
                sb.append("f $a//$a $b//$b $c//$c\n")
            } else {
                sb.append("f $a $b $c\n")
            }
        }
        return sb.toString()
    }

    fun parseHexRgb(hex: String): Triple<Double, Double, Double> {
        val clean = hex.trim().removePrefix("#")
        val value = clean.toLongOrNull(16) ?: return Triple(0.55, 0.72, 0.85)
        return if (clean.length >= 6) {
            val r = ((value shr 16) and 0xFFL) / 255.0
            val g = ((value shr 8) and 0xFFL) / 255.0
            val b = (value and 0xFFL) / 255.0
            Triple(r, g, b)
        } else {
            Triple(0.55, 0.72, 0.85)
        }
    }

    fun parseHexArgbLong(hex: String): Long {
        val clean = hex.trim().removePrefix("#")
        val v = clean.toLongOrNull(16) ?: return 0xFF88B8D9L
        return if (clean.length == 8) v else (0xFF000000L or (v and 0xFFFFFFL))
    }

    fun clampColor(v: Float): Float = max(0f, min(1f, v))
}
