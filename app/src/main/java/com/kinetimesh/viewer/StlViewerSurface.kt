package com.kinetimesh.viewer

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class StlMeshData(
    val vertexCount: Int,
    val vertices: FloatBuffer,
    val normals: FloatBuffer,
    val wireframeVertexCount: Int,
    val wireframeVertices: FloatBuffer,
    val sizeX: Float,
    val sizeY: Float,
    val sizeZ: Float
) {
    /**
     * Möller–Trumbore ray-triangle intersection in local STL millimeter coordinates.
     */
    fun raycastClosestPoint(origin: FloatArray, dir: FloatArray): FloatArray? {
        val v = vertices.duplicate()
        v.position(0)
        val numTris = vertexCount / 3
        var bestT = Float.MAX_VALUE
        var hit: FloatArray? = null
        val eps = 1e-5f

        for (i in 0 until numTris) {
            val v0x = v.get(); val v0y = v.get(); val v0z = v.get()
            val v1x = v.get(); val v1y = v.get(); val v1z = v.get()
            val v2x = v.get(); val v2y = v.get(); val v2z = v.get()

            val e1x = v1x - v0x; val e1y = v1y - v0y; val e1z = v1z - v0z
            val e2x = v2x - v0x; val e2y = v2y - v0y; val e2z = v2z - v0z

            val hx = dir[1] * e2z - dir[2] * e2y
            val hy = dir[2] * e2x - dir[0] * e2z
            val hz = dir[0] * e2y - dir[1] * e2x
            val a = e1x * hx + e1y * hy + e1z * hz
            if (a > -eps && a < eps) continue

            val f = 1f / a
            val sx = origin[0] - v0x; val sy = origin[1] - v0y; val sz = origin[2] - v0z
            val u = f * (sx * hx + sy * hy + sz * hz)
            if (u < 0f || u > 1f) continue

            val qx = sy * e1z - sz * e1y
            val qy = sz * e1x - sx * e1z
            val qz = sx * e1y - sy * e1x
            val w = f * (dir[0] * qx + dir[1] * qy + dir[2] * qz)
            if (w < 0f || u + w > 1f) continue

            val t = f * (e2x * qx + e2y * qy + e2z * qz)
            if (t > eps && t < bestT) {
                bestT = t
                hit = floatArrayOf(origin[0] + dir[0] * t, origin[1] + dir[1] * t, origin[2] + dir[2] * t)
            }
        }
        return hit
    }

    companion object {
        fun loadBinaryStl(file: File): StlMeshData? {
            if (!file.exists() || file.length() < 84) return null
            val allBytes = file.readBytes()
            if (allBytes.size < 84) return null

            val bb = ByteBuffer.wrap(allBytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(80)
            val numTris = bb.int
            if (numTris <= 0 || numTris > 2_000_000) return null
            if (allBytes.size < 84 + numTris * 50) return null

            val vertCount = numTris * 3
            val wireCount = numTris * 6
            val vBuf = ByteBuffer.allocateDirect(vertCount * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val nBuf = ByteBuffer.allocateDirect(vertCount * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val wBuf = ByteBuffer.allocateDirect(wireCount * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE

            val triCoords = FloatArray(9)
            for (i in 0 until numTris) {
                val nx = bb.float; val ny = bb.float; val nz = bb.float
                for (k in 0 until 3) {
                    val x = bb.float; val y = bb.float; val z = bb.float
                    triCoords[k * 3 + 0] = x
                    triCoords[k * 3 + 1] = y
                    triCoords[k * 3 + 2] = z
                    vBuf.put(x); vBuf.put(y); vBuf.put(z)
                    nBuf.put(nx); nBuf.put(ny); nBuf.put(nz)
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                    if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
                }
                wBuf.put(triCoords[0]); wBuf.put(triCoords[1]); wBuf.put(triCoords[2])
                wBuf.put(triCoords[3]); wBuf.put(triCoords[4]); wBuf.put(triCoords[5])
                wBuf.put(triCoords[3]); wBuf.put(triCoords[4]); wBuf.put(triCoords[5])
                wBuf.put(triCoords[6]); wBuf.put(triCoords[7]); wBuf.put(triCoords[8])
                wBuf.put(triCoords[6]); wBuf.put(triCoords[7]); wBuf.put(triCoords[8])
                wBuf.put(triCoords[0]); wBuf.put(triCoords[1]); wBuf.put(triCoords[2])
                bb.short
            }
            vBuf.position(0)
            nBuf.position(0)
            wBuf.position(0)
            return StlMeshData(
                vertexCount = vertCount,
                vertices = vBuf,
                normals = nBuf,
                wireframeVertexCount = wireCount,
                wireframeVertices = wBuf,
                sizeX = maxX - minX,
                sizeY = maxY - minY,
                sizeZ = maxZ - minZ
            )
        }
    }
}

class StlSurfaceView(
    context: Context,
    private val mesh: StlMeshData?,
    private val isWireframe: () -> Boolean,
    private val getPrinterVolumeMm: () -> FloatArray?,
    private val isCaliperActive: () -> Boolean,
    private val onCaliperDistanceMm: (Float?, Int) -> Unit
) : GLSurfaceView(context) {

    private val renderer: StlRenderer
    private var lastX = 0f
    private var lastY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                renderer.zoom /= detector.scaleFactor
                renderer.zoom = renderer.zoom.coerceIn(0.4f, 4.0f)
                requestRender()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                renderer.yawDeg = 35f
                renderer.pitchDeg = 25f
                renderer.zoom = 1.4f
                requestRender()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isCaliperActive() && mesh != null) {
                    val tapX = e.x
                    val tapY = e.y
                    queueEvent {
                        renderer.pickCaliperPoint(tapX, tapY)
                        requestRender()
                    }
                    return true
                }
                return false
            }
        }
    )

    init {
        setEGLContextClientVersion(3)
        renderer = StlRenderer(mesh, isWireframe, getPrinterVolumeMm, onCaliperDistanceMm)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun clearCaliperPoints() {
        queueEvent {
            renderer.caliperPts.clear()
            onCaliperDistanceMm(null, 0)
            requestRender()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    renderer.yawDeg += dx * 0.45f
                    renderer.pitchDeg = (renderer.pitchDeg + dy * 0.45f).coerceIn(-85f, 85f)
                    lastX = event.x
                    lastY = event.y
                    requestRender()
                }
            }
        }
        return true
    }

    private class StlRenderer(
        private val mesh: StlMeshData?,
        private val isWireframe: () -> Boolean,
        private val getPrinterVolumeMm: () -> FloatArray?,
        private val onCaliperDistanceMm: (Float?, Int) -> Unit
    ) : Renderer {

        @Volatile var yawDeg = 35f
        @Volatile var pitchDeg = 25f
        @Volatile var zoom = 1.4f

        val caliperPts = ArrayList<FloatArray>(2)

        private var program = 0
        private var lineProgram = 0
        private var gridBuffer: FloatBuffer? = null
        private var gridVertexCount = 0
        private var cachedBoxBuffer: FloatBuffer? = null
        private var cachedBoxDims = floatArrayOf(-1f, -1f, -1f)
        private val caliperBuffer: FloatBuffer =
            ByteBuffer.allocateDirect(2 * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        private val mainHandler = Handler(Looper.getMainLooper())
        private var viewWidth = 1
        private var viewHeight = 1
        private val projMatrix = FloatArray(16)
        private val viewMatrix = FloatArray(16)
        private val modelMatrix = FloatArray(16)
        private val mvpMatrix = FloatArray(16)
        private val mvMatrix = FloatArray(16)

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES30.glClearColor(0.08f, 0.10f, 0.14f, 1.0f)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            val vs = """
                uniform mat4 u_MVP;
                uniform mat4 u_MV;
                attribute vec4 a_Pos;
                attribute vec3 a_Normal;
                varying vec3 v_Normal;
                varying vec3 v_Pos;
                void main() {
                    gl_Position = u_MVP * a_Pos;
                    v_Pos = vec3(u_MV * a_Pos);
                    v_Normal = normalize(mat3(u_MV) * a_Normal);
                }
            """.trimIndent()

            val fs = """
                precision mediump float;
                varying vec3 v_Normal;
                varying vec3 v_Pos;
                uniform vec3 u_Color;
                void main() {
                    vec3 n = normalize(v_Normal);
                    vec3 lightDir = normalize(vec3(0.4, 0.7, 0.9));
                    float diff = max(abs(dot(n, lightDir)), 0.15);
                    vec3 viewDir = normalize(-v_Pos);
                    vec3 halfVec = normalize(lightDir + viewDir);
                    float spec = pow(max(abs(dot(n, halfVec)), 0.0), 24.0) * 0.25;
                    vec3 col = u_Color * (0.25 + 0.75 * diff) + vec3(spec);
                    gl_FragColor = vec4(col, 1.0);
                }
            """.trimIndent()

            program = createProgram(vs, fs)

            val lineVs = """
                uniform mat4 u_MVP;
                attribute vec4 a_Pos;
                void main() {
                    gl_Position = u_MVP * a_Pos;
                    gl_PointSize = 18.0;
                }
            """.trimIndent()
            val lineFs = """
                precision mediump float;
                uniform vec4 u_Color;
                void main() { gl_FragColor = u_Color; }
            """.trimIndent()
            lineProgram = createProgram(lineVs, lineFs)

            val lines = ArrayList<Float>()
            val halfMm = 100f
            val stepMm = 10f
            var v = -halfMm
            while (v <= halfMm + 0.1f) {
                lines.add(v); lines.add(-halfMm); lines.add(0f)
                lines.add(v); lines.add(halfMm); lines.add(0f)
                lines.add(-halfMm); lines.add(v); lines.add(0f)
                lines.add(halfMm); lines.add(v); lines.add(0f)
                v += stepMm
            }
            gridVertexCount = lines.size / 3
            gridBuffer = ByteBuffer.allocateDirect(lines.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                for (f in lines) put(f)
                position(0)
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewWidth = max(1, width)
            viewHeight = max(1, height)
            GLES30.glViewport(0, 0, width, height)
            val ratio = width.toFloat() / max(1, height).toFloat()
            Matrix.perspectiveM(projMatrix, 0, 45f, ratio, 0.05f, 100f)
        }

        fun pickCaliperPoint(tapX: Float, tapY: Float) {
            if (mesh == null) return
            val invMvp = FloatArray(16)
            if (!Matrix.invertM(invMvp, 0, mvpMatrix, 0)) return

            val ndcX = (2f * tapX / viewWidth) - 1f
            val ndcY = 1f - (2f * tapY / viewHeight)

            val nearNdc = floatArrayOf(ndcX, ndcY, -1f, 1f)
            val farNdc = floatArrayOf(ndcX, ndcY, 1f, 1f)
            val nearObj = FloatArray(4)
            val farObj = FloatArray(4)

            Matrix.multiplyMV(nearObj, 0, invMvp, 0, nearNdc, 0)
            Matrix.multiplyMV(farObj, 0, invMvp, 0, farNdc, 0)
            if (nearObj[3] == 0f || farObj[3] == 0f) return

            val p0 = floatArrayOf(nearObj[0] / nearObj[3], nearObj[1] / nearObj[3], nearObj[2] / nearObj[3])
            val p1 = floatArrayOf(farObj[0] / farObj[3], farObj[1] / farObj[3], farObj[2] / farObj[3])
            val dx = p1[0] - p0[0]; val dy = p1[1] - p0[1]; val dz = p1[2] - p0[2]
            val len = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-6f)
            val dir = floatArrayOf(dx / len, dy / len, dz / len)

            val hit = mesh.raycastClosestPoint(p0, dir) ?: return
            if (caliperPts.size >= 2) caliperPts.clear()
            caliperPts.add(hit)

            if (caliperPts.size == 2) {
                val a = caliperPts[0]; val b = caliperPts[1]
                val dist = sqrt(
                    (a[0] - b[0]) * (a[0] - b[0]) +
                        (a[1] - b[1]) * (a[1] - b[1]) +
                        (a[2] - b[2]) * (a[2] - b[2])
                )
                mainHandler.post { onCaliperDistanceMm(dist, 2) }
            } else {
                mainHandler.post { onCaliperDistanceMm(null, 1) }
            }
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            if (mesh == null) return

            val maxDim = max(mesh.sizeX, max(mesh.sizeY, mesh.sizeZ)).coerceAtLeast(1f)
            val normScale = 1.2f / maxDim

            val yaw = Math.toRadians(yawDeg.toDouble())
            val pitch = Math.toRadians(pitchDeg.toDouble())
            val dist = 2.6f * zoom
            val eyeX = (dist * cos(pitch) * cos(yaw)).toFloat()
            val eyeY = (dist * cos(pitch) * sin(yaw)).toFloat()
            val eyeZ = (dist * sin(pitch)).toFloat()

            Matrix.setLookAtM(viewMatrix, 0, eyeX, eyeY, eyeZ, 0f, 0f, 0f, 0f, 0f, 1f)
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, 0f, 0f, -mesh.sizeZ * normScale * 0.5f)
            Matrix.scaleM(modelMatrix, 0, normScale, normScale, normScale)

            Matrix.multiplyMM(mvMatrix, 0, viewMatrix, 0, modelMatrix, 0)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, mvMatrix, 0)

            // 1. Build-plate grid at Z = 0
            if (gridBuffer != null && gridVertexCount > 0) {
                drawLines(gridBuffer!!, gridVertexCount, 0.16f, 0.35f, 0.48f, 1.0f)
            }

            // 2. Optional Printer Volume Box (cached FloatBuffer, zero per-frame allocation)
            val vol = getPrinterVolumeMm()
            if (vol != null && vol.size >= 3) {
                if (cachedBoxBuffer == null ||
                    cachedBoxDims[0] != vol[0] ||
                    cachedBoxDims[1] != vol[1] ||
                    cachedBoxDims[2] != vol[2]
                ) {
                    cachedBoxDims[0] = vol[0]; cachedBoxDims[1] = vol[1]; cachedBoxDims[2] = vol[2]
                    val hx = vol[0] * 0.5f; val hy = vol[1] * 0.5f; val hz = vol[2]
                    val boxVerts = floatArrayOf(
                        -hx,-hy,0f,  hx,-hy,0f,   hx,-hy,0f,  hx, hy,0f,   hx, hy,0f, -hx, hy,0f,  -hx, hy,0f, -hx,-hy,0f,
                        -hx,-hy,hz,  hx,-hy,hz,   hx,-hy,hz,  hx, hy,hz,   hx, hy,hz, -hx, hy,hz,  -hx, hy,hz, -hx,-hy,hz,
                        -hx,-hy,0f, -hx,-hy,hz,   hx,-hy,0f,  hx,-hy,hz,   hx, hy,0f,  hx, hy,hz,  -hx, hy,0f, -hx, hy,hz
                    )
                    cachedBoxBuffer = ByteBuffer.allocateDirect(boxVerts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                        put(boxVerts); position(0)
                    }
                }
                val fits = mesh.sizeX <= vol[0] && mesh.sizeY <= vol[1] && mesh.sizeZ <= vol[2]
                if (fits) drawLines(cachedBoxBuffer!!, 24, 0.0f, 0.85f, 0.45f, 1.0f)
                else drawLines(cachedBoxBuffer!!, 24, 1.0f, 0.35f, 0.35f, 1.0f)
            }

            // 3. Mesh
            GLES30.glUseProgram(program)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "u_MVP"), 1, false, mvpMatrix, 0)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "u_MV"), 1, false, mvMatrix, 0)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "u_Color"), 0.25f, 0.72f, 0.95f)

            val posLoc = GLES30.glGetAttribLocation(program, "a_Pos")
            val normLoc = GLES30.glGetAttribLocation(program, "a_Normal")

            if (isWireframe()) {
                mesh.wireframeVertices.position(0)
                GLES30.glEnableVertexAttribArray(posLoc)
                GLES30.glVertexAttribPointer(posLoc, 3, GLES30.GL_FLOAT, false, 0, mesh.wireframeVertices)
                GLES30.glDisableVertexAttribArray(normLoc)
                GLES30.glVertexAttrib3f(normLoc, 0f, 0f, 1f)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, mesh.wireframeVertexCount)
                GLES30.glDisableVertexAttribArray(posLoc)
            } else {
                mesh.vertices.position(0)
                mesh.normals.position(0)
                GLES30.glEnableVertexAttribArray(posLoc)
                GLES30.glVertexAttribPointer(posLoc, 3, GLES30.GL_FLOAT, false, 0, mesh.vertices)
                GLES30.glEnableVertexAttribArray(normLoc)
                GLES30.glVertexAttribPointer(normLoc, 3, GLES30.GL_FLOAT, false, 0, mesh.normals)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, mesh.vertexCount)
                GLES30.glDisableVertexAttribArray(posLoc)
                GLES30.glDisableVertexAttribArray(normLoc)
            }

            // 4. Caliper points & measurement line (reusing pre-allocated buffer)
            if (caliperPts.isNotEmpty()) {
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                caliperBuffer.clear()
                for (pt in caliperPts) {
                    caliperBuffer.put(pt[0]); caliperBuffer.put(pt[1]); caliperBuffer.put(pt[2])
                }
                caliperBuffer.position(0)
                GLES30.glUseProgram(lineProgram)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(lineProgram, "u_MVP"), 1, false, mvpMatrix, 0)
                GLES30.glUniform4f(GLES30.glGetUniformLocation(lineProgram, "u_Color"), 1.0f, 0.85f, 0.15f, 1.0f)
                val lPos = GLES30.glGetAttribLocation(lineProgram, "a_Pos")
                GLES30.glEnableVertexAttribArray(lPos)
                GLES30.glVertexAttribPointer(lPos, 3, GLES30.GL_FLOAT, false, 0, caliperBuffer)
                GLES30.glDrawArrays(GLES30.GL_POINTS, 0, caliperPts.size)
                if (caliperPts.size == 2) {
                    GLES30.glDrawArrays(GLES30.GL_LINES, 0, 2)
                }
                GLES30.glDisableVertexAttribArray(lPos)
                GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            }
        }

        private fun drawLines(buf: FloatBuffer, count: Int, r: Float, g: Float, b: Float, a: Float) {
            GLES30.glUseProgram(lineProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(lineProgram, "u_MVP"), 1, false, mvpMatrix, 0)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(lineProgram, "u_Color"), r, g, b, a)
            val gPos = GLES30.glGetAttribLocation(lineProgram, "a_Pos")
            buf.position(0)
            GLES30.glEnableVertexAttribArray(gPos)
            GLES30.glVertexAttribPointer(gPos, 3, GLES30.GL_FLOAT, false, 0, buf)
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, count)
            GLES30.glDisableVertexAttribArray(gPos)
        }

        private fun createProgram(vs: String, fs: String): Int {
            fun compile(type: Int, src: String): Int {
                val s = GLES30.glCreateShader(type)
                GLES30.glShaderSource(s, src)
                GLES30.glCompileShader(s)
                return s
            }
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(p)
            return p
        }
    }
}
