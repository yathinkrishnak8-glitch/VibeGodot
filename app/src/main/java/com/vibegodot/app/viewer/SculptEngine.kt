package com.vibegodot.app.viewer

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class SculptMaterial(
    val name: String = "Clay",
    val baseColorHex: String = "#9EB3C2",
    val metallic: Double = 0.05,
    val roughness: Double = 0.65,
    val emissiveHex: String = "#000000",
    val emissiveStrength: Double = 0.0,
    val alpha: Double = 1.0,
    val doubleSided: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("color", baseColorHex)
        .put("metallic", metallic)
        .put("roughness", roughness)
        .put("emissive", emissiveHex)
        .put("emissiveStrength", emissiveStrength)
        .put("alpha", alpha)
        .put("doubleSided", doubleSided)

    companion object {
        fun defaultMaterial() = SculptMaterial()
    }
}

enum class SculptBrush(val id: String, val label: String) {
    INFLATE("inflate", "Inflate"),
    DEFLATE("deflate", "Deflate"),
    PUSH("push", "Push"),
    GRAB("grab", "Grab"),
    SMOOTH("smooth", "Smooth"),
    FLATTEN("flatten", "Flatten"),
    PINCH("pinch", "Pinch"),
    CREASE("crease", "Crease"),
    CLAY("clay", "Clay");

    companion object {
        fun fromId(raw: String): SculptBrush =
            entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) } ?: INFLATE
    }
}

private class SculptSnapshot(
    val name: String,
    val vertices: FloatArray,
    val triangles: IntArray,
    val triMaterials: IntArray,
    val materials: List<SculptMaterial>
)

private class RawMesh(
    val vertices: FloatArray,
    val triangles: IntArray
)

/**
 * Thread-safe, zero-dependency, offline 3D sculpting engine built for both
 * AI MCP control (multi-part constructive modeling, lathe, tubes, brushes, fBm noise,
 * subdivision, PBR materials) and direct touch sculpting inside Tab 3.
 *
 * Output winding is standard glTF 2.0 / OpenGL ES 3.0 right-handed CCW outward.
 */
object SculptEngine {
    private const val MAX_UNDO = 20
    const val MAX_TRIANGLES = 60_000

    private var modelName = "SculptModel"
    private var vertices = FloatArray(0)
    private var normals = FloatArray(0)
    private var triangles = IntArray(0)
    private var triMaterials = IntArray(0)
    private val materials = ArrayList<SculptMaterial>()

    private val undoStack = ArrayDeque<SculptSnapshot>()
    private val redoStack = ArrayDeque<SculptSnapshot>()

    init {
        resetInternal(
            name = "SculptSphere",
            primitive = "icosphere",
            args = JSONObject().put("subdivisions", 2).put("radius", 0.75)
        )
    }

    @Synchronized
    fun create(name: String, primitive: String, args: JSONObject = JSONObject()): JSONObject {
        pushUndo()
        resetInternal(name.ifBlank { "SculptModel" }, primitive, args)
        return infoJson()
    }

    @Synchronized
    fun addPart(primitive: String, args: JSONObject): JSONObject {
        pushUndo()
        val matIdx = resolveOrCreateMaterial(args)
        val raw = buildPrimitive(primitive, args)
        val transformed = transformVertices(
            raw.vertices,
            pos = readVec3(args.optJSONArray("position"), 0f, 0f, 0f),
            rotDeg = readVec3(args.optJSONArray("rotation_deg"), 0f, 0f, 0f),
            scale = readVec3(args.optJSONArray("scale"), 1f, 1f, 1f)
        )

        val currentTriCount = triangles.size / 3
        val addedTriCount = raw.triangles.size / 3
        require(currentTriCount + addedTriCount <= MAX_TRIANGLES) {
            "Adding $addedTriCount tris would exceed mobile limit ($MAX_TRIANGLES)"
        }

        val vOffset = vertices.size / 3
        val newVerts = FloatArray(vertices.size + transformed.size)
        vertices.copyInto(newVerts, 0)
        transformed.copyInto(newVerts, vertices.size)

        val newTris = IntArray(triangles.size + raw.triangles.size)
        triangles.copyInto(newTris, 0)
        for (i in raw.triangles.indices) {
            newTris[triangles.size + i] = raw.triangles[i] + vOffset
        }

        val newTriMats = IntArray(currentTriCount + addedTriCount)
        triMaterials.copyInto(newTriMats, 0)
        for (t in 0 until addedTriCount) {
            newTriMats[currentTriCount + t] = matIdx
        }

        vertices = newVerts
        triangles = newTris
        triMaterials = newTriMats
        normals = computeSmoothNormals(vertices, triangles)
        return infoJson()
    }

