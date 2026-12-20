package com.vibegodot.app.viewer

import android.content.Context
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/**
 * Hardware OpenGL ES 3.0 viewer for high-poly sculpted GLB/OBJ meshes with embedded baseColor
 * textures, two-point directional + rim lighting, normals debug mode, wireframe overlay, grid & axes.
 */
class GlbGlSurfaceView(
    context: Context,
    private val onError: (String) -> Unit
) : GLSurfaceView(context) {

    val glRenderer = ModelGlRenderer(onError)

    @Volatile var sculptTouchEnabled = false

    private var lastX = 0f
    private var lastY = 0f
    private var userInteracted: (() -> Unit)? = null
    private var sculptRayCallback: ((FloatArray, FloatArray, Boolean) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                glRenderer.zoomBy(detector.scaleFactor)
                return true
            }
        }
    )

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(glRenderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun setOnUserInteract(callback: () -> Unit) {
        userInteracted = callback
    }

    fun setOnSculptRay(callback: ((FloatArray, FloatArray, Boolean) -> Unit)?) {
        sculptRayCallback = callback
    }

    fun setMesh(mesh: GlbMeshData) {
        queueEvent { glRenderer.uploadMesh(mesh) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x
                lastY = event.y
                if (sculptTouchEnabled && event.pointerCount == 1) {
                    userInteracted?.invoke()
                    glRenderer.unprojectRay(event.x, event.y, width, height)?.let { (orig, dir) ->
                        sculptRayCallback?.invoke(orig, dir, true)
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    if (sculptTouchEnabled) {
                        glRenderer.unprojectRay(event.x, event.y, width, height)?.let { (orig, dir) ->
                            sculptRayCallback?.invoke(orig, dir, false)
                        }
                    } else {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        glRenderer.orbitBy(dx * 0.008f, dy * 0.008f)
                        userInteracted?.invoke()
                    }
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }
}

class ModelGlRenderer(
    private val onError: (String) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile var rotY = 0.65f
    @Volatile var rotX = 0.35f
    @Volatile var distance = 3.8f
    @Volatile var autoSpin = true
    @Volatile var showGrid = true
    @Volatile var showAxes = true
    @Volatile var cullBackFaces = false
    @Volatile var renderMode = RenderMode.SHADED

    private var meshProgram = 0
    private var lineProgram = 0
    private var uMvpLoc = 0
    private var uModelLoc = 0
    private var uBaseColorLoc = 0
    private var uUseTexLoc = 0
    private var uUseVertexColorLoc = 0
    private var uModeLoc = 0
    private var uTexLoc = 0
    private var uLineMvpLoc = 0
    private var uLineColorLoc = 0

    private var posVbo = 0
    private var normVbo = 0
    private var uvVbo = 0
    private var colorVbo = 0
    private var hasVertexColors = false
    private var ibo = 0
    private var wireIbo = 0
    private var textureId = 0
    private var hasTexture = false
    private var triIndexCount = 0
    private var wireIndexCount = 0
    private var baseColorR = 0.34f
    private var baseColorG = 0.78f
    private var baseColorB = 0.90f

    private var gridBuf: FloatBuffer? = null
    private var gridVertCount = 0
    private var axesBuf: FloatBuffer? = null

    private var pendingMesh: GlbMeshData? = null
    private var lastTimeNs = 0L

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val vpLock = Any()
    private val lastVpSnapshot = FloatArray(16)
    @Volatile private var hasVpSnapshot = false

    fun unprojectRay(touchX: Float, touchY: Float, viewW: Int, viewH: Int): Pair<FloatArray, FloatArray>? {
        if (viewW <= 1 || viewH <= 1 || !hasVpSnapshot) return null
        val vpCopy = FloatArray(16)
        synchronized(vpLock) { lastVpSnapshot.copyInto(vpCopy) }
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, vpCopy, 0)) return null

        val ndcX = (2f * touchX) / viewW - 1f
        val ndcY = 1f - (2f * touchY) / viewH
        val near = floatArrayOf(ndcX, ndcY, -1f, 1f)
        val far = floatArrayOf(ndcX, ndcY, 1f, 1f)
        val worldNear = FloatArray(4)
        val worldFar = FloatArray(4)
        Matrix.multiplyMV(worldNear, 0, inv, 0, near, 0)
        Matrix.multiplyMV(worldFar, 0, inv, 0, far, 0)
        if (kotlin.math.abs(worldNear[3]) < 1e-6f || kotlin.math.abs(worldFar[3]) < 1e-6f) return null

        val ox = worldNear[0] / worldNear[3]
        val oy = worldNear[1] / worldNear[3]
        val oz = worldNear[2] / worldNear[3]
        val fx = worldFar[0] / worldFar[3]
        val fy = worldFar[1] / worldFar[3]
        val fz = worldFar[2] / worldFar[3]
        return floatArrayOf(ox, oy, oz) to floatArrayOf(fx - ox, fy - oy, fz - oz)
    }

    fun orbitBy(dx: Float, dy: Float) {
        rotY += dx
        rotX = (rotX + dy).coerceIn(-1.45f, 1.45f)
    }

    fun zoomBy(scaleFactor: Float) {
        if (scaleFactor > 0.01f) {
            distance = (distance / scaleFactor).coerceIn(1.3f, 12f)
        }
    }

    fun setCameraPreset(yaw: Float, pitch: Float, dist: Float) {
        autoSpin = false
        rotY = yaw
        rotX = pitch
        distance = dist
    }

    fun uploadMesh(mesh: GlbMeshData) {
        pendingMesh = mesh
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.059f, 0.067f, 0.090f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)

        meshProgram = linkProgram(MESH_VERT_SHADER, MESH_FRAG_SHADER)
        lineProgram = linkProgram(LINE_VERT_SHADER, LINE_FRAG_SHADER)
        if (meshProgram == 0 || lineProgram == 0) {
            onError("Failed to compile GLES 3.0 shaders")
            return
        }

        uMvpLoc = GLES30.glGetUniformLocation(meshProgram, "uMvp")
        uModelLoc = GLES30.glGetUniformLocation(meshProgram, "uModel")
        uBaseColorLoc = GLES30.glGetUniformLocation(meshProgram, "uBaseColor")
        uUseTexLoc = GLES30.glGetUniformLocation(meshProgram, "uUseTex")
        uUseVertexColorLoc = GLES30.glGetUniformLocation(meshProgram, "uUseVertexColor")
        uModeLoc = GLES30.glGetUniformLocation(meshProgram, "uMode")
        uTexLoc = GLES30.glGetUniformLocation(meshProgram, "uTex")
        uLineMvpLoc = GLES30.glGetUniformLocation(lineProgram, "uMvp")
        uLineColorLoc = GLES30.glGetUniformLocation(lineProgram, "uColor")

        buildGridAndAxes()
        pendingMesh?.let { applyMesh(it); pendingMesh = null }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        val aspect = width.toFloat() / height.coerceAtLeast(1).toFloat()
        Matrix.perspectiveM(projMatrix, 0, 48f, aspect, 0.05f, 100f)
    }

    override fun onDrawFrame(gl: GL10?) {
        pendingMesh?.let { applyMesh(it); pendingMesh = null }

        val now = System.nanoTime()
        if (lastTimeNs != 0L && autoSpin) {
            val dt = ((now - lastTimeNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
            rotY += dt * 0.65f
        }
        lastTimeNs = now

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (cullBackFaces) GLES30.glEnable(GLES30.GL_CULL_FACE) else GLES30.glDisable(GLES30.GL_CULL_FACE)

        val cx = (distance * cos(rotX) * sin(rotY))
        val cy = (distance * sin(rotX))
        val cz = (distance * cos(rotX) * cos(rotY))
        Matrix.setLookAtM(viewMatrix, 0, cx, cy, cz, 0f, 0f, 0f, 0f, 1f, 0f)
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)
        synchronized(vpLock) {
            vpMatrix.copyInto(lastVpSnapshot)
            hasVpSnapshot = true
        }
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)

        if (showGrid) drawGrid()
        if (showAxes) drawAxes()

        if (triIndexCount > 0 && meshProgram != 0) {
            val mode = renderMode
            if (mode != RenderMode.WIRE) {
                GLES30.glUseProgram(meshProgram)
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
                GLES30.glUniformMatrix4fv(uModelLoc, 1, false, modelMatrix, 0)
                GLES30.glUniform3f(uBaseColorLoc, baseColorR, baseColorG, baseColorB)
                GLES30.glUniform1i(uUseTexLoc, if (hasTexture && mode != RenderMode.NORMALS) 1 else 0)
                GLES30.glUniform1i(uUseVertexColorLoc, if (hasVertexColors && !hasTexture && mode != RenderMode.NORMALS) 1 else 0)
                GLES30.glUniform1i(uModeLoc, if (mode == RenderMode.NORMALS) 1 else 0)

                if (hasTexture && textureId != 0) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
                    GLES30.glUniform1i(uTexLoc, 0)
                }

                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, posVbo)
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, 0)

                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, normVbo)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 0, 0)

                if (uvVbo != 0) {
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, uvVbo)
                    GLES30.glEnableVertexAttribArray(2)
                    GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, 0, 0)
                } else {
                    GLES30.glDisableVertexAttribArray(2)
                }

                if (colorVbo != 0) {
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, colorVbo)
                    GLES30.glEnableVertexAttribArray(3)
                    GLES30.glVertexAttribPointer(3, 3, GLES30.GL_FLOAT, false, 0, 0)
                } else {
                    GLES30.glDisableVertexAttribArray(3)
                }

                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
                GLES30.glDrawElements(GLES30.GL_TRIANGLES, triIndexCount, GLES30.GL_UNSIGNED_INT, 0)
            }

            if ((mode == RenderMode.WIRE || mode == RenderMode.BOTH) && wireIndexCount > 0 && lineProgram != 0) {
                GLES30.glUseProgram(lineProgram)
                GLES30.glUniformMatrix4fv(uLineMvpLoc, 1, false, mvpMatrix, 0)
                val alpha = if (mode == RenderMode.WIRE) 1.0f else 0.72f
                GLES30.glUniform4f(uLineColorLoc, 0.486f, 0.878f, 0.765f, alpha)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, posVbo)
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, 0)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, wireIbo)
                GLES30.glDrawElements(GLES30.GL_LINES, wireIndexCount, GLES30.GL_UNSIGNED_INT, 0)
                GLES30.glDisable(GLES30.GL_BLEND)
            }

            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        }
    }

    private fun applyMesh(mesh: GlbMeshData) {
        releaseMeshBuffers()

        val c = mesh.baseColorArgb
        baseColorR = ((c shr 16) and 0xFFL) / 255f
        baseColorG = ((c shr 8) and 0xFFL) / 255f
        baseColorB = (c and 0xFFL) / 255f

        posVbo = createFloatVbo(mesh.vertices)
        normVbo = createFloatVbo(mesh.normals)
        uvVbo = mesh.uvs?.let { createFloatVbo(it) } ?: 0
        colorVbo = mesh.vertexColors?.let { createFloatVbo(it) } ?: 0
        hasVertexColors = colorVbo != 0
        ibo = createIntIbo(mesh.triangles)
        triIndexCount = mesh.triangles.size

        // Cap wireframe line indices so huge sculpts stay silky fast
        val triCount = mesh.triangleCount
        if (triCount <= 60_000) {
            val lines = IntArray(triCount * 6)
            var lp = 0
            var t = 0
            while (t < triCount) {
                val a = mesh.triangles[t * 3]
                val b = mesh.triangles[t * 3 + 1]
                val d = mesh.triangles[t * 3 + 2]
                lines[lp++] = a; lines[lp++] = b
                lines[lp++] = b; lines[lp++] = d
                lines[lp++] = d; lines[lp++] = a
                t++
            }
            wireIbo = createIntIbo(lines)
            wireIndexCount = lines.size
        }

        // Upload optional embedded baseColorTexture
        val texBytes = mesh.baseColorTextureBytes
        if (texBytes != null) {
            val bmp = runCatching { BitmapFactory.decodeByteArray(texBytes, 0, texBytes.size) }.getOrNull()
            if (bmp != null) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                textureId = ids[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
                bmp.recycle()
                hasTexture = true
            }
        }
    }

    private fun releaseMeshBuffers() {
        val bufs = intArrayOf(posVbo, normVbo, uvVbo, colorVbo, ibo, wireIbo).filter { it != 0 }.toIntArray()
        if (bufs.isNotEmpty()) GLES30.glDeleteBuffers(bufs.size, bufs, 0)
        if (textureId != 0) GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
        posVbo = 0; normVbo = 0; uvVbo = 0; colorVbo = 0; ibo = 0; wireIbo = 0; textureId = 0
        hasTexture = false; hasVertexColors = false; triIndexCount = 0; wireIndexCount = 0
    }

    private fun createFloatVbo(arr: FloatArray): Int {
        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        val fb = ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(arr).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, arr.size * 4, fb, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        return ids[0]
    }

    private fun createIntIbo(arr: IntArray): Int {
        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        val ib: IntBuffer = ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
        ib.put(arr).position(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ids[0])
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, arr.size * 4, ib, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        return ids[0]
    }

    private fun buildGridAndAxes() {
        val lines = ArrayList<Float>()
        val y = -1.05f
        for (i in -4..4) {
            val c = i * 0.55f
            lines.add(c); lines.add(y); lines.add(-2.2f)
            lines.add(c); lines.add(y); lines.add(2.2f)
            lines.add(-2.2f); lines.add(y); lines.add(c)
            lines.add(2.2f); lines.add(y); lines.add(c)
        }
        val gArr = lines.toFloatArray()
        gridVertCount = gArr.size / 3
        gridBuf = ByteBuffer.allocateDirect(gArr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(gArr); position(0)
        }

        val axes = floatArrayOf(
            0f, 0f, 0f, 1.35f, 0f, 0f,
            0f, 0f, 0f, 0f, 1.35f, 0f,
            0f, 0f, 0f, 0f, 0f, 1.35f
        )
        axesBuf = ByteBuffer.allocateDirect(axes.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(axes); position(0)
        }
    }

    private fun drawGrid() {
        val buf = gridBuf ?: return
        GLES30.glUseProgram(lineProgram)
        GLES30.glUniformMatrix4fv(uLineMvpLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniform4f(uLineColorLoc, 0.34f, 0.65f, 1.0f, 0.22f)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, buf)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridVertCount)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawAxes() {
        val buf = axesBuf ?: return
        GLES30.glUseProgram(lineProgram)
        GLES30.glUniformMatrix4fv(uLineMvpLoc, 1, false, mvpMatrix, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, buf)
        GLES30.glUniform4f(uLineColorLoc, 1.0f, 0.42f, 0.42f, 1.0f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, 2)
        GLES30.glUniform4f(uLineColorLoc, 0.29f, 0.87f, 0.50f, 1.0f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 2, 2)
        GLES30.glUniform4f(uLineColorLoc, 0.34f, 0.65f, 1.0f, 1.0f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 4, 2)
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES30.glCreateShader(type)
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val status = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES30.glDeleteShader(sh)
            return 0
        }
        return sh
    }

    companion object {
        private const val MESH_VERT_SHADER = """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aNormal;
            layout(location = 2) in vec2 aUv;
            layout(location = 3) in vec3 aColor;
            uniform mat4 uMvp;
            uniform mat4 uModel;
            out vec3 vNormal;
            out vec2 vUv;
            out vec3 vColor;
            void main() {
                vNormal = mat3(uModel) * aNormal;
                vUv = aUv;
                vColor = aColor;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val MESH_FRAG_SHADER = """
            #version 300 es
            precision mediump float;
            in vec3 vNormal;
            in vec2 vUv;
            in vec3 vColor;
            uniform vec3 uBaseColor;
            uniform int uUseTex;
            uniform int uUseVertexColor;
            uniform int uMode;
            uniform sampler2D uTex;
            out vec4 fragColor;
            void main() {
                vec3 n = normalize(vNormal);
                if (!gl_FrontFacing) n = -n;
                if (uMode == 1) {
                    fragColor = vec4(n * 0.5 + 0.5, 1.0);
                    return;
                }
                vec3 keyDir = normalize(vec3(0.55, 0.72, 0.65));
                vec3 rimDir = normalize(vec3(-0.7, 0.35, -0.55));
                float key = max(dot(n, keyDir), 0.0);
                float rim = max(dot(n, rimDir), 0.0) * 0.35;
                float ambient = 0.28;
                vec3 albedo = (uUseTex == 1) ? texture(uTex, vUv).rgb : ((uUseVertexColor == 1) ? vColor : uBaseColor);
                fragColor = vec4(albedo * (ambient + key * 0.78 + rim), 1.0);
            }
        """

        private const val LINE_VERT_SHADER = """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            uniform mat4 uMvp;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val LINE_FRAG_SHADER = """
            #version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() {
                fragColor = uColor;
            }
        """
    }
}
