package com.vibegodot.app.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

private enum class RenderMode(val label: String) {
    SHADED("Shaded"),
    WIRE("Wire"),
    BOTH("Both"),
    NORMALS("Normals")
}

private data class TriDraw(
    val ax: Float, val ay: Float,
    val bx: Float, val by: Float,
    val cx: Float, val cy: Float,
    val depth: Float,
    val light: Float,
    val nx: Float, val ny: Float, val nz: Float
)

@Composable
fun GlbPreviewPane(
    mesh: GlbMeshData,
    modifier: Modifier = Modifier
) {
    var rotY by remember { mutableFloatStateOf(0.65f) }
    var rotX by remember { mutableFloatStateOf(0.35f) }
    var zoom by remember { mutableFloatStateOf(3.8f) }
    var renderMode by remember { mutableStateOf(RenderMode.SHADED) }
    var autoSpin by remember { mutableStateOf(true) }
    var showGrid by remember { mutableStateOf(true) }
    var showAxes by remember { mutableStateOf(true) }
    var showInspector by remember { mutableStateOf(false) }

    LaunchedEffect(autoSpin) {
        if (!autoSpin) return@LaunchedEffect
        var lastNanos = 0L
        while (autoSpin) {
            withFrameNanos { nanos ->
                if (lastNanos != 0L) {
                    val dt = ((nanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    rotY += dt * 0.65f
                }
                lastNanos = nanos
            }
        }
    }

    val baseColor = remember(mesh.baseColorArgb) { Color(mesh.baseColorArgb) }
    val baseR = (baseColor.red * 255f).toInt()
    val baseG = (baseColor.green * 255f).toInt()
    val baseB = (baseColor.blue * 255f).toInt()

    Column(modifier = modifier.background(Color(0xFF0F1117))) {
        // Model title + Inspector / Render controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF171B24))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            RenderMode.entries.forEach { mode ->
                FilterChip(
                    selected = renderMode == mode,
                    onClick = { renderMode = mode },
                    label = { Text(mode.label, fontSize = 11.sp) }
                )
            }
            FilterChip(
                selected = autoSpin,
                onClick = { autoSpin = !autoSpin },
                label = { Text("Spin", fontSize = 11.sp) }
            )
            FilterChip(
                selected = showGrid,
                onClick = { showGrid = !showGrid },
                label = { Text("Grid", fontSize = 11.sp) }
            )
            FilterChip(
                selected = showAxes,
                onClick = { showAxes = !showAxes },
                label = { Text("Axes", fontSize = 11.sp) }
            )
            FilterChip(
                selected = showInspector,
                onClick = { showInspector = !showInspector },
                label = { Text("Info", fontSize = 11.sp) }
            )
        }

        // Camera angle presets
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF141821))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = mesh.name,
                color = Color(0xFFE6EAF2),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 6.dp)
            )
            FilterChip(
                selected = false,
                onClick = { autoSpin = false; rotY = 0.65f; rotX = 0.35f; zoom = 3.8f },
                label = { Text("Iso", fontSize = 11.sp) }
            )
            FilterChip(
                selected = false,
                onClick = { autoSpin = false; rotY = 0f; rotX = 0f; zoom = 3.6f },
                label = { Text("Front", fontSize = 11.sp) }
            )
            FilterChip(
                selected = false,
                onClick = { autoSpin = false; rotY = 1.5708f; rotX = 0f; zoom = 3.6f },
                label = { Text("Side", fontSize = 11.sp) }
            )
            FilterChip(
                selected = false,
                onClick = { autoSpin = false; rotY = 0f; rotX = 1.35f; zoom = 3.8f },
                label = { Text("Top", fontSize = 11.sp) }
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        if (abs(pan.x) > 0.5f || abs(pan.y) > 0.5f) {
                            autoSpin = false
                        }
                        rotY += pan.x * 0.008f
                        rotX = (rotX + pan.y * 0.008f).coerceIn(-1.45f, 1.45f)
                        if (abs(gestureZoom - 1f) > 0.001f) {
                            zoom = (zoom / gestureZoom).coerceIn(1.3f, 12f)
                        }
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                if (w <= 1f || h <= 1f) return@Canvas

                val hw = w * 0.5f
                val hh = h * 0.5f
                val fov = min(w, h) * 0.85f
                val cy = cos(rotY)
                val sy = sin(rotY)
                val cx = cos(rotX)
                val sx = sin(rotX)

                fun project(x: Float, y: Float, z: Float): Offset? {
                    val x1 = x * cy - z * sy
                    val z1 = x * sy + z * cy
                    val y1 = y * cx - z1 * sx
                    val z2 = y * sx + z1 * cx + zoom
                    if (z2 <= 0.15f) return null
                    val s = fov / z2
                    return Offset(hw + x1 * s, hh + y1 * s)
                }

                if (showGrid) {
                    val gridColor = Color(0xFF57A5FF).copy(alpha = 0.16f)
                    for (g in -4..4) {
                        val c = g * 0.55f
                        val a = project(c, 1.1f, -2.2f)
                        val b = project(c, 1.1f, 2.2f)
                        if (a != null && b != null) drawLine(gridColor, a, b, strokeWidth = 1.5f)
                        val d = project(-2.2f, 1.1f, c)
                        val e = project(2.2f, 1.1f, c)
                        if (d != null && e != null) drawLine(gridColor, d, e, strokeWidth = 1.5f)
                    }
                }

                if (showAxes) {
                    val origin = project(0f, 0f, 0f)
                    if (origin != null) {
                        project(1.35f, 0f, 0f)?.let { drawLine(Color(0xFFFF6B6B), origin, it, strokeWidth = 3f) }
                        project(0f, -1.35f, 0f)?.let { drawLine(Color(0xFF4ADE80), origin, it, strokeWidth = 3f) }
                        project(0f, 0f, 1.35f)?.let { drawLine(Color(0xFF57A5FF), origin, it, strokeWidth = 3f) }
                    }
                }

                val vCount = mesh.vertexCount
                val px = FloatArray(vCount)
                val py = FloatArray(vCount)
                val pz = FloatArray(vCount)
                val vx = FloatArray(vCount)
                val vy = FloatArray(vCount)
                val vz = FloatArray(vCount)

                val verts = mesh.vertices
                for (i in 0 until vCount) {
                    val x = verts[i * 3]
                    val y = verts[i * 3 + 1]
                    val z = verts[i * 3 + 2]
                    val x1 = x * cy - z * sy
                    val z1 = x * sy + z * cy
                    val y1 = y * cx - z1 * sx
                    val z2 = y * sx + z1 * cx + zoom
                    vx[i] = x1
                    vy[i] = y1
                    vz[i] = z1
                    pz[i] = z2
                    val inv = if (z2 > 0.1f) fov / z2 else 0f
                    px[i] = hw + x1 * inv
                    py[i] = hh + y1 * inv
                }

                val tris = mesh.triangles
                val triCount = mesh.triangleCount
                val maxDraw = 6000
                val drawList = ArrayList<TriDraw>(min(triCount, maxDraw))
                val step = (triCount / maxDraw).coerceAtLeast(1)

                var t = 0
                while (t < triCount) {
                    val i0 = tris[t * 3]
                    val i1 = tris[t * 3 + 1]
                    val i2 = tris[t * 3 + 2]
                    t += step
                    if (i0 >= vCount || i1 >= vCount || i2 >= vCount) continue
                    val z0 = pz[i0]; val z1 = pz[i1]; val z2 = pz[i2]
                    if (z0 <= 0.1f || z1 <= 0.1f || z2 <= 0.1f) continue

                    val ax = px[i0]; val ay = py[i0]
                    val bx = px[i1]; val by = py[i1]
                    val cxp = px[i2]; val cyp = py[i2]

                    val e1x = vx[i1] - vx[i0]; val e1y = vy[i1] - vy[i0]; val e1z = vz[i1] - vz[i0]
                    val e2x = vx[i2] - vx[i0]; val e2y = vy[i2] - vy[i0]; val e2z = vz[i2] - vz[i0]
                    var nx = e1y * e2z - e1z * e2y
                    var ny = e1z * e2x - e1x * e2z
                    var nz = e1x * e2y - e1y * e2x
                    val nl = hypot(hypot(nx, ny), nz).coerceAtLeast(0.0001f)
                    nx /= nl; ny /= nl; nz /= nl

                    val cross2d = (bx - ax) * (cyp - ay) - (by - ay) * (cxp - ax)
                    if (cross2d < 0f) { nx = -nx; ny = -ny; nz = -nz }

                    val light = (nx * -0.45f + ny * -0.55f + nz * -0.7f).coerceIn(0.24f, 1.0f)
                    drawList.add(TriDraw(ax, ay, bx, by, cxp, cyp, (z0 + z1 + z2) / 3f, light, nx, ny, nz))
                }

                drawList.sortByDescending { it.depth }

                val path = Path()
                val wireColor = Color(0xFF7CE0C3)
                val edgeColor = Color(0xFF0F1117).copy(alpha = 0.45f)
                for (f in drawList) {
                    path.reset()
                    path.moveTo(f.ax, f.ay)
                    path.lineTo(f.bx, f.by)
                    path.lineTo(f.cx, f.cy)
                    path.close()
                    when (renderMode) {
                        RenderMode.WIRE -> {
                            drawPath(path, wireColor, style = Stroke(width = 2.0f))
                        }
                        RenderMode.NORMALS -> {
                            val nColor = Color(
                                red = ((f.nx * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255),
                                green = ((f.ny * -0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255),
                                blue = ((f.nz * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255)
                            )
                            drawPath(path, nColor)
                        }
                        RenderMode.BOTH -> {
                            val shade = Color(
                                red = ((baseR * (0.28f + 0.72f * f.light)).toInt()).coerceIn(0, 255),
                                green = ((baseG * (0.28f + 0.72f * f.light)).toInt()).coerceIn(0, 255),
                                blue = ((baseB * (0.28f + 0.72f * f.light)).toInt()).coerceIn(0, 255)
                            )
                            drawPath(path, shade)
                            drawPath(path, wireColor.copy(alpha = 0.75f), style = Stroke(width = 1.4f))
                        }
                        RenderMode.SHADED -> {
                            val shade = Color(
                                red = ((baseR * (0.28f + 0.72f * f.light)).toInt()).coerceIn(0, 255),
                                green = ((baseG * (0.28f + 0.72f * f.light)).toInt()).coerceIn(0, 255),
                                blue = ((baseB * (0.28f + 0.72f * f.light)).toInt()).coerceIn(0, 255)
                            )
                            drawPath(path, shade)
                            drawPath(path, edgeColor, style = Stroke(width = 1.0f))
                        }
                    }
                }
            }

            if (showInspector) {
                val meta = mesh.metadata
                val sizeLabel = if (meta.fileSizeBytes >= 1024 * 1024) {
                    String.format(Locale.US, "%.2f MB", meta.fileSizeBytes / (1024f * 1024f))
                } else if (meta.fileSizeBytes > 0) {
                    String.format(Locale.US, "%.1f KB", meta.fileSizeBytes / 1024f)
                } else {
                    "Built-in"
                }
                val dimStr = String.format(Locale.US, "%.2f × %.2f × %.2f", meta.sizeX, meta.sizeY, meta.sizeZ)

                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .background(Color(0xDD171B24), RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text("Model Inspector", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = Color(0xFF7CE0C3))
                    Text("Format: ${meta.format} ($sizeLabel)", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFE6EAF2))
                    Text("Geometry: ${mesh.vertexCount} verts • ${mesh.triangleCount} tris", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFE6EAF2))
                    Text("Meshes: ${meta.meshCount} • Mats: ${meta.materialCount} • Tex: ${meta.textureCount}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFE6EAF2))
                    Text("Bounds (W×H×D): $dimStr", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFE6EAF2))
                    if (meta.meshNames.isNotEmpty()) {
                        Text("Mesh names: ${meta.meshNames.take(5).joinToString(", ")}", fontSize = 10.sp, color = Color(0xFFADB6C8))
                    }
                    if (meta.materialNames.isNotEmpty()) {
                        Text("Materials: ${meta.materialNames.take(5).joinToString(", ")}", fontSize = 10.sp, color = Color(0xFFADB6C8))
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF171B24))
                .padding(horizontal = 12.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${mesh.metadata.format} • ${mesh.vertexCount}v / ${mesh.triangleCount}t",
                color = Color(0xFFADB6C8),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
            Text(
                text = "Drag orbit • Pinch zoom",
                color = Color(0xFFADB6C8),
                fontSize = 11.sp
            )
        }
    }
}