    @Synchronized
    fun applyBrush(
        brush: SculptBrush,
        center: FloatArray,
        radius: Float,
        strength: Float,
        direction: FloatArray? = null,
        symmetryX: Boolean = false,
        symmetryY: Boolean = false,
        symmetryZ: Boolean = false,
        recordUndo: Boolean = true
    ): JSONObject {
        if (vertices.isEmpty() || triangles.isEmpty()) return infoJson()
        if (recordUndo) pushUndo()

        val r = radius.coerceIn(0.01f, 50f)
        val s = strength.coerceIn(-2.0f, 2.0f)

        val centers = ArrayList<Pair<FloatArray, FloatArray?>>(8)
        val sxList = if (symmetryX) listOf(1f, -1f) else listOf(1f)
        val syList = if (symmetryY) listOf(1f, -1f) else listOf(1f)
        val szList = if (symmetryZ) listOf(1f, -1f) else listOf(1f)
        for (sx in sxList) {
            for (sy in syList) {
                for (sz in szList) {
                    val c = floatArrayOf(center[0] * sx, center[1] * sy, center[2] * sz)
                    val d = direction?.let { floatArrayOf(it[0] * sx, it[1] * sy, it[2] * sz) }
                    centers.add(c to d)
                }
            }
        }

        val vCount = vertices.size / 3
        val needsNeighbors = brush == SculptBrush.SMOOTH
        val neighbors = if (needsNeighbors) buildAdjacency(vCount, triangles) else null

        var touchedVerts = 0
        for ((c, dir) in centers) {
            val r2 = r * r

            // Precompute local average position & normal for flatten/clay
            var avgX = 0f; var avgY = 0f; var avgZ = 0f
            var avgNx = 0f; var avgNy = 0f; var avgNz = 0f
            var avgCount = 0
            if (brush == SculptBrush.FLATTEN || brush == SculptBrush.CLAY) {
                for (i in 0 until vCount) {
                    val dx = vertices[i * 3] - c[0]
                    val dy = vertices[i * 3 + 1] - c[1]
                    val dz = vertices[i * 3 + 2] - c[2]
                    if (dx * dx + dy * dy + dz * dz <= r2) {
                        avgX += vertices[i * 3]
                        avgY += vertices[i * 3 + 1]
                        avgZ += vertices[i * 3 + 2]
                        avgNx += normals[i * 3]
                        avgNy += normals[i * 3 + 1]
                        avgNz += normals[i * 3 + 2]
                        avgCount++
                    }
                }
                if (avgCount > 0) {
                    avgX /= avgCount; avgY /= avgCount; avgZ /= avgCount
                    val nl = hypot(hypot(avgNx, avgNy), avgNz).coerceAtLeast(1e-5f)
                    avgNx /= nl; avgNy /= nl; avgNz /= nl
                }
            }

            val updated = if (needsNeighbors) vertices.copyOf() else vertices
            val dirLen = dir?.let { hypot(hypot(it[0], it[1]), it[2]).coerceAtLeast(1e-5f) } ?: 1f
            val dirX = if (dir != null) dir[0] / dirLen else 0f
            val dirY = if (dir != null) dir[1] / dirLen else 1f
            val dirZ = if (dir != null) dir[2] / dirLen else 0f

            for (i in 0 until vCount) {
                val base = i * 3
                val px = vertices[base]
                val py = vertices[base + 1]
                val pz = vertices[base + 2]
                val dx = px - c[0]
                val dy = py - c[1]
                val dz = pz - c[2]
                val d2 = dx * dx + dy * dy + dz * dz
                if (d2 > r2) continue

                val dist = sqrt(d2)
                val t = (dist / r).coerceIn(0f, 1f)
                val oneMinusT2 = 1f - t * t
                val w = oneMinusT2 * oneMinusT2
                touchedVerts++

                when (brush) {
                    SculptBrush.INFLATE -> {
                        updated[base] = px + normals[base] * (s * w * r * 0.25f)
                        updated[base + 1] = py + normals[base + 1] * (s * w * r * 0.25f)
                        updated[base + 2] = pz + normals[base + 2] * (s * w * r * 0.25f)
                    }
                    SculptBrush.DEFLATE -> {
                        updated[base] = px - normals[base] * (s * w * r * 0.25f)
                        updated[base + 1] = py - normals[base + 1] * (s * w * r * 0.25f)
                        updated[base + 2] = pz - normals[base + 2] * (s * w * r * 0.25f)
                    }
                    SculptBrush.PUSH, SculptBrush.GRAB -> {
                        val mag = s * w * r * 0.35f
                        updated[base] = px + dirX * mag
                        updated[base + 1] = py + dirY * mag
                        updated[base + 2] = pz + dirZ * mag
                    }
                    SculptBrush.PINCH -> {
                        val pull = (s * w * 0.45f).coerceIn(-0.9f, 0.9f)
                        updated[base] = px - dx * pull
                        updated[base + 1] = py - dy * pull
                        updated[base + 2] = pz - dz * pull
                    }
                    SculptBrush.CREASE -> {
                        val steep = (1f - t).let { it * it * it }
                        val pull = (s * steep * 0.32f).coerceIn(-0.8f, 0.8f)
                        val indent = s * steep * r * 0.22f
                        updated[base] = px - dx * pull - normals[base] * indent
                        updated[base + 1] = py - dy * pull - normals[base + 1] * indent
                        updated[base + 2] = pz - dz * pull - normals[base + 2] * indent
                    }
                    SculptBrush.FLATTEN -> {
                        if (avgCount > 0) {
                            val planeDist = (px - avgX) * avgNx + (py - avgY) * avgNy + (pz - avgZ) * avgNz
                            val factor = (s * w * 0.65f).coerceIn(-1f, 1f)
                            updated[base] = px - avgNx * planeDist * factor
                            updated[base + 1] = py - avgNy * planeDist * factor
                            updated[base + 2] = pz - avgNz * planeDist * factor
                        }
                    }
                    SculptBrush.CLAY -> {
                        if (avgCount > 0) {
                            val planeDist = (px - avgX) * avgNx + (py - avgY) * avgNy + (pz - avgZ) * avgNz
                            val factor = (s * w * 0.4f).coerceIn(-1f, 1f)
                            val lift = s * w * r * 0.14f
                            updated[base] = px - avgNx * planeDist * factor + avgNx * lift
                            updated[base + 1] = py - avgNy * planeDist * factor + avgNy * lift
                            updated[base + 2] = pz - avgNz * planeDist * factor + avgNz * lift
                        }
                    }
                    SculptBrush.SMOOTH -> {
                        val nbrs = neighbors?.get(i)
                        if (nbrs != null && nbrs.isNotEmpty()) {
                            var sx = 0f; var sy = 0f; var sz = 0f
                            for (nb in nbrs) {
                                sx += vertices[nb * 3]
                                sy += vertices[nb * 3 + 1]
                                sz += vertices[nb * 3 + 2]
                            }
                            val inv = 1f / nbrs.size
                            val blend = (s * w * 0.65f).coerceIn(0f, 1f)
                            updated[base] = px + (sx * inv - px) * blend
                            updated[base + 1] = py + (sy * inv - py) * blend
                            updated[base + 2] = pz + (sz * inv - pz) * blend
                        }
                    }
                }
            }
            if (needsNeighbors) vertices = updated
        }

        normals = computeSmoothNormals(vertices, triangles)
        return infoJson().put("touchedVertices", touchedVerts)
    }

    /**
     * Ray-casts in normalized viewer space ([-1, 1] scaled around center, matching GlbParser.normalize)
     * and applies the selected brush directly to the hit surface point.
     */
    @Synchronized
    fun brushAtNormalizedRay(
        rayOriginNorm: FloatArray,
        rayDirNorm: FloatArray,
        brush: SculptBrush,
        radius: Float,
        strength: Float,
        symmetryX: Boolean,
        recordUndo: Boolean
    ): Boolean {
        if (vertices.isEmpty() || triangles.isEmpty()) return false
        val (cx, cy, cz, scale) = computeNormalization()
        if (scale <= 1e-6f) return false

        // Transform ray from normalized viewer space back into sculpt object space
        val ox = rayOriginNorm[0] / scale + cx
        val oy = rayOriginNorm[1] / scale + cy
        val oz = rayOriginNorm[2] / scale + cz
        val dx = rayDirNorm[0]
        val dy = rayDirNorm[1]
        val dz = rayDirNorm[2]
        val dLen = hypot(hypot(dx, dy), dz).coerceAtLeast(1e-6f)
        val rx = dx / dLen; val ry = dy / dLen; val rz = dz / dLen

        val triCount = triangles.size / 3
        var bestT = Float.POSITIVE_INFINITY
        var hitX = 0f; var hitY = 0f; var hitZ = 0f
        var hitNx = 0f; var hitNy = 1f; var hitNz = 0f

        for (t in 0 until triCount) {
            val i0 = triangles[t * 3] * 3
            val i1 = triangles[t * 3 + 1] * 3
            val i2 = triangles[t * 3 + 2] * 3
            val hit = intersectRayTriangle(
                ox, oy, oz, rx, ry, rz,
                vertices[i0], vertices[i0 + 1], vertices[i0 + 2],
                vertices[i1], vertices[i1 + 1], vertices[i1 + 2],
                vertices[i2], vertices[i2 + 1], vertices[i2 + 2]
            )
            if (hit != null && hit < bestT) {
                bestT = hit
                hitX = ox + rx * hit
                hitY = oy + ry * hit
                hitZ = oz + rz * hit
                val e1x = vertices[i1] - vertices[i0]; val e1y = vertices[i1 + 1] - vertices[i0 + 1]; val e1z = vertices[i1 + 2] - vertices[i0 + 2]
                val e2x = vertices[i2] - vertices[i0]; val e2y = vertices[i2 + 1] - vertices[i0 + 1]; val e2z = vertices[i2 + 2] - vertices[i0 + 2]
                var nx = e1y * e2z - e1z * e2y
                var ny = e1z * e2x - e1x * e2z
                var nz = e1x * e2y - e1y * e2x
                val nl = hypot(hypot(nx, ny), nz).coerceAtLeast(1e-5f)
                hitNx = nx / nl; hitNy = ny / nl; hitNz = nz / nl
            }
        }

        if (!bestT.isFinite()) return false
        val objRadius = radius / scale
        applyBrush(
            brush = brush,
            center = floatArrayOf(hitX, hitY, hitZ),
            radius = objRadius,
            strength = strength,
            direction = floatArrayOf(hitNx, hitNy, hitNz),
            symmetryX = symmetryX,
            recordUndo = recordUndo
        )
        return true
    }

