package com.kinetimesh.ar

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ar.core.*
import com.kinetimesh.R
import com.kinetimesh.nativebridge.NativeScanner
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

@Composable
fun ArScanScreen(
    scanDir: File,
    onBack: () -> Unit,
    onFinishCapture: (frameCount: Int, basePlaneY: Float, qualityMode: Int) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var capturedCount by remember { mutableIntStateOf(0) }
    var sharpnessScore by remember { mutableDoubleStateOf(0.0) }
    var brightnessScore by remember { mutableDoubleStateOf(128.0) }
    var autoCapture by remember { mutableStateOf(true) }
    var objectRadiusM by remember { mutableFloatStateOf(0.16f) }
    var qualityMode by remember { mutableIntStateOf(1) } // 0=Fast, 1=High, 2=Ultra
    var trackingStatus by remember { mutableStateOf(context.getString(R.string.ar_status_aim)) }
    var hasTargetLocked by remember { mutableStateOf(false) }
    var basePlaneY by remember { mutableFloatStateOf(-0.15f) }
    var sectorStates by remember { mutableStateOf(BooleanArray(36)) }
    val manualCaptureRequested = remember { AtomicBoolean(false) }
    val lockCenterRequested = remember { AtomicBoolean(false) }

    val dome = remember { CoverageDome() }
    var writer by remember { mutableStateOf<ScanDatasetWriter?>(null) }

    val arSession = remember {
        runCatching {
            Session(context).apply {
                val cfg = Config(this).apply {
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                    focusMode = Config.FocusMode.AUTO
                    depthMode = if (isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)) {
                        Config.DepthMode.RAW_DEPTH_ONLY
                    } else if (isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                        Config.DepthMode.AUTOMATIC
                    } else {
                        Config.DepthMode.DISABLED
                    }
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                }
                configure(cfg)
            }
        }.getOrNull()
    }

    DisposableEffect(lifecycleOwner, arSession) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> runCatching { arSession?.resume() }
                Lifecycle.Event.ON_PAUSE -> runCatching { arSession?.pause() }
                Lifecycle.Event.ON_DESTROY -> runCatching { arSession?.close() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { arSession?.close() }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (arSession == null) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    stringResource(R.string.ar_not_supported),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(16.dp))
                Button(onClick = onBack) { Text(stringResource(R.string.ar_go_back)) }
            }
            return
        }

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val mainHandler = Handler(Looper.getMainLooper())
                @Suppress("DEPRECATION")
                val displayRotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ctx.display?.rotation ?: Surface.ROTATION_0
                } else {
                    (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
                }
                GLSurfaceView(ctx).apply {
                    preserveEGLContextOnPause = true
                    setEGLContextClientVersion(3)
                    setRenderer(
                        ArCameraGlRenderer(
                            context = ctx,
                            session = arSession,
                            displayRotation = displayRotation,
                            getObjectRadius = { objectRadiusM },
                            getAutoCapture = { autoCapture },
                            consumeManualTrigger = { manualCaptureRequested.getAndSet(false) },
                            consumeLockCenterTrigger = { lockCenterRequested.getAndSet(false) },
                            onFrameEvaluated = { sharpness, brightness, status, locked, planeY, curWriter, count ->
                                mainHandler.post {
                                    sharpnessScore = sharpness
                                    brightnessScore = brightness
                                    trackingStatus = status
                                    hasTargetLocked = locked
                                    basePlaneY = planeY
                                    if (curWriter != null) writer = curWriter
                                    capturedCount = count
                                    sectorStates = dome.sectorStates()
                                }
                            },
                            dome = dome,
                            scanDir = scanDir
                        )
                    )
                    renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                }
            }
        )

        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), CircleShape)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Color.White)
            }

            // Sharpness & tracking pill
            Surface(
                color = Color.Black.copy(alpha = 0.65f),
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val isSharp = sharpnessScore >= 55.0
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(if (isSharp) Color(0xFF4CAF50) else Color(0xFFFF9800), CircleShape)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(
                            if (isSharp) R.string.ar_sharp_ok else R.string.ar_sharp_blur,
                            sharpnessScore.toInt()
                        ),
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        // Coverage Dome Ring Overlay
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 72.dp)
        ) {
            CoverageRingIndicator(
                sectorStates = sectorStates,
                captured = capturedCount,
                total = dome.totalSectors
            )
        }

        // Bottom Controls Panel (constrained for tablet, padded for phone safe area)
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(12.dp),
            color = Color(0xFF0E1624).copy(alpha = 0.90f),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = when {
                        brightnessScore < 42.0 -> stringResource(R.string.light_too_dark)
                        brightnessScore > 220.0 -> stringResource(R.string.light_too_bright)
                        else -> trackingStatus
                    },
                    color = if (brightnessScore < 42.0 || brightnessScore > 220.0) Color(0xFFFFB74D) else Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(8.dp))

                // Object size slider
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.ar_radius_cm, (objectRadiusM * 100).toInt()),
                        color = Color(0xFFB0BEC5),
                        style = MaterialTheme.typography.labelMedium
                    )
                    Spacer(Modifier.width(12.dp))
                    Slider(
                        value = objectRadiusM,
                        onValueChange = { objectRadiusM = it },
                        valueRange = 0.08f..0.35f,
                        enabled = !hasTargetLocked,
                        modifier = Modifier.weight(1f)
                    )
                }

                // Quality chips
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.quality_label), color = Color(0xFFB0BEC5), style = MaterialTheme.typography.labelMedium)
                    listOf(
                        0 to stringResource(R.string.quality_fast),
                        1 to stringResource(R.string.quality_high),
                        2 to stringResource(R.string.quality_ultra)
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = qualityMode == mode,
                            onClick = { qualityMode = mode },
                            label = { Text(label) }
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!hasTargetLocked) {
                        Button(
                            onClick = { lockCenterRequested.set(true) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.CenterFocusStrong, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.ar_lock_center))
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = autoCapture, onCheckedChange = { autoCapture = it })
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.auto_label), color = Color.White, style = MaterialTheme.typography.labelMedium)
                        }

                        FilledIconButton(
                            onClick = { manualCaptureRequested.set(true) },
                            modifier = Modifier.size(52.dp)
                        ) {
                            Icon(Icons.Default.CameraAlt, contentDescription = stringResource(R.string.capture_cd))
                        }

                        Button(
                            onClick = {
                                writer?.finalizeMetadata()
                                onFinishCapture(capturedCount, basePlaneY, qualityMode)
                            },
                            enabled = capturedCount >= 8,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00C853))
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.generate_3d, capturedCount))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverageRingIndicator(sectorStates: BooleanArray, captured: Int, total: Int) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(92.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val sweep = 360f / 12f
            for (ring in 0 until 3) {
                val radius = size.minDimension * (0.28f + ring * 0.11f)
                for (az in 0 until 12) {
                    val idx = ring * 12 + az
                    val active = idx < sectorStates.size && sectorStates[idx]
                    drawArc(
                        color = if (active) Color(0xFF00E676) else Color.White.copy(alpha = 0.22f),
                        startAngle = az * sweep - 90f,
                        sweepAngle = sweep - 4f,
                        useCenter = false,
                        topLeft = Offset(center.x - radius, center.y - radius),
                        size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
                        style = Stroke(width = 6f, cap = StrokeCap.Round)
                    )
                }
            }
        }
        Surface(
            color = Color.Black.copy(alpha = 0.65f),
            shape = CircleShape
        ) {
            Text(
                text = "$captured/$total",
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

private class ArCameraGlRenderer(
    private val context: Context,
    private val session: Session,
    private val displayRotation: Int,
    private val getObjectRadius: () -> Float,
    private val getAutoCapture: () -> Boolean,
    private val consumeManualTrigger: () -> Boolean,
    private val consumeLockCenterTrigger: () -> Boolean,
    private val onFrameEvaluated: (
        sharpness: Double,
        brightness: Double,
        status: String,
        locked: Boolean,
        planeY: Float,
        writer: ScanDatasetWriter?,
        count: Int
    ) -> Unit,
    private val dome: CoverageDome,
    private val scanDir: File
) : GLSurfaceView.Renderer {

    private var cameraTexId = 0
    private var bgProgram = 0
    private var quadCoords: FloatBuffer? = null
    private var texCoords: FloatBuffer? = null
    private var transformedTexCoords: FloatBuffer? = null

    private var viewWidth = 1
    private var viewHeight = 1

    private var objectCenter: FloatArray? = null
    private var basePlaneY = -0.15f
    private var writer: ScanDatasetWriter? = null
    private var lastCaptureTimeMs = 0L
    private var lastUiDispatchMs = 0L
    private var lastReportedCount = -1
    private var lastReportedLocked = false

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        cameraTexId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        session.setCameraTextureName(cameraTexId)

        val vs = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES s_Texture;
            void main() {
                gl_FragColor = texture2D(s_Texture, v_TexCoord);
            }
        """.trimIndent()

        bgProgram = createProgram(vs, fs)

        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val uvs = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        quadCoords = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(quad); position(0)
        }
        texCoords = ByteBuffer.allocateDirect(uvs.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(uvs); position(0)
        }
        transformedTexCoords = ByteBuffer.allocateDirect(uvs.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        GLES30.glViewport(0, 0, width, height)
        session.setDisplayGeometry(displayRotation, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val frame = runCatching { session.update() }.getOrNull() ?: return

        // Draw camera feed
        if (frame.hasDisplayGeometryChanged()) {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                quadCoords,
                Coordinates2d.TEXTURE_NORMALIZED,
                transformedTexCoords
            )
        } else {
            transformedTexCoords?.position(0)
        }
        drawBackground()

        val cam = frame.camera
        if (cam.trackingState != TrackingState.TRACKING) {
            onFrameEvaluated(0.0, 128.0, context.getString(R.string.ar_status_init), objectCenter != null, basePlaneY, writer, writer?.frameCount ?: 0)
            return
        }

        // Lock object center when requested
        if (consumeLockCenterTrigger() && objectCenter == null) {
            val hits = frame.hitTest(viewWidth * 0.5f, viewHeight * 0.5f)
            val planeHit = hits.firstOrNull { it.trackable is Plane }
            val center = if (planeHit != null) {
                val p = planeHit.hitPose
                basePlaneY = p.ty()
                floatArrayOf(p.tx(), p.ty() + getObjectRadius() * 0.65f, p.tz())
            } else {
                // Fallback: 45 cm in front of camera
                val fwd = cam.pose.zAxis
                val pos = cam.pose.translation
                basePlaneY = pos[1] - 0.15f
                floatArrayOf(pos[0] - fwd[0] * 0.45f, pos[1] - fwd[1] * 0.45f, pos[2] - fwd[2] * 0.45f)
            }
            objectCenter = center
            dome.reset()
            writer = ScanDatasetWriter(scanDir, center, getObjectRadius(), basePlaneY)
        }

        // Evaluate sharpness & capture
        val camImage = runCatching { frame.acquireCameraImage() }.getOrNull()
        var sharpness = 0.0
        var brightness = 128.0
        if (camImage != null) {
            val yPlane = camImage.planes[0]
            sharpness = NativeScanner.nativeComputeSharpness(
                yPlane.buffer,
                camImage.width,
                camImage.height,
                yPlane.rowStride
            )
            brightness = NativeScanner.nativeComputeBrightness(
                yPlane.buffer,
                camImage.width,
                camImage.height,
                yPlane.rowStride
            )

            val center = objectCenter
            val curWriter = writer
            if (center != null && curWriter != null) {
                val camPos = cam.pose.translation
                val sector = dome.getSectorForCamera(camPos, center)
                val now = System.currentTimeMillis()
                val manual = consumeManualTrigger()
                val autoReady = getAutoCapture() &&
                    sector >= 0 &&
                    !dome.isSectorCaptured(sector) &&
                    sharpness >= 55.0 &&
                    (now - lastCaptureTimeMs > 450L)

                if (manual || autoReady) {
                    val depthImg = runCatching { frame.acquireRawDepthImage16Bits() }.getOrNull()
                        ?: runCatching { frame.acquireDepthImage16Bits() }.getOrNull()
                    if (curWriter.saveFrame(camImage, depthImg, cam.pose, cam.imageIntrinsics)) {
                        if (sector >= 0) dome.markSectorCaptured(sector)
                        lastCaptureTimeMs = now
                    }
                    depthImg?.close()
                }
            }
            camImage.close()
        }

        val status = when {
            objectCenter == null -> context.getString(R.string.ar_status_aim)
            (writer?.frameCount ?: 0) < 8 -> context.getString(R.string.ar_status_min, writer?.frameCount ?: 0)
            else -> context.getString(R.string.ar_status_good)
        }

        val curCount = writer?.frameCount ?: 0
        val curLocked = objectCenter != null
        val nowMs = System.currentTimeMillis()
        if (curCount != lastReportedCount || curLocked != lastReportedLocked || (nowMs - lastUiDispatchMs) > 140L) {
            lastReportedCount = curCount
            lastReportedLocked = curLocked
            lastUiDispatchMs = nowMs
            onFrameEvaluated(sharpness, brightness, status, curLocked, basePlaneY, writer, curCount)
        }
    }

    private fun drawBackground() {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(bgProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)

        val posLoc = GLES30.glGetAttribLocation(bgProgram, "a_Position")
        val texLoc = GLES30.glGetAttribLocation(bgProgram, "a_TexCoord")
        quadCoords?.position(0)
        transformedTexCoords?.position(0)

        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 0, quadCoords)
        GLES30.glEnableVertexAttribArray(texLoc)
        GLES30.glVertexAttribPointer(texLoc, 2, GLES30.GL_FLOAT, false, 0, transformedTexCoords)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glDisableVertexAttribArray(texLoc)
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
