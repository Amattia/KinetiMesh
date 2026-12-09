package com.kinetimesh.viewer

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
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
                // 3 edges per triangle: (v0-v1), (v1-v2), (v2-v0)
                wBuf.put(triCoords[0]); wBuf.put(triCoords[1]); wBuf.put(triCoords[2])
                wBuf.put(triCoords[3]); wBuf.put(triCoords[4]); wBuf.put(triCoords[5])
                wBuf.put(triCoords[3]); wBuf.put(triCoords[4]); wBuf.put(triCoords[5])
                wBuf.put(triCoords[6]); wBuf.put(triCoords[7]); wBuf.put(triCoords[8])
                wBuf.put(triCoords[6]); wBuf.put(triCoords[7]); wBuf.put(triCoords[8])
                wBuf.put(triCoords[0]); wBuf.put(triCoords[1]); wBuf.put(triCoords[2])
                bb.short // attribute byte count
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
    mesh: StlMeshData?,
    private val onWireframeChange: (() -> Boolean)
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

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                renderer.yawDeg = 35f
                renderer.pitchDeg = 25f
                renderer.zoom = 1.4f
                requestRender()
                return true
            }
        }
    )

    init {
        setEGLContextClientVersion(3)
        renderer = StlRenderer(mesh, onWireframeChange)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        doubleTapDetector.onTouchEvent(event)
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
        private val isWireframe: () -> Boolean
    ) : Renderer {

        @Volatile var yawDeg = 35f
        @Volatile var pitchDeg = 25f
        @Volatile var zoom = 1.4f

        private var program = 0
        private var gridProgram = 0
        private var gridBuffer: FloatBuffer? = null
        private var gridVertexCount = 0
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

            val gridVs = """
                uniform mat4 u_MVP;
                attribute vec4 a_Pos;
                void main() { gl_Position = u_MVP * a_Pos; }
            """.trimIndent()
            val gridFs = """
                precision mediump float;
                uniform vec4 u_Color;
                void main() { gl_FragColor = u_Color; }
            """.trimIndent()
            gridProgram = createProgram(gridVs, gridFs)

            // 10 mm build-plate grid (-100 mm .. +100 mm) at Z = 0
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
            GLES30.glViewport(0, 0, width, height)
            val ratio = width.toFloat() / max(1, height).toFloat()
            Matrix.perspectiveM(projMatrix, 0, 45f, ratio, 0.05f, 100f)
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

            // Z-up view (matches 3D printer build plate)
            Matrix.setLookAtM(viewMatrix, 0, eyeX, eyeY, eyeZ, 0f, 0f, 0f, 0f, 0f, 1f)
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, 0f, 0f, -mesh.sizeZ * normScale * 0.5f)
            Matrix.scaleM(modelMatrix, 0, normScale, normScale, normScale)

            Matrix.multiplyMM(mvMatrix, 0, viewMatrix, 0, modelMatrix, 0)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, mvMatrix, 0)

            // Draw 10 mm build-plate grid at Z = 0
            if (gridBuffer != null && gridVertexCount > 0) {
                GLES30.glUseProgram(gridProgram)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(gridProgram, "u_MVP"), 1, false, mvpMatrix, 0)
                GLES30.glUniform4f(GLES30.glGetUniformLocation(gridProgram, "u_Color"), 0.16f, 0.35f, 0.48f, 1.0f)
                val gPos = GLES30.glGetAttribLocation(gridProgram, "a_Pos")
                gridBuffer?.position(0)
                GLES30.glEnableVertexAttribArray(gPos)
                GLES30.glVertexAttribPointer(gPos, 3, GLES30.GL_FLOAT, false, 0, gridBuffer)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridVertexCount)
                GLES30.glDisableVertexAttribArray(gPos)
            }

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