    @Synchronized
    fun applyOp(op: String, params: JSONObject = JSONObject()): JSONObject {
        when (op.trim().lowercase()) {
            "subdivide" -> {
                pushUndo()
                subdivideOnce()
            }
            "noise_displace", "noise" -> {
                pushUndo()
                val amp = params.optDouble("amplitude", 0.08).toFloat()
                val freq = params.optDouble("frequency", 3.0).toFloat()
                val octaves = params.optInt("octaves", 3).coerceIn(1, 6)
                val seed = params.optInt("seed", 42)
                val axis = readVec3(params.optJSONArray("axis"), 1f, 1f, 1f)
                val radial = params.optBoolean("along_normal", true)
                val vCount = vertices.size / 3
                for (i in 0 until vCount) {
                    val b = i * 3
                    val n = fbm3D(
                        vertices[b] * freq + seed * 1.37f,
                        vertices[b + 1] * freq + seed * 2.13f,
                        vertices[b + 2] * freq + seed * 0.71f,
                        octaves
                    )
                    if (radial) {
                        vertices[b] += normals[b] * n * amp * axis[0]
                        vertices[b + 1] += normals[b + 1] * n * amp * axis[1]
                        vertices[b + 2] += normals[b + 2] * n * amp * axis[2]
                    } else {
                        vertices[b] += n * amp * axis[0]
                        vertices[b + 1] += n * amp * axis[1]
                        vertices[b + 2] += n * amp * axis[2]
                    }
                }
                normals = computeSmoothNormals(vertices, triangles)
            }
            "smooth_all", "smooth" -> {
                pushUndo()
                val iterations = params.optInt("iterations", 2).coerceIn(1, 15)
                val factor = params.optDouble("factor", 0.45).toFloat().coerceIn(0.01f, 0.95f)
                val vCount = vertices.size / 3
                val adj = buildAdjacency(vCount, triangles)
                repeat(iterations) {
                    val next = vertices.copyOf()
                    for (i in 0 until vCount) {
                        val nbrs = adj[i]
                        if (nbrs.isEmpty()) continue
                        var sx = 0f; var sy = 0f; var sz = 0f
                        for (nb in nbrs) {
                            sx += vertices[nb * 3]
                            sy += vertices[nb * 3 + 1]
                            sz += vertices[nb * 3 + 2]
                        }
                        val inv = 1f / nbrs.size
                        next[i * 3] += (sx * inv - vertices[i * 3]) * factor
                        next[i * 3 + 1] += (sy * inv - vertices[i * 3 + 1]) * factor
                        next[i * 3 + 2] += (sz * inv - vertices[i * 3 + 2]) * factor
                    }
                    vertices = next
                }
                normals = computeSmoothNormals(vertices, triangles)
            }
            "auto_ground", "ground" -> {
                pushUndo()
                val targetY = params.optDouble("ground_y", 0.0).toFloat()
                val b = bounds()
                if (b.size == 6) {
                    val shift = targetY - b[1]
                    var i = 1
                    while (i < vertices.size) {
                        vertices[i] += shift
                        i += 3
                    }
                }
            }
            "center" -> {
                pushUndo()
                val b = bounds()
                if (b.size == 6) {
                    val includeY = params.optBoolean("include_y", true)
                    val cx = (b[0] + b[3]) * 0.5f
                    val cy = if (includeY) (b[1] + b[4]) * 0.5f else 0f
                    val cz = (b[2] + b[5]) * 0.5f
                    var i = 0
                    while (i + 2 < vertices.size) {
                        vertices[i] -= cx
                        vertices[i + 1] -= cy
                        vertices[i + 2] -= cz
                        i += 3
                    }
                }
            }
            "scale" -> {
                pushUndo()
                val sArr = params.optJSONArray("value") ?: params.optJSONArray("scale")
                val uniform = params.optDouble("factor", 1.0).toFloat()
                val sc = if (sArr != null) readVec3(sArr, 1f, 1f, 1f) else floatArrayOf(uniform, uniform, uniform)
                var i = 0
                while (i + 2 < vertices.size) {
                    vertices[i] *= sc[0]
                    vertices[i + 1] *= sc[1]
                    vertices[i + 2] *= sc[2]
                    i += 3
                }
                normals = computeSmoothNormals(vertices, triangles)
            }
            "translate" -> {
                pushUndo()
                val t = readVec3(params.optJSONArray("value") ?: params.optJSONArray("offset"), 0f, 0f, 0f)
                var i = 0
                while (i + 2 < vertices.size) {
                    vertices[i] += t[0]
                    vertices[i + 1] += t[1]
                    vertices[i + 2] += t[2]
                    i += 3
                }
            }
            "rotate" -> {
                pushUndo()
                val r = readVec3(params.optJSONArray("value") ?: params.optJSONArray("rotation_deg"), 0f, 0f, 0f)
                vertices = transformVertices(vertices, floatArrayOf(0f, 0f, 0f), r, floatArrayOf(1f, 1f, 1f))
                normals = computeSmoothNormals(vertices, triangles)
            }
            "set_material", "material" -> {
                pushUndo()
                val idx = resolveOrCreateMaterial(params)
                if (params.optBoolean("apply_all", false)) {
                    for (i in triMaterials.indices) triMaterials[i] = idx
                }
            }
            "recompute_normals", "normals" -> {
                normals = computeSmoothNormals(vertices, triangles)
            }
            "rename" -> {
                val n = params.optString("name", "").trim()
                if (n.isNotEmpty()) modelName = n
            }
            else -> throw IllegalArgumentException("Unknown sculpt_op: $op (supported: subdivide, noise_displace, smooth_all, auto_ground, center, scale, translate, rotate, set_material, recompute_normals, rename)")
        }
        return infoJson()
    }

    @Synchronized
    fun undo(): JSONObject {
        val snap = undoStack.removeLastOrNull() ?: return infoJson().put("undone", false)
        redoStack.addLast(captureSnapshot())
        restoreSnapshot(snap)
        return infoJson().put("undone", true)
    }

    @Synchronized
    fun redo(): JSONObject {
        val snap = redoStack.removeLastOrNull() ?: return infoJson().put("redone", false)
        undoStack.addLast(captureSnapshot())
        restoreSnapshot(snap)
        return infoJson().put("redone", true)
    }

    @Synchronized
    fun exportGlbBytes(): ByteArray = GlbWriter.exportGlb(
        name = modelName,
        vertices = vertices,
        normals = normals,
        triangles = triangles,
        triMaterials = triMaterials,
        materials = materials
    )

    @Synchronized
    fun exportObjString(): String = GlbWriter.exportObj(
        name = modelName,
        vertices = vertices,
        normals = normals,
        triangles = triangles,
        triMaterials = triMaterials,
        materials = materials
    )

    @Synchronized
    fun toGlbMeshData(): GlbMeshData {
        val (cx, cy, cz, scale) = computeNormalization()
        val outVerts = FloatArray(vertices.size)
        var i = 0
        while (i + 2 < vertices.size) {
            outVerts[i] = (vertices[i] - cx) * scale
            outVerts[i + 1] = (vertices[i + 1] - cy) * scale
            outVerts[i + 2] = (vertices[i + 2] - cz) * scale
            i += 3
        }
        val b = bounds()
        val primaryColor = materials.firstOrNull()?.baseColorHex ?: "#9EB3C2"
        val vCount = vertices.size / 3
        val vColors = if (materials.size > 1 && triangles.isNotEmpty()) {
            val cols = FloatArray(vCount * 3)
            val seen = BooleanArray(vCount)
            val triCount = triangles.size / 3
            val matRgb = materials.map { GlbWriter.parseHexRgb(it.baseColorHex) }
            for (t in 0 until triCount) {
                val mIdx = (if (t < triMaterials.size) triMaterials[t] else 0).coerceIn(0, matRgb.lastIndex)
                val (r, g, bl) = matRgb[mIdx]
                for (k in 0..2) {
                    val vi = triangles[t * 3 + k]
                    if (vi in 0 until vCount && !seen[vi]) {
                        seen[vi] = true
                        cols[vi * 3] = r.toFloat()
                        cols[vi * 3 + 1] = g.toFloat()
                        cols[vi * 3 + 2] = bl.toFloat()
                    }
                }
            }
            cols
        } else null
        val meta = ModelMetadata(
            format = "Sculpt",
            fileSizeBytes = 0L,
            meshCount = 1,
            materialCount = materials.size.coerceAtLeast(1),
            textureCount = 0,
            hasEmbeddedTexture = false,
            nodeNames = listOf(modelName),
            meshNames = listOf(modelName),
            materialNames = materials.map { it.name },
            minX = b[0], minY = b[1], minZ = b[2],
            maxX = b[3], maxY = b[4], maxZ = b[5]
        )
        return GlbMeshData(
            name = modelName,
            vertices = outVerts,
            normals = normals.copyOf(),
            uvs = null,
            triangles = triangles.copyOf(),
            baseColorArgb = GlbWriter.parseHexArgbLong(primaryColor),
            baseColorTextureBytes = null,
            metadata = meta,
            vertexColors = vColors
        )
    }

    @Synchronized
    fun infoJson(): JSONObject {
        val b = bounds()
        val matsArr = JSONArray()
        materials.forEach { matsArr.put(it.toJson()) }
        return JSONObject()
            .put("ok", true)
            .put("name", modelName)
            .put("vertexCount", vertices.size / 3)
            .put("triangleCount", triangles.size / 3)
            .put("maxTriangles", MAX_TRIANGLES)
            .put("undoDepth", undoStack.size)
            .put("redoDepth", redoStack.size)
            .put("materials", matsArr)
            .put(
                "bounds",
                JSONObject()
                    .put("min", JSONArray(listOf(b[0].toDouble(), b[1].toDouble(), b[2].toDouble())))
                    .put("max", JSONArray(listOf(b[3].toDouble(), b[4].toDouble(), b[5].toDouble())))
                    .put("size", JSONArray(listOf((b[3] - b[0]).toDouble(), (b[4] - b[1]).toDouble(), (b[5] - b[2]).toDouble())))
            )
    }

    // ---- Internal state helpers ----

    private fun resetInternal(name: String, primitive: String, args: JSONObject) {
        modelName = name
        materials.clear()
        val matIdx = resolveOrCreateMaterial(args)
        val raw = buildPrimitive(primitive, args)
        val pos = readVec3(args.optJSONArray("position"), 0f, 0f, 0f)
        val rot = readVec3(args.optJSONArray("rotation_deg"), 0f, 0f, 0f)
        val scl = readVec3(args.optJSONArray("scale"), 1f, 1f, 1f)
        vertices = transformVertices(raw.vertices, pos, rot, scl)
        triangles = raw.triangles
        triMaterials = IntArray(triangles.size / 3) { matIdx }
        normals = computeSmoothNormals(vertices, triangles)
    }

    private fun pushUndo() {
        if (vertices.isEmpty()) return
        undoStack.addLast(captureSnapshot())
        val triCount = triangles.size / 3
        val dynamicCap = when {
            triCount >= 30_000 -> 5
            triCount >= 15_000 -> 10
            else -> MAX_UNDO
        }
        while (undoStack.size > dynamicCap) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun captureSnapshot() = SculptSnapshot(
        name = modelName,
        vertices = vertices.copyOf(),
        triangles = triangles.copyOf(),
        triMaterials = triMaterials.copyOf(),
        materials = ArrayList(materials)
    )

    private fun restoreSnapshot(snap: SculptSnapshot) {
        modelName = snap.name
        vertices = snap.vertices
        triangles = snap.triangles
        triMaterials = snap.triMaterials
        materials.clear()
        materials.addAll(snap.materials)
        normals = computeSmoothNormals(vertices, triangles)
    }

    private fun resolveOrCreateMaterial(args: JSONObject): Int {
        val matName = args.optString("material_name", "").trim()
        val color = args.optString("color", "").trim()
        val hasProps = color.isNotEmpty() || args.has("metallic") || args.has("roughness") ||
            args.has("emissive") || args.has("emissive_strength") || args.has("alpha") || args.has("double_sided")

        if (matName.isNotEmpty()) {
            val existingIdx = materials.indexOfFirst { it.name.equals(matName, ignoreCase = true) }
            if (existingIdx >= 0) {
                if (hasProps) {
                    val cur = materials[existingIdx]
                    materials[existingIdx] = cur.copy(
                        baseColorHex = color.ifEmpty { cur.baseColorHex },
                        metallic = if (args.has("metallic")) args.optDouble("metallic", cur.metallic) else cur.metallic,
                        roughness = if (args.has("roughness")) args.optDouble("roughness", cur.roughness) else cur.roughness,
                        emissiveHex = if (args.has("emissive")) args.optString("emissive", cur.emissiveHex) else cur.emissiveHex,
                        emissiveStrength = if (args.has("emissive_strength")) args.optDouble("emissive_strength", cur.emissiveStrength) else cur.emissiveStrength,
                        alpha = if (args.has("alpha")) args.optDouble("alpha", cur.alpha) else cur.alpha,
                        doubleSided = if (args.has("double_sided")) args.optBoolean("double_sided", cur.doubleSided) else cur.doubleSided
                    )
                }
                return existingIdx
            }
        }

        if (materials.isEmpty() || matName.isNotEmpty() || hasProps) {
            val next = SculptMaterial(
                name = matName.ifEmpty { if (materials.isEmpty()) "Clay" else "Mat_${materials.size}" },
                baseColorHex = color.ifEmpty { "#9EB3C2" },
                metallic = args.optDouble("metallic", 0.05),
                roughness = args.optDouble("roughness", 0.65),
                emissiveHex = args.optString("emissive", "#000000"),
                emissiveStrength = args.optDouble("emissive_strength", 0.0),
                alpha = args.optDouble("alpha", 1.0),
                doubleSided = args.optBoolean("double_sided", false)
            )
            materials.add(next)
            return materials.lastIndex
        }
        return 0
    }

    private fun bounds(): FloatArray {
        if (vertices.isEmpty()) return floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f)
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY
        var i = 0
        while (i + 2 < vertices.size) {
            val x = vertices[i]; val y = vertices[i + 1]; val z = vertices[i + 2]
            minX = min(minX, x); maxX = max(maxX, x)
            minY = min(minY, y); maxY = max(maxY, y)
            minZ = min(minZ, z); maxZ = max(maxZ, z)
            i += 3
        }
        return floatArrayOf(minX, minY, minZ, maxX, maxY, maxZ)
    }

    private fun computeNormalization(): FloatArray {
        val b = bounds()
        val cx = (b[0] + b[3]) * 0.5f
        val cy = (b[1] + b[4]) * 0.5f
        val cz = (b[2] + b[5]) * 0.5f
        val span = max(max(b[3] - b[0], b[4] - b[1]), max(b[5] - b[2], 0.0001f))
        return floatArrayOf(cx, cy, cz, 2.0f / span)
    }

    // ---- Subdivision (midpoint split with material inheritance) ----

    private fun subdivideOnce() {
        val curTris = triangles.size / 3
        val targetTris = curTris * 4
        require(targetTris <= MAX_TRIANGLES) {
            "Subdivision would create $targetTris tris (limit: $MAX_TRIANGLES)"
        }
        val vList = ArrayList<Float>(vertices.size * 2)
        for (f in vertices) vList.add(f)

        val edgeCache = HashMap<Long, Int>(curTris * 2)
        fun midpoint(a: Int, b: Int): Int {
            val lo = min(a, b)
            val hi = max(a, b)
            val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
            edgeCache[key]?.let { return it }
            val idx = vList.size / 3
            vList.add((vertices[a * 3] + vertices[b * 3]) * 0.5f)
            vList.add((vertices[a * 3 + 1] + vertices[b * 3 + 1]) * 0.5f)
            vList.add((vertices[a * 3 + 2] + vertices[b * 3 + 2]) * 0.5f)
            edgeCache[key] = idx
            return idx
        }

        val newTris = IntArray(targetTris * 3)
        val newMats = IntArray(targetTris)
        var tp = 0
        var mp = 0
        for (t in 0 until curTris) {
            val a = triangles[t * 3]
            val b = triangles[t * 3 + 1]
            val c = triangles[t * 3 + 2]
            val mat = if (t < triMaterials.size) triMaterials[t] else 0
            val ab = midpoint(a, b)
            val bc = midpoint(b, c)
            val ca = midpoint(c, a)

            newTris[tp++] = a; newTris[tp++] = ab; newTris[tp++] = ca; newMats[mp++] = mat
            newTris[tp++] = ab; newTris[tp++] = b; newTris[tp++] = bc; newMats[mp++] = mat
            newTris[tp++] = ca; newTris[tp++] = bc; newTris[tp++] = c; newMats[mp++] = mat
            newTris[tp++] = ab; newTris[tp++] = bc; newTris[tp++] = ca; newMats[mp++] = mat
        }

        vertices = FloatArray(vList.size) { vList[it] }
        triangles = newTris
        triMaterials = newMats
        normals = computeSmoothNormals(vertices, triangles)
    }

    // ---- Primitive & constructive generators (CCW outward) ----

    private fun buildPrimitive(type: String, args: JSONObject): RawMesh {
        val seg = args.optInt("segments", 24).coerceIn(3, 96)
        val rings = args.optInt("rings", 16).coerceIn(2, 64)
        val size = args.optDouble("size", 1.0).toFloat().coerceAtLeast(0.01f)
        val radius = args.optDouble("radius", (size * 0.5)).toFloat().coerceAtLeast(0.005f)
        val height = args.optDouble("height", size.toDouble()).toFloat().coerceAtLeast(0.01f)

        return when (type.trim().lowercase()) {
            "sphere", "uv_sphere" -> buildUvSphere(radius, seg, rings)
            "icosphere", "ico" -> buildIcosphere(radius, args.optInt("subdivisions", 2).coerceIn(0, 4))
            "box", "cube" -> {
                val sx = args.optDouble("size_x", size.toDouble()).toFloat()
                val sy = args.optDouble("size_y", size.toDouble()).toFloat()
                val sz = args.optDouble("size_z", size.toDouble()).toFloat()
                buildSubdividedBox(sx, sy, sz, args.optInt("subdivisions", 6).coerceIn(1, 20))
            }
            "cylinder" -> {
                val rt = args.optDouble("radius_top", radius.toDouble()).toFloat().coerceAtLeast(0f)
                val rb = args.optDouble("radius_bottom", radius.toDouble()).toFloat().coerceAtLeast(0f)
                buildCylinder(rt, rb, height, seg, args.optInt("height_segments", 4).coerceIn(1, 32), args.optBoolean("cap", true))
            }
            "cone" -> buildCylinder(0f, radius, height, seg, args.optInt("height_segments", 4).coerceIn(1, 32), true)
            "torus" -> {
                val major = args.optDouble("major_radius", (radius * 1.4)).toFloat().coerceAtLeast(0.02f)
                val minor = args.optDouble("minor_radius", (radius * 0.42)).toFloat().coerceAtLeast(0.005f)
                buildTorus(major, minor, seg, rings)
            }
            "capsule" -> buildCapsule(radius, height, seg, args.optInt("rings", 8).coerceIn(3, 24))
            "plane" -> buildPlane(size, args.optDouble("depth", size.toDouble()).toFloat(), args.optInt("subdivisions", 16).coerceIn(1, 48))
            "lathe" -> {
                val profile = readVec2List(args.optJSONArray("profile"))
                if (profile.size < 2) {
                    buildLathe(listOf(0f to -0.5f, 0.35f to -0.5f, 0.45f to 0f, 0.25f to 0.35f, 0.32f to 0.5f, 0f to 0.5f), seg, false)
                } else {
                    buildLathe(profile, seg, args.optBoolean("cap", true))
                }
            }
            "tube", "spline" -> {
                val pts = readVec3List(args.optJSONArray("pts"))
                val radiiArr = args.optJSONArray("radii")
                val radii = if (radiiArr != null && radiiArr.length() > 0) {
                    List(radiiArr.length()) { radiiArr.optDouble(it, radius.toDouble()).toFloat().coerceAtLeast(0.002f) }
                } else {
                    emptyList()
                }
                if (pts.size < 2) {
                    buildTube(listOf(floatArrayOf(0f, -0.5f, 0f), floatArrayOf(0.25f, 0f, 0f), floatArrayOf(-0.1f, 0.5f, 0.1f)), listOf(0.14f, 0.11f, 0.06f), seg.coerceIn(4, 24))
                } else {
                    buildTube(pts, radii.ifEmpty { listOf(radius) }, seg.coerceIn(4, 32))
                }
            }
            // Starter silhouette templates for instant detailed modeling
            "rock" -> {
                val ico = buildIcosphere(radius * 1.15f, 3)
                val v = ico.vertices.copyOf()
                var i = 0
                while (i + 2 < v.size) {
                    val n = fbm3D(v[i] * 2.2f + 1.3f, v[i + 1] * 2.6f + 0.7f, v[i + 2] * 2.2f + 3.1f, 4)
                    val s = 1f + n * 0.34f
                    v[i] *= s * 1.15f
                    v[i + 1] *= s * 0.72f
                    v[i + 2] *= s
                    i += 3
                }
                RawMesh(v, ico.triangles)
            }
            "pillar" -> buildLathe(
                listOf(
                    0f to -1.2f, 0.42f to -1.2f, 0.42f to -1.05f, 0.32f to -0.95f,
                    0.26f to -0.82f, 0.24f to 0.78f, 0.32f to 0.92f, 0.44f to 1.05f,
                    0.44f to 1.2f, 0f to 1.2f
                ),
                seg.coerceIn(12, 48),
                false
            )
            "lantern" -> buildLathe(
                listOf(
                    0f to -0.9f, 0.34f to -0.9f, 0.28f to -0.78f, 0.12f to -0.68f,
                    0.12f to -0.22f, 0.28f to -0.15f, 0.30f to 0.22f, 0.48f to 0.30f,
                    0.34f to 0.44f, 0.16f to 0.60f, 0.08f to 0.76f, 0f to 0.84f
                ),
                seg.coerceIn(8, 32),
                false
            )
            "cauldron" -> buildLathe(
                listOf(
                    0f to -0.45f, 0.32f to -0.42f, 0.56f to -0.18f, 0.58f to 0.12f,
                    0.44f to 0.32f, 0.50f to 0.42f, 0.40f to 0.44f, 0.36f to 0.26f,
                    0.44f to -0.12f, 0f to -0.32f
                ),
                seg.coerceIn(12, 48),
                false
            )
            "tree_trunk" -> buildTube(
                listOf(
                    floatArrayOf(0f, 0f, 0f),
                    floatArrayOf(0.08f, 0.6f, -0.05f),
                    floatArrayOf(-0.12f, 1.3f, 0.10f),
                    floatArrayOf(0.05f, 2.0f, 0.18f),
                    floatArrayOf(0.22f, 2.5f, 0.10f)
                ),
                listOf(0.32f, 0.22f, 0.17f, 0.12f, 0.07f),
                seg.coerceIn(8, 24)
            )
            else -> throw IllegalArgumentException("Unknown primitive '$type' (supported: sphere, icosphere, box, cylinder, cone, torus, capsule, plane, lathe, tube, rock, pillar, lantern, cauldron, tree_trunk)")
        }
    }

    private fun buildUvSphere(radius: Float, seg: Int, rings: Int): RawMesh {
        val verts = ArrayList<Float>((rings + 1) * (seg + 1) * 3)
        val tris = ArrayList<Int>(rings * seg * 6)
        for (i in 0..rings) {
            val phi = (PI * i / rings).toFloat()
            val sinP = sin(phi)
            val cosP = cos(phi)
            for (j in 0..seg) {
                val theta = (2.0 * PI * j / seg).toFloat()
                verts.add(radius * sinP * cos(theta))
                verts.add(radius * cosP)
                verts.add(radius * sinP * sin(theta))
            }
        }
        val row = seg + 1
        for (i in 0 until rings) {
            for (j in 0 until seg) {
                val a = i * row + j
                val b = a + 1
                val d = (i + 1) * row + j
                val c = d + 1
                // Outward CCW: (+theta) x (+phi) points radially outward
                tris.add(a); tris.add(b); tris.add(d)
                tris.add(b); tris.add(c); tris.add(d)
            }
        }
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    private fun buildIcosphere(radius: Float, subdivisions: Int): RawMesh {
        val t = ((1.0 + sqrt(5.0)) * 0.5).toFloat()
        val vList = ArrayList<Float>()
        fun addNormVert(x: Float, y: Float, z: Float): Int {
            val len = hypot(hypot(x, y), z).coerceAtLeast(1e-6f)
            val idx = vList.size / 3
            vList.add(x / len * radius)
            vList.add(y / len * radius)
            vList.add(z / len * radius)
            return idx
        }

        addNormVert(-1f, t, 0f); addNormVert(1f, t, 0f); addNormVert(-1f, -t, 0f); addNormVert(1f, -t, 0f)
        addNormVert(0f, -1f, t); addNormVert(0f, 1f, t); addNormVert(0f, -1f, -t); addNormVert(0f, 1f, -t)
        addNormVert(t, 0f, -1f); addNormVert(t, 0f, 1f); addNormVert(-t, 0f, -1f); addNormVert(-t, 0f, 1f)

        var triArr = intArrayOf(
            0, 11, 5,  0, 5, 1,   0, 1, 7,   0, 7, 10,  0, 10, 11,
            1, 5, 9,   5, 11, 4,  11, 10, 2, 10, 7, 6,  7, 1, 8,
            3, 9, 4,   3, 4, 2,   3, 2, 6,   3, 6, 8,   3, 8, 9,
            4, 9, 5,   2, 4, 11,  6, 2, 10,  8, 6, 7,   9, 8, 1
        )

        repeat(subdivisions) {
            val cache = HashMap<Long, Int>()
            fun mid(a: Int, b: Int): Int {
                val lo = min(a, b); val hi = max(a, b)
                val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
                cache[key]?.let { return it }
                val mx = (vList[a * 3] + vList[b * 3]) * 0.5f
                val my = (vList[a * 3 + 1] + vList[b * 3 + 1]) * 0.5f
                val mz = (vList[a * 3 + 2] + vList[b * 3 + 2]) * 0.5f
                return addNormVert(mx, my, mz).also { cache[key] = it }
            }
            val next = IntArray(triArr.size * 4)
            var np = 0
            var i = 0
            while (i + 2 < triArr.size) {
                val a = triArr[i]; val b = triArr[i + 1]; val c = triArr[i + 2]
                val ab = mid(a, b); val bc = mid(b, c); val ca = mid(c, a)
                next[np++] = a; next[np++] = ab; next[np++] = ca
                next[np++] = b; next[np++] = bc; next[np++] = ab
                next[np++] = c; next[np++] = ca; next[np++] = bc
                next[np++] = ab; next[np++] = bc; next[np++] = ca
                i += 3
            }
            triArr = next
        }
        return RawMesh(vList.toFloatArray(), triArr)
    }

    private fun buildSubdividedBox(sx: Float, sy: Float, sz: Float, sub: Int): RawMesh {
        val verts = ArrayList<Float>()
        val tris = ArrayList<Int>()
        val hx = sx * 0.5f; val hy = sy * 0.5f; val hz = sz * 0.5f

        fun addFace(ox: Float, oy: Float, oz: Float, ux: Float, uy: Float, uz: Float, vx: Float, vy: Float, vz: Float) {
            val base = verts.size / 3
            for (i in 0..sub) {
                val fi = i.toFloat() / sub
                for (j in 0..sub) {
                    val fj = j.toFloat() / sub
                    verts.add(ox + ux * fi + vx * fj)
                    verts.add(oy + uy * fi + vy * fj)
                    verts.add(oz + uz * fi + vz * fj)
                }
            }
            val row = sub + 1
            for (i in 0 until sub) {
                for (j in 0 until sub) {
                    val a = base + i * row + j
                    val b = a + row
                    val c = b + 1
                    val d = a + 1
                    tris.add(a); tris.add(b); tris.add(c)
                    tris.add(a); tris.add(c); tris.add(d)
                }
            }
        }

        // Each face has u x v pointing outward
        addFace(-hx, -hy, hz, sx, 0f, 0f, 0f, sy, 0f)     // +Z
        addFace(hx, -hy, -hz, -sx, 0f, 0f, 0f, sy, 0f)    // -Z
        addFace(hx, -hy, hz, 0f, 0f, -sz, 0f, sy, 0f)     // +X
        addFace(-hx, -hy, -hz, 0f, 0f, sz, 0f, sy, 0f)    // -X
        addFace(-hx, hy, hz, sx, 0f, 0f, 0f, 0f, -sz)     // +Y
        addFace(-hx, -hy, -hz, sx, 0f, 0f, 0f, 0f, sz)    // -Y
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    private fun buildCylinder(rTop: Float, rBot: Float, h: Float, seg: Int, hSeg: Int, cap: Boolean): RawMesh {
        val verts = ArrayList<Float>()
        val tris = ArrayList<Int>()
        val halfH = h * 0.5f

        for (i in 0..hSeg) {
            val t = i.toFloat() / hSeg
            val y = -halfH + t * h
            val r = rBot + (rTop - rBot) * t
            for (j in 0..seg) {
                val theta = (2.0 * PI * j / seg).toFloat()
                verts.add(r * cos(theta))
                verts.add(y)
                verts.add(r * sin(theta))
            }
        }
        val row = seg + 1
        for (i in 0 until hSeg) {
            for (j in 0 until seg) {
                val a = i * row + j
                val b = a + 1
                val d = (i + 1) * row + j
                val c = d + 1
                // Outward CCW: (+y) x (+theta) = outward
                tris.add(a); tris.add(d); tris.add(b)
                tris.add(b); tris.add(d); tris.add(c)
            }
        }

        if (cap && rBot > 0.0001f) {
            val center = verts.size / 3
            verts.add(0f); verts.add(-halfH); verts.add(0f)
            val baseStart = 0
            for (j in 0 until seg) {
                tris.add(center); tris.add(baseStart + j); tris.add(baseStart + j + 1)
            }
        }
        if (cap && rTop > 0.0001f) {
            val center = verts.size / 3
            verts.add(0f); verts.add(halfH); verts.add(0f)
            val topStart = hSeg * row
            for (j in 0 until seg) {
                tris.add(center); tris.add(topStart + j + 1); tris.add(topStart + j)
            }
        }
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    private fun buildTorus(major: Float, minor: Float, seg: Int, rings: Int): RawMesh {
        val verts = ArrayList<Float>((seg + 1) * (rings + 1) * 3)
        val tris = ArrayList<Int>(seg * rings * 6)
        for (i in 0..seg) {
            val u = (2.0 * PI * i / seg).toFloat()
            val cu = cos(u); val su = sin(u)
            for (j in 0..rings) {
                val v = (2.0 * PI * j / rings).toFloat()
                val cv = cos(v); val sv = sin(v)
                val r = major + minor * cv
                verts.add(r * cu)
                verts.add(minor * sv)
                verts.add(r * su)
            }
        }
        val row = rings + 1
        for (i in 0 until seg) {
            for (j in 0 until rings) {
                val a = i * row + j
                val b = a + row
                val c = b + 1
                val d = a + 1
                tris.add(a); tris.add(d); tris.add(b)
                tris.add(b); tris.add(d); tris.add(c)
            }
        }
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    private fun buildCapsule(radius: Float, totalHeight: Float, seg: Int, hemiRings: Int): RawMesh {
        val cylHalf = max(0f, (totalHeight - 2f * radius) * 0.5f)
        val profile = ArrayList<Pair<Float, Float>>()
        for (i in 0..hemiRings) {
            val a = (-PI * 0.5 + (PI * 0.5) * i / hemiRings).toFloat()
            profile.add(max(0f, radius * cos(a)) to (-cylHalf + radius * sin(a)))
        }
        for (i in 0..hemiRings) {
            val a = (PI * 0.5 * i / hemiRings).toFloat()
            profile.add(max(0f, radius * cos(a)) to (cylHalf + radius * sin(a)))
        }
        return buildLathe(profile, seg, false)
    }

    private fun buildPlane(width: Float, depth: Float, sub: Int): RawMesh {
        val verts = ArrayList<Float>((sub + 1) * (sub + 1) * 3)
        val tris = ArrayList<Int>(sub * sub * 6)
        val hw = width * 0.5f; val hd = depth * 0.5f
        for (i in 0..sub) {
            val z = -hd + depth * i / sub
            for (j in 0..sub) {
                val x = -hw + width * j / sub
                verts.add(x); verts.add(0f); verts.add(z)
            }
        }
        val row = sub + 1
        for (i in 0 until sub) {
            for (j in 0 until sub) {
                val a = i * row + j
                val b = a + 1
                val d = a + row
                val c = d + 1
                // +Y upward normal
                tris.add(a); tris.add(d); tris.add(b)
                tris.add(b); tris.add(d); tris.add(c)
            }
        }
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    private fun buildLathe(profile: List<Pair<Float, Float>>, seg: Int, cap: Boolean): RawMesh {
        val verts = ArrayList<Float>()
        val tris = ArrayList<Int>()
        val row = seg + 1
        for ((rRaw, y) in profile) {
            val r = rRaw.coerceAtLeast(0f)
            for (j in 0..seg) {
                val theta = (2.0 * PI * j / seg).toFloat()
                verts.add(r * cos(theta))
                verts.add(y)
                verts.add(r * sin(theta))
            }
        }
        for (i in 0 until profile.size - 1) {
            for (j in 0 until seg) {
                val a = i * row + j
                val b = a + 1
                val d = (i + 1) * row + j
                val c = d + 1
                tris.add(a); tris.add(d); tris.add(b)
                tris.add(b); tris.add(d); tris.add(c)
            }
        }
        if (cap && profile.size >= 2) {
            val first = profile.first()
            if (first.first > 0.002f) {
                val c = verts.size / 3
                verts.add(0f); verts.add(first.second); verts.add(0f)
                for (j in 0 until seg) { tris.add(c); tris.add(j); tris.add(j + 1) }
            }
            val last = profile.last()
            if (last.first > 0.002f) {
                val c = verts.size / 3
                verts.add(0f); verts.add(last.second); verts.add(0f)
                val base = (profile.size - 1) * row
                for (j in 0 until seg) { tris.add(c); tris.add(base + j + 1); tris.add(base + j) }
            }
        }
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    private fun buildTube(pts: List<FloatArray>, radii: List<Float>, seg: Int): RawMesh {
        val verts = ArrayList<Float>()
        val tris = ArrayList<Int>()
        val row = seg + 1
        var prevN = floatArrayOf(1f, 0f, 0f)

        for (i in pts.indices) {
            val p = pts[i]
            val pPrev = pts[max(0, i - 1)]
            val pNext = pts[min(pts.lastIndex, i + 1)]
            var tx = pNext[0] - pPrev[0]
            var ty = pNext[1] - pPrev[1]
            var tz = pNext[2] - pPrev[2]
            val tl = hypot(hypot(tx, ty), tz).coerceAtLeast(1e-5f)
            tx /= tl; ty /= tl; tz /= tl

            // Gram-Schmidt frame transport to avoid twisting
            val dotTN = prevN[0] * tx + prevN[1] * ty + prevN[2] * tz
            var nx = prevN[0] - tx * dotTN
            var ny = prevN[1] - ty * dotTN
            var nz = prevN[2] - tz * dotTN
            var nl = hypot(hypot(nx, ny), nz)
            if (nl < 1e-4f) {
                val ref = if (abs(ty) < 0.9f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(1f, 0f, 0f)
                nx = ref[1] * tz - ref[2] * ty
                ny = ref[2] * tx - ref[0] * tz
                nz = ref[0] * ty - ref[1] * tx
                nl = hypot(hypot(nx, ny), nz).coerceAtLeast(1e-5f)
            }
            nx /= nl; ny /= nl; nz /= nl
            prevN = floatArrayOf(nx, ny, nz)

            // binormal b = t x n
            val bx = ty * nz - tz * ny
            val by = tz * nx - tx * nz
            val bz = tx * ny - ty * nx

            val r = when {
                radii.isEmpty() -> 0.1f
                radii.size == 1 -> radii[0]
                i < radii.size -> radii[i]
                else -> radii.last()
            }

            for (j in 0..seg) {
                val theta = (2.0 * PI * j / seg).toFloat()
                val ct = cos(theta); val st = sin(theta)
                verts.add(p[0] + (nx * ct + bx * st) * r)
                verts.add(p[1] + (ny * ct + by * st) * r)
                verts.add(p[2] + (nz * ct + bz * st) * r)
            }
        }

        for (i in 0 until pts.size - 1) {
            for (j in 0 until seg) {
                val a = i * row + j
                val b = a + 1
                val d = (i + 1) * row + j
                val c = d + 1
                tris.add(a); tris.add(b); tris.add(d)
                tris.add(b); tris.add(c); tris.add(d)
            }
        }
        return RawMesh(verts.toFloatArray(), tris.toIntArray())
    }

    // ---- Math helpers ----

    private fun transformVertices(
        src: FloatArray,
        pos: FloatArray,
        rotDeg: FloatArray,
        scale: FloatArray
    ): FloatArray {
        val rx = Math.toRadians(rotDeg[0].toDouble()).toFloat()
        val ry = Math.toRadians(rotDeg[1].toDouble()).toFloat()
        val rz = Math.toRadians(rotDeg[2].toDouble()).toFloat()
        val cx = cos(rx); val sx = sin(rx)
        val cy = cos(ry); val sy = sin(ry)
        val cz = cos(rz); val sz = sin(rz)

        val out = FloatArray(src.size)
        var i = 0
        while (i + 2 < src.size) {
            var x = src[i] * scale[0]
            var y = src[i + 1] * scale[1]
            var z = src[i + 2] * scale[2]
            // X
            val y1 = y * cx - z * sx
            val z1 = y * sx + z * cx
            y = y1; z = z1
            // Y
            val x2 = x * cy + z * sy
            val z2 = -x * sy + z * cy
            x = x2; z = z2
            // Z
            val x3 = x * cz - y * sz
            val y3 = x * sz + y * cz
            out[i] = x3 + pos[0]
            out[i + 1] = y3 + pos[1]
            out[i + 2] = z + pos[2]
            i += 3
        }
        return out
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
            val e1x = verts[i1] - verts[i0]; val e1y = verts[i1 + 1] - verts[i0 + 1]; val e1z = verts[i1 + 2] - verts[i0 + 2]
            val e2x = verts[i2] - verts[i0]; val e2y = verts[i2 + 1] - verts[i0 + 1]; val e2z = verts[i2 + 2] - verts[i0 + 2]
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
            if (len > 1e-5f) {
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

    private fun buildAdjacency(vCount: Int, tris: IntArray): Array<IntArray> {
        val sets = Array(vCount) { HashSet<Int>(6) }
        var t = 0
        while (t + 2 < tris.size) {
            val a = tris[t]; val b = tris[t + 1]; val c = tris[t + 2]
            t += 3
            if (a in 0 until vCount && b in 0 until vCount && c in 0 until vCount) {
                sets[a].add(b); sets[a].add(c)
                sets[b].add(a); sets[b].add(c)
                sets[c].add(a); sets[c].add(b)
            }
        }
        return Array(vCount) { sets[it].toIntArray() }
    }

    private fun intersectRayTriangle(
        ox: Float, oy: Float, oz: Float,
        dx: Float, dy: Float, dz: Float,
        v0x: Float, v0y: Float, v0z: Float,
        v1x: Float, v1y: Float, v1z: Float,
        v2x: Float, v2y: Float, v2z: Float
    ): Float? {
        val e1x = v1x - v0x; val e1y = v1y - v0y; val e1z = v1z - v0z
        val e2x = v2x - v0x; val e2y = v2y - v0y; val e2z = v2z - v0z
        val px = dy * e2z - dz * e2y
        val py = dz * e2x - dx * e2z
        val pz = dx * e2y - dy * e2x
        val det = e1x * px + e1y * py + e1z * pz
        if (abs(det) < 1e-6f) return null
        val invDet = 1f / det
        val tx = ox - v0x; val ty = oy - v0y; val tz = oz - v0z
        val u = (tx * px + ty * py + tz * pz) * invDet
        if (u < 0f || u > 1f) return null
        val qx = ty * e1z - tz * e1y
        val qy = tz * e1x - tx * e1z
        val qz = tx * e1y - ty * e1x
        val v = (dx * qx + dy * qy + dz * qz) * invDet
        if (v < 0f || u + v > 1f) return null
        val tHit = (e2x * qx + e2y * qy + e2z * qz) * invDet
        return if (tHit > 1e-4f) tHit else null
    }

    // 3D smooth value noise fBm for rock/bark/organic sculpting
    private fun hash3(x: Int, y: Int, z: Int): Float {
        var h = x * 374761393 + y * 668265263 + z * 2147483647
        h = (h xor (h shr 13)) * 1274126177
        h = h xor (h shr 16)
        return ((h and 0x7FFFFFFF).toFloat() / 0x3FFFFFFF.toFloat()) - 1f
    }

    private fun fade(t: Float): Float = t * t * (3f - 2f * t)

    private fun valueNoise3D(x: Float, y: Float, z: Float): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val zi = floor(z).toInt()
        val xf = fade(x - xi)
        val yf = fade(y - yi)
        val zf = fade(z - zi)

        val n000 = hash3(xi, yi, zi); val n100 = hash3(xi + 1, yi, zi)
        val n010 = hash3(xi, yi + 1, zi); val n110 = hash3(xi + 1, yi + 1, zi)
        val n001 = hash3(xi, yi, zi + 1); val n101 = hash3(xi + 1, yi, zi + 1)
        val n011 = hash3(xi, yi + 1, zi + 1); val n111 = hash3(xi + 1, yi + 1, zi + 1)

        val x00 = n000 + (n100 - n000) * xf
        val x10 = n010 + (n110 - n010) * xf
        val x01 = n001 + (n101 - n001) * xf
        val x11 = n011 + (n111 - n011) * xf

        val y0 = x00 + (x10 - x00) * yf
        val y1 = x01 + (x11 - x01) * yf
        return y0 + (y1 - y0) * zf
    }

    private fun fbm3D(x: Float, y: Float, z: Float, octaves: Int): Float {
        var sum = 0f
        var amp = 0.5f
        var freq = 1f
        var norm = 0f
        repeat(octaves) {
            sum += valueNoise3D(x * freq, y * freq, z * freq) * amp
            norm += amp
            amp *= 0.5f
            freq *= 2.02f
        }
        return if (norm > 0f) sum / norm else 0f
    }

    fun readVec3(arr: JSONArray?, dx: Float, dy: Float, dz: Float): FloatArray {
        if (arr == null || arr.length() < 3) return floatArrayOf(dx, dy, dz)
        return floatArrayOf(
            arr.optDouble(0, dx.toDouble()).toFloat(),
            arr.optDouble(1, dy.toDouble()).toFloat(),
            arr.optDouble(2, dz.toDouble()).toFloat()
        )
    }

    private fun readVec2List(arr: JSONArray?): List<Pair<Float, Float>> {
        if (arr == null) return emptyList()
        val out = ArrayList<Pair<Float, Float>>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            if (pair.length() >= 2) {
                out.add(pair.optDouble(0, 0.0).toFloat() to pair.optDouble(1, 0.0).toFloat())
            }
        }
        return out
    }

    private fun readVec3List(arr: JSONArray?): List<FloatArray> {
        if (arr == null) return emptyList()
        val out = ArrayList<FloatArray>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.optJSONArray(i) ?: continue
            if (p.length() >= 3) {
                out.add(
                    floatArrayOf(
                        p.optDouble(0, 0.0).toFloat(),
                        p.optDouble(1, 0.0).toFloat(),
                        p.optDouble(2, 0.0).toFloat()
                    )
                )
            }
        }
        return out
    }
}
