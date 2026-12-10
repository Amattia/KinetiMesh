package com.kinetimesh.ar

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ar.core.*
import com.kinetimesh.R
import com.kinetimesh.nativebridge.NativeScanner
import com.kinetimesh.ui.ArThreeLevelsDiagram
import com.kinetimesh.ui.Scan3DColors
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private data class ArUiTelemetry(
    val sharpness: Double = 0.0,
    val brightness: Double = 128.0,
    val trackingReady: Boolean = false,
    val hasTargetLocked: Boolean = false,
    val surfaceHitLevel: Int = 0, // 0=none, 1=point/depth, 2=horizontal plane
    val preLockDistCm: Int = 0,
    val hasDetectedPlane: Boolean = false,
    val basePlaneY: Float = -0.15f,
    val frameCount: Int = 0,
    val sectorStates: BooleanArray = BooleanArray(36),
    val guidance: GuidanceState? = null,
    val targetScreenX: Float = 0.5f,
    val targetScreenY: Float = 0.5f,
    val targetInFront: Boolean = false,
    val targetRadiusFrac: Float = 0.16f,
    val justCapturedTick: Int = 0
)

@Composable
fun ArScanScreen(
    scanDir: File,
    onBack: () -> Unit,
    onFinishCapture: (frameCount: Int, basePlaneY: Float, clipBasePlane: Boolean, qualityMode: Int) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    BackHandler(onBack = onBack)

    var telemetry by remember { mutableStateOf(ArUiTelemetry()) }
    var autoCapture by remember { mutableStateOf(true) }
    var qualityMode by remember { mutableIntStateOf(1) } // 0=Fast, 1=High, 2=Ultra
    var showGuideDialog by remember { mutableStateOf(false) }
    val manualCaptureRequested = remember { AtomicBoolean(false) }
    val lockCenterRequested = remember { AtomicBoolean(false) }
    val recenterRequested = remember { AtomicBoolean(false) }

    val dome = remember { CoverageDome() }
    var writer by remember { mutableStateOf<ScanDatasetWriter?>(null) }

    val arSession = remember {
        runCatching {
            Session(context).apply {
                val cfg = Config(this).apply {
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                    focusMode = Config.FocusMode.AUTO
                    // Disable ARCore monocular depth net: MVS computes true multi-view metric depth offline,
                    // while disabling DepthMode avoids spherical_rectifier RET_CHECK errors & keeps VIO 60fps smooth!
                    depthMode = Config.DepthMode.DISABLED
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
            runCatching { writer?.closeAnchors() }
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
                    keepScreenOn = true
                    preserveEGLContextOnPause = true
                    setEGLContextClientVersion(3)
                    setRenderer(
                        ArCameraGlRenderer(
                            session = arSession,
                            displayRotation = displayRotation,
                            getAutoCapture = { autoCapture },
                            consumeManualTrigger = { manualCaptureRequested.getAndSet(false) },
                            consumeLockCenterTrigger = { lockCenterRequested.getAndSet(false) },
                            consumeRecenterTrigger = { recenterRequested.getAndSet(false) },
                            onTelemetry = { t, curWriter ->
                                mainHandler.post {
                                    telemetry = t
                                    if (curWriter != null) writer = curWriter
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

        // Live AR Aiming Reticle (before lock) OR Projected 3D Target Framing Overlay (after lock)
        ArFramingOverlay(
            telemetry = telemetry,
            modifier = Modifier.fillMaxSize()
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

            // Right: Live Distance pill (once locked) + Sharpness pill + Quick Guide (?) button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val gDist = telemetry.guidance?.distanceMeters ?: 0f
                if (telemetry.hasTargetLocked && gDist > 0.05f) {
                    val distCm = (gDist * 100f).toInt()
                    val distOk = distCm in 35..125
                    Surface(
                        color = Color.Black.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(
                            1.dp,
                            if (distOk) Color(0xFF00E676).copy(alpha = 0.6f) else Color(0xFFFF9800)
                        )
                    ) {
                        Text(
                            text = stringResource(if (distOk) R.string.ar_dist_ok else R.string.ar_dist_warn, distCm),
                            color = if (distOk) Color(0xFF69F0AE) else Color(0xFFFFB74D),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isSharp = telemetry.sharpness >= 55.0
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(if (isSharp) Color(0xFF4CAF50) else Color(0xFFFF9800), CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                if (isSharp) R.string.ar_sharp_ok else R.string.ar_sharp_blur,
                                telemetry.sharpness.toInt()
                            ),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                if (telemetry.hasTargetLocked) {
                    IconButton(
                        onClick = { recenterRequested.set(true) },
                        modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    ) {
                        Icon(
                            Icons.Default.CenterFocusStrong,
                            contentDescription = stringResource(R.string.ar_lock_center),
                            tint = Color(0xFF00E5FF)
                        )
                    }
                }
                IconButton(
                    onClick = { showGuideDialog = true },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), CircleShape)
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.HelpOutline,
                        contentDescription = stringResource(R.string.home_tutorial_cd),
                        tint = Color.White
                    )
                }
            }
        }

        // Top-center: Pre-lock surface badge OR Post-lock Coverage Dome + Live Direction Guide
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!telemetry.hasTargetLocked) {
                val (badgeColor, badgeText) = when {
                    !telemetry.trackingReady -> Color(0xFFFF9800) to stringResource(R.string.ar_status_init)
                    telemetry.preLockDistCm in 22..135 ->
                        Color(0xFF00E676) to stringResource(R.string.ar_prelock_dist, telemetry.preLockDistCm)
                    telemetry.surfaceHitLevel == 2 -> Color(0xFF00E676) to stringResource(R.string.ar_plane_ready)
                    telemetry.surfaceHitLevel == 1 -> Color(0xFF29B6F6) to stringResource(R.string.ar_surface_point)
                    else -> Color(0xFFFFB74D) to stringResource(R.string.ar_aim_reticle)
                }
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .background(badgeColor, CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = badgeText,
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            } else {
                val guidance = telemetry.guidance
                val activeRing = guidance?.targetRing ?: dome.activeRing
                CoverageRingIndicator(
                    sectorStates = telemetry.sectorStates,
                    activeRing = activeRing,
                    currentSector = guidance?.currentSector ?: -1,
                    nextTargetSector = guidance?.nextTargetSector ?: -1,
                    ringCaptured = guidance?.ringCapturedCounts?.getOrElse(activeRing) { 0 } ?: 0,
                    ringTotal = dome.azimuthBins
                )
                Spacer(Modifier.height(6.dp))

                // Tappable 3-phase stepper: 1. Centro -> 2. Basso -> 3. Alto (locked phase, user can switch anytime)
                if (guidance != null) {
                    val counts = guidance.ringCapturedCounts
                    val levelSpecs = listOf(
                        Triple(1, stringResource(R.string.ar_phase_1), counts.getOrElse(1) { 0 }),
                        Triple(0, stringResource(R.string.ar_phase_2), counts.getOrElse(0) { 0 }),
                        Triple(2, stringResource(R.string.ar_phase_3), counts.getOrElse(2) { 0 })
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        levelSpecs.forEach { (ringIdx, label, count) ->
                            val isActive = activeRing == ringIdx
                            val isDone = count >= dome.azimuthBins
                            val borderColor = when {
                                isActive -> Color(0xFF00E5FF)
                                isDone -> Color(0xFF00E676)
                                else -> Color.White.copy(alpha = 0.22f)
                            }
                            val bgColor = when {
                                isActive -> Color(0xDD0A3548)
                                isDone -> Color(0xCC0D3B23)
                                else -> Color(0xAA0E1624)
                            }
                            Surface(
                                onClick = { dome.setActiveRing(ringIdx) },
                                color = bgColor,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(if (isActive) 2.dp else 1.dp, borderColor)
                            ) {
                                Text(
                                    text = if (isDone) "$label ✓" else "$label $count/12",
                                    color = if (isDone) Color(0xFF69F0AE) else Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }

                // Calm, exact distance + angle guidance pill (never oscillates left/right!)
                if (guidance != null) {
                    Spacer(Modifier.height(8.dp))
                    val offCenter = telemetry.frameCount >= 4 && (!telemetry.targetInFront ||
                        hypot(telemetry.targetScreenX - 0.5f, telemetry.targetScreenY - 0.5f) > 0.44f)
                    val curDeg = guidance.elevationDeg.toInt().coerceIn(-20, 89)
                    val distCm = (guidance.distanceMeters * 100f).toInt()
                    val (guideBg, guideText) = when {
                        guidance.action == GuidanceAction.COMPLETE ->
                            Color(0xFF00C853) to stringResource(R.string.ar_guide_complete)
                        offCenter ->
                            Color(0xFFE65100) to stringResource(R.string.ar_recenter_hint)
                        guidance.action == GuidanceAction.TOO_CLOSE ->
                            Color(0xFFE65100) to stringResource(R.string.ar_guide_too_close, distCm)
                        guidance.action == GuidanceAction.TOO_FAR ->
                            Color(0xFFE65100) to stringResource(R.string.ar_guide_too_far, distCm)
                        guidance.action == GuidanceAction.MOVE_UP ->
                            Color(0xFF0277BD) to stringResource(
                                R.string.ar_guide_raise_deg,
                                curDeg,
                                guidance.targetRingMinDeg,
                                guidance.targetRingMaxDeg
                            )
                        guidance.action == GuidanceAction.MOVE_DOWN ->
                            Color(0xFF0277BD) to stringResource(
                                R.string.ar_guide_lower_deg,
                                curDeg,
                                guidance.targetRingMinDeg,
                                guidance.targetRingMaxDeg
                            )
                        else ->
                            Color(0xCC0D4F2E) to stringResource(
                                R.string.ar_guide_orbit_ok,
                                curDeg,
                                guidance.currentRingCaptured
                            )
                    }
                    Surface(
                        color = guideBg,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(
                            text = guideText,
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }

        // Right-edge Live Vertical Angle/Height Gauge (shows exact elevation & green target zone!)
        val liveGuidance = telemetry.guidance
        if (telemetry.hasTargetLocked && liveGuidance != null) {
            ElevationAngleGauge(
                elevationDeg = liveGuidance.elevationDeg,
                targetRing = liveGuidance.targetRing,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
            )
        }

        // Bottom Controls Panel
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(12.dp),
            color = Color(0xFF0E1624).copy(alpha = 0.92f),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                val capturedSectors = telemetry.guidance?.capturedSectors ?: 0
                val statusMessage = when {
                    telemetry.brightness < 42.0 -> stringResource(R.string.light_too_dark)
                    telemetry.brightness > 220.0 -> stringResource(R.string.light_too_bright)
                    !telemetry.trackingReady -> stringResource(R.string.ar_status_init)
                    !telemetry.hasTargetLocked -> stringResource(R.string.ar_status_aim)
                    capturedSectors >= dome.totalSectors -> stringResource(R.string.ar_guide_complete)
                    capturedSectors >= 20 -> stringResource(R.string.ar_guide_ready, capturedSectors)
                    telemetry.frameCount < 8 -> stringResource(R.string.ar_status_min, telemetry.frameCount)
                    else -> stringResource(R.string.ar_status_good)
                }
                Text(
                    text = statusMessage,
                    color = when {
                        telemetry.brightness < 42.0 || telemetry.brightness > 220.0 -> Color(0xFFFFB74D)
                        capturedSectors >= 20 -> Color(0xFF69F0AE)
                        else -> Color.White
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )

                // Clear scan completion progress bar once locked
                if (telemetry.hasTargetLocked) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (capturedSectors.toFloat() / dome.totalSectors.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp),
                        color = if (capturedSectors >= 20) Color(0xFF00E676) else Color(0xFF29B6F6),
                        trackColor = Color.White.copy(alpha = 0.16f)
                    )
                }

                Spacer(Modifier.height(8.dp))

                // Quality chips (object size & bounds are now 100% automatic!)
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
                    if (!telemetry.hasTargetLocked) {
                        Button(
                            onClick = { lockCenterRequested.set(true) },
                            enabled = telemetry.trackingReady,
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

                        val readyStrong = capturedSectors >= 20
                        Button(
                            onClick = {
                                writer?.finalizeMetadata()
                                onFinishCapture(
                                    telemetry.frameCount,
                                    telemetry.basePlaneY,
                                    telemetry.hasDetectedPlane,
                                    qualityMode
                                )
                            },
                            enabled = telemetry.frameCount >= 8,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (readyStrong) Color(0xFF00C853) else Color(0xFF2E7D32)
                            )
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.generate_3d, telemetry.frameCount))
                        }
                    }
                }
            }
        }

        if (showGuideDialog) {
            AlertDialog(
                onDismissRequest = { showGuideDialog = false },
                containerColor = Scan3DColors.SurfaceCard,
                title = {
                    Text(
                        text = stringResource(R.string.tut_ar_levels_title),
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    ArThreeLevelsDiagram()
                },
                confirmButton = {
                    Button(onClick = { showGuideDialog = false }) {
                        Text(stringResource(R.string.ar_guide_got_it))
                    }
                }
            )
        }
    }
}

@Composable
private fun ArFramingOverlay(telemetry: ArUiTelemetry, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f

        if (!telemetry.hasTargetLocked) {
            // Crisp center reticle before locking object
            val reticleColor = when (telemetry.surfaceHitLevel) {
                2 -> Color(0xFF00E676)
                1 -> Color(0xFF29B6F6)
                else -> Color.White.copy(alpha = 0.85f)
            }
            val r = size.minDimension * 0.14f
            drawCircle(
                color = reticleColor.copy(alpha = 0.75f),
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f)))
            )
            // Center crosshair
            val arm = 18f
            drawLine(reticleColor, Offset(cx - arm, cy), Offset(cx + arm, cy), strokeWidth = 3f)
            drawLine(reticleColor, Offset(cx, cy - arm), Offset(cx, cy + arm), strokeWidth = 3f)
            drawCircle(reticleColor, radius = 5f, center = Offset(cx, cy))
        } else {
            // Subtle center guide circle
            val guideR = size.minDimension * 0.24f
            val distNorm = if (telemetry.targetInFront) {
                hypot(telemetry.targetScreenX - 0.5f, telemetry.targetScreenY - 0.5f)
            } else 1.0f
            val isCentered = telemetry.targetInFront && distNorm <= 0.26f

            drawCircle(
                color = (if (isCentered) Color(0xFF00E676) else Color(0xFFFFB74D)).copy(alpha = 0.35f),
                radius = guideR,
                center = Offset(cx, cy),
                style = Stroke(width = 2.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
            )

            // Projected 3D locked object center + estimated object framing ring
            if (telemetry.targetInFront) {
                val tx = telemetry.targetScreenX.coerceIn(-0.2f, 1.2f) * size.width
                val ty = telemetry.targetScreenY.coerceIn(-0.2f, 1.2f) * size.height
                val objR = (telemetry.targetRadiusFrac * size.minDimension).coerceIn(48f, size.minDimension * 0.34f)
                val targetColor = if (isCentered) Color(0xFF00E676) else Color(0xFFFF9800)

                drawCircle(
                    color = targetColor.copy(alpha = 0.80f),
                    radius = objR,
                    center = Offset(tx, ty),
                    style = Stroke(width = 3.5f)
                )
                drawCircle(color = targetColor, radius = 7f, center = Offset(tx, ty))

                // If off-center, draw pulling line from screen center to locked object
                if (!isCentered) {
                    drawLine(
                        color = Color(0xFFFF9800).copy(alpha = 0.85f),
                        start = Offset(cx, cy),
                        end = Offset(tx, ty),
                        strokeWidth = 3f,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

/**
 * Clean single-phase 12-sector circular orbit dial for the active scanning phase.
 * Green = captured, Cyan + white dot = your live azimuth position, Amber = next sector.
 */
@Composable
private fun CoverageRingIndicator(
    sectorStates: BooleanArray,
    activeRing: Int,
    currentSector: Int,
    nextTargetSector: Int,
    ringCaptured: Int,
    ringTotal: Int
) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(106.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val sweep = 360f / 12f
            drawCircle(
                color = Color.Black.copy(alpha = 0.56f),
                radius = size.minDimension * 0.49f
            )

            val radius = size.minDimension * 0.40f
            val curAz = if (currentSector >= 0) currentSector % 12 else -1
            val nextAz = if (nextTargetSector >= 0 && nextTargetSector / 12 == activeRing) nextTargetSector % 12 else -1

            for (az in 0 until 12) {
                val idx = activeRing * 12 + az
                val captured = idx < sectorStates.size && sectorStates[idx]
                val isCurrent = (az == curAz)
                val isNext = (az == nextAz) && !captured
                val startAngle = az * sweep - 90f

                val color = when {
                    isCurrent -> Color(0xFF00E5FF)
                    captured -> Color(0xFF00E676)
                    isNext -> Color(0xFFFFD54F)
                    else -> Color.White.copy(alpha = 0.25f)
                }
                val strokeW = when {
                    isCurrent -> 13f
                    isNext -> 11f
                    else -> 9.5f
                }
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = sweep - 6f,
                    useCenter = false,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2, radius * 2),
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )

                if (isCurrent) {
                    val midRad = Math.toRadians((startAngle + (sweep - 6f) * 0.5f).toDouble())
                    val dotX = center.x + (radius * cos(midRad)).toFloat()
                    val dotY = center.y + (radius * sin(midRad)).toFloat()
                    drawCircle(color = Color.White, radius = 6f, center = Offset(dotX, dotY))
                }
            }
        }
        Surface(
            color = Color.Black.copy(alpha = 0.72f),
            shape = CircleShape
        ) {
            Text(
                text = "$ringCaptured/$ringTotal",
                color = if (ringCaptured >= ringTotal) Color(0xFF69F0AE) else Color.White,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

/**
 * Live vertical elevation inclinometer gauge (0°..75°):
 * highlights the active phase's green target height zone and slides a live degree bubble
 * so the user immediately sees how high or low to hold the tablet.
 */
@Composable
private fun ElevationAngleGauge(
    elevationDeg: Float,
    targetRing: Int,
    modifier: Modifier = Modifier
) {
    val clampedDeg = elevationDeg.coerceIn(0f, 75f)
    val (minDeg, maxDeg) = CoverageDome.ringRangeDeg(targetRing)
    val inZone = elevationDeg >= (minDeg - 2) && elevationDeg <= (maxDeg + 2)
    val labelHigh = stringResource(R.string.ar_gauge_high)
    val labelMid = stringResource(R.string.ar_gauge_mid)
    val labelLow = stringResource(R.string.ar_gauge_low)

    Surface(
        modifier = modifier,
        color = Color(0xCC0A1220),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (inZone) Color(0xFF00E676) else Color.White.copy(alpha = 0.25f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = labelHigh,
                color = if (targetRing == 2) Color(0xFF69F0AE) else Color.White.copy(alpha = 0.55f),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (targetRing == 2) FontWeight.Bold else FontWeight.Normal
            )
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .height(176.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val trackX = size.width * 0.5f
                    val trackW = 12f
                    val topPad = 10f
                    val botPad = 10f
                    val usableH = size.height - topPad - botPad
                    fun degToY(deg: Float): Float = topPad + (1f - (deg / 75f).coerceIn(0f, 1f)) * usableH

                    // Background track
                    drawLine(
                        color = Color.White.copy(alpha = 0.18f),
                        start = Offset(trackX, degToY(75f)),
                        end = Offset(trackX, degToY(0f)),
                        strokeWidth = trackW,
                        cap = StrokeCap.Round
                    )

                    // Zone dividers at 20° and 44°
                    for (div in listOf(20f, 44f)) {
                        val dy = degToY(div)
                        drawLine(
                            color = Color.White.copy(alpha = 0.45f),
                            start = Offset(trackX - 11f, dy),
                            end = Offset(trackX + 11f, dy),
                            strokeWidth = 2f
                        )
                    }

                    // Active target zone highlighted in bright emerald green
                    val yTop = degToY(maxDeg.toFloat())
                    val yBot = degToY(minDeg.toFloat())
                    drawLine(
                        color = Color(0xFF00E676).copy(alpha = 0.85f),
                        start = Offset(trackX, yTop),
                        end = Offset(trackX, yBot),
                        strokeWidth = trackW + 4f,
                        cap = StrokeCap.Round
                    )

                    // Live camera elevation marker
                    val curY = degToY(clampedDeg)
                    val dotColor = if (inZone) Color(0xFF00E676) else Color(0xFFFFB74D)
                    drawCircle(color = dotColor.copy(alpha = 0.35f), radius = 16f, center = Offset(trackX, curY))
                    drawCircle(color = dotColor, radius = 9f, center = Offset(trackX, curY))
                    drawCircle(color = Color.White, radius = 4f, center = Offset(trackX, curY))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = labelLow,
                color = if (targetRing == 0) Color(0xFF69F0AE) else Color.White.copy(alpha = 0.55f),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (targetRing == 0) FontWeight.Bold else FontWeight.Normal
            )
            Spacer(Modifier.height(6.dp))
            Surface(
                color = if (inZone) Color(0xFF00C853) else Color(0xFFE65100),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    text = "${elevationDeg.toInt().coerceIn(-20, 89)}°",
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            if (targetRing == 1) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = labelMid,
                    color = Color(0xFF69F0AE),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

private class ArCameraGlRenderer(
    private val session: Session,
    private val displayRotation: Int,
    private val getAutoCapture: () -> Boolean,
    private val consumeManualTrigger: () -> Boolean,
    private val consumeLockCenterTrigger: () -> Boolean,
    private val consumeRecenterTrigger: () -> Boolean,
    private val onTelemetry: (telemetry: ArUiTelemetry, writer: ScanDatasetWriter?) -> Unit,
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
    private var targetAnchor: Anchor? = null
    private var estimatedRadius = 0.25f
    private var basePlaneY = -0.15f
    private var hasDetectedPlane = false
    private var writer: ScanDatasetWriter? = null
    private var lastCaptureTimeMs = 0L
    private var lastUiDispatchMs = 0L
    private var lastReportedCount = -1
    private var lastReportedLocked = false
    private var lastReportedSector = -2
    private var captureTick = 0

    // Captured viewing rays (camera pos + forward dir) for live automatic center refinement
    private val capturedRays = ArrayList<Pair<FloatArray, FloatArray>>()

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)

    /**
     * Solves least-squares intersection of all captured camera optical axes so the locked
     * object center automatically snaps onto the real object as the user walks around it.
     */
    private fun solveCenterFromRays(rays: List<Pair<FloatArray, FloatArray>>): FloatArray? {
        if (rays.size < 3) return null
        val a = Array(3) { DoubleArray(3) }
        val b = DoubleArray(3)
        for ((o, d) in rays) {
            val dn = kotlin.math.sqrt((d[0] * d[0] + d[1] * d[1] + d[2] * d[2]).toDouble())
            if (dn < 1e-6) continue
            val dx = d[0] / dn; val dy = d[1] / dn; val dz = d[2] / dn
            val dv = doubleArrayOf(dx, dy, dz)
            for (r in 0 until 3) {
                for (c in 0 until 3) {
                    val p = (if (r == c) 1.0 else 0.0) - dv[r] * dv[c]
                    a[r][c] += p
                    b[r] += p * o[c]
                }
            }
        }
        // Gaussian elimination 3x3
        val m = Array(3) { r -> doubleArrayOf(a[r][0], a[r][1], a[r][2], b[r]) }
        for (i in 0 until 3) {
            var piv = i
            var best = kotlin.math.abs(m[i][i])
            for (r in i + 1 until 3) {
                if (kotlin.math.abs(m[r][i]) > best) {
                    best = kotlin.math.abs(m[r][i]); piv = r
                }
            }
            if (best < 1e-5) return null
            if (piv != i) { val tmp = m[i]; m[i] = m[piv]; m[piv] = tmp }
            for (r in i + 1 until 3) {
                val f = m[r][i] / m[i][i]
                for (c in i until 4) m[r][c] -= f * m[i][c]
            }
        }
        val sol = DoubleArray(3)
        for (i in 2 downTo 0) {
            var s = m[i][3]
            for (c in i + 1 until 3) s -= m[i][c] * sol[c]
            sol[i] = s / m[i][i]
        }
        return floatArrayOf(sol[0].toFloat(), sol[1].toFloat(), sol[2].toFloat())
    }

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
            onTelemetry(
                ArUiTelemetry(
                    trackingReady = false,
                    hasTargetLocked = objectCenter != null,
                    hasDetectedPlane = hasDetectedPlane,
                    basePlaneY = basePlaneY,
                    frameCount = writer?.frameCount ?: 0,
                    sectorStates = dome.sectorStates()
                ),
                writer
            )
            return
        }

        // Pre-lock live hit test — STRICTLY clamped to [0.22m .. 1.35m] so it NEVER locks onto distant walls/floors!
        var surfaceHitLevel = 0
        var preLockDistCm = 0
        var planeHit: HitResult? = null
        var pointHit: HitResult? = null
        if (objectCenter == null) {
            val hits = frame.hitTest(viewWidth * 0.5f, viewHeight * 0.5f)
            val nearHits = hits.filter { it.distance in 0.22f..1.35f }
            planeHit = nearHits.firstOrNull {
                val tr = it.trackable
                tr is Plane && tr.trackingState == TrackingState.TRACKING && tr.isPoseInPolygon(it.hitPose)
            } ?: nearHits.firstOrNull { it.trackable is Plane }
            pointHit = nearHits.firstOrNull { it.trackable is DepthPoint || it.trackable is Point }
            val bestHit = pointHit ?: planeHit
            if (bestHit != null) {
                preLockDistCm = (bestHit.distance * 100f).toInt()
            }
            surfaceHitLevel = when {
                planeHit != null -> 2
                pointHit != null -> 1
                else -> 0
            }
        }

        // Keep objectCenter glued to ARCore's live Anchor pose so SLAM loop-closures NEVER drift/detach it!
        val curAnchor = targetAnchor
        if (curAnchor != null && curAnchor.trackingState == TrackingState.TRACKING) {
            val ap = curAnchor.pose.translation
            val prevCenter = objectCenter
            if (prevCenter != null) {
                basePlaneY += (ap[1] - prevCenter[1])
            }
            val synced = floatArrayOf(ap[0], ap[1], ap[2])
            objectCenter = synced
            writer?.syncAnchorCenter(synced, basePlaneY)
        }

        // Helper to compute object center from current reticle aim (pushing front-face hit inward into object center!)
        fun computeAimedCenter(): Pair<FloatArray, Boolean> {
            val hits = frame.hitTest(viewWidth * 0.5f, viewHeight * 0.5f)
            val nearHits = hits.filter { it.distance in 0.22f..1.35f }
            val plHit = nearHits.firstOrNull {
                val tr = it.trackable
                tr is Plane && tr.trackingState == TrackingState.TRACKING && tr.isPoseInPolygon(it.hitPose)
            } ?: nearHits.firstOrNull { it.trackable is Plane }
            val ptHit = nearHits.firstOrNull { it.trackable is DepthPoint || it.trackable is Point }

            val pos = cam.pose.translation
            val fwd = cam.pose.zAxis // ARCore camera looks along -zAxis
            return if (ptHit != null && ptHit.distance in 0.22f..1.20f) {
                val p = ptHit.hitPose
                // Push front-surface hit slightly inward along sightline so focus sits INSIDE object center!
                val inward = (ptHit.distance * 0.20f).coerceIn(0.06f, 0.14f)
                val cx = p.tx() - fwd[0] * inward
                val cy = p.ty() - fwd[1] * inward
                val cz = p.tz() - fwd[2] * inward
                estimatedRadius = ((ptHit.distance + inward) * 0.44f).coerceIn(0.14f, 0.45f)
                basePlaneY = plHit?.hitPose?.ty() ?: (cy - estimatedRadius)
                hasDetectedPlane = (plHit != null && plHit.hitPose.ty() < cy - 0.04f)
                floatArrayOf(cx, cy, cz) to true
            } else if (plHit != null) {
                val p = plHit.hitPose
                estimatedRadius = (plHit.distance * 0.44f).coerceIn(0.14f, 0.45f)
                basePlaneY = p.ty()
                hasDetectedPlane = true
                floatArrayOf(p.tx(), p.ty() + estimatedRadius * 0.55f, p.tz()) to true
            } else {
                val d = 0.60f
                estimatedRadius = 0.25f
                val cx = pos[0] - fwd[0] * d
                val cy = pos[1] - fwd[1] * d
                val cz = pos[2] - fwd[2] * d
                basePlaneY = cy - estimatedRadius
                hasDetectedPlane = false
                floatArrayOf(cx, cy, cz) to false
            }
        }

        fun attachAnchorAt(center: FloatArray) {
            runCatching { targetAnchor?.detach() }
            targetAnchor = runCatching {
                session.createAnchor(Pose.makeTranslation(center[0], center[1], center[2]))
            }.getOrNull()
        }

        // Lock object center when requested (anchored to ARCore SLAM world + inward object-center offset!)
        if (consumeLockCenterTrigger() && objectCenter == null) {
            val pos = cam.pose.translation
            val fwd = cam.pose.zAxis
            val (center, _) = computeAimedCenter()
            objectCenter = center
            attachAnchorAt(center)
            capturedRays.clear()
            capturedRays.add(pos.copyOf() to floatArrayOf(-fwd[0], -fwd[1], -fwd[2]))
            dome.reset()
            writer = ScanDatasetWriter(
                scanDir = scanDir,
                objectCenter = center,
                objectRadius = estimatedRadius,
                basePlaneY = basePlaneY,
                hasValidBasePlane = hasDetectedPlane,
                autoBounds = true,
                objectAnchor = targetAnchor
            )
        }

        // 1-tap mid-scan Recenter: re-anchors focus onto what the reticle is aiming at WITHOUT losing captured frames!
        if (consumeRecenterTrigger() && objectCenter != null) {
            val (newCenter, _) = computeAimedCenter()
            objectCenter = newCenter
            attachAnchorAt(newCenter)
            writer?.updateObjectBounds(newCenter, estimatedRadius, targetAnchor)
        }

        // Project locked 3D object center onto screen so user sees live framing target
        var targetScreenX = 0.5f
        var targetScreenY = 0.5f
        var targetInFront = false
        var targetRadiusFrac = 0.16f
        var guidance: GuidanceState? = null
        val lockedCenter = objectCenter
        if (lockedCenter != null) {
            guidance = dome.computeGuidance(cam.pose.translation, lockedCenter)
            cam.getViewMatrix(viewMatrix, 0)
            cam.getProjectionMatrix(projMatrix, 0, 0.05f, 10.0f)
            Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)
            val pt = floatArrayOf(lockedCenter[0], lockedCenter[1], lockedCenter[2], 1f)
            val clip = FloatArray(4)
            Matrix.multiplyMV(clip, 0, vpMatrix, 0, pt, 0)
            if (clip[3] > 0.05f) {
                val ndcX = clip[0] / clip[3]
                val ndcY = clip[1] / clip[3]
                targetScreenX = (ndcX + 1f) * 0.5f
                targetScreenY = (1f - ndcY) * 0.5f
                targetInFront = true
                val focalScale = kotlin.math.min(kotlin.math.abs(projMatrix[0]), kotlin.math.abs(projMatrix[5]))
                targetRadiusFrac = (estimatedRadius * focalScale / clip[3] * 0.5f).coerceIn(0.08f, 0.34f)
            }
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

            val curWriter = writer
            if (lockedCenter != null && curWriter != null) {
                val camPos = cam.pose.translation
                val zAxis = cam.pose.zAxis
                val camFwd = floatArrayOf(-zAxis[0], -zAxis[1], -zAxis[2])
                val toObjX = lockedCenter[0] - camPos[0]
                val toObjY = lockedCenter[1] - camPos[1]
                val toObjZ = lockedCenter[2] - camPos[2]
                val toObjDist = kotlin.math.sqrt(toObjX * toObjX + toObjY * toObjY + toObjZ * toObjZ).coerceAtLeast(1e-4f)
                val facingCos = (camFwd[0] * toObjX + camFwd[1] * toObjY + camFwd[2] * toObjZ) / toObjDist

                val sector = guidance?.currentSector ?: dome.getSectorForCamera(camPos, lockedCenter)
                val now = System.currentTimeMillis()
                val manual = consumeManualTrigger()
                // Generous facing check (within ~60 deg of object): never freezes smooth circular walking!
                val facingObject = facingCos > 0.45f
                val autoReady = getAutoCapture() &&
                    !dome.isComplete() &&
                    facingObject &&
                    sector >= 0 &&
                    !dome.isSectorCaptured(sector) &&
                    sharpness >= 55.0 &&
                    brightness >= 38.0 &&
                    (now - lastCaptureTimeMs > 450L)

                if (manual || autoReady) {
                    val frameAnchor = runCatching { session.createAnchor(cam.pose) }.getOrNull()
                    if (curWriter.saveFrame(camImage, null, cam.pose, cam.imageIntrinsics, frameAnchor = frameAnchor)) {
                        if (sector >= 0) dome.markSectorCaptured(sector)
                        lastCaptureTimeMs = now
                        captureTick++

                        // Gentle, strictly bounded center refinement (<= 8cm shift, only when aiming squarely at object)
                        // so the ARCore anchor stays glued to the object and NEVER jumps off onto background/stands!
                        if (capturedRays.size < 10 && facingCos > 0.94f) {
                            capturedRays.add(camPos.copyOf() to camFwd)
                            if (capturedRays.size >= 4) {
                                val f0 = capturedRays.first().second
                                val dotSpread = f0[0] * camFwd[0] + f0[1] * camFwd[1] + f0[2] * camFwd[2]
                                if (dotSpread < 0.88f) {
                                    val refined = solveCenterFromRays(capturedRays)
                                    if (refined != null) {
                                        val sdx = refined[0] - lockedCenter[0]
                                        val sdy = refined[1] - lockedCenter[1]
                                        val sdz = refined[2] - lockedCenter[2]
                                        val shift = kotlin.math.sqrt(sdx * sdx + sdy * sdy + sdz * sdz)
                                        val rdx = refined[0] - camPos[0]
                                        val rdy = refined[1] - camPos[1]
                                        val rdz = refined[2] - camPos[2]
                                        val rDist = kotlin.math.sqrt(rdx * rdx + rdy * rdy + rdz * rdz)
                                        if (shift < 0.18f && rDist in 0.25f..1.50f) {
                                            val alpha = 0.22f
                                            val blended = floatArrayOf(
                                                lockedCenter[0] + sdx * alpha,
                                                lockedCenter[1] + sdy * alpha,
                                                lockedCenter[2] + sdz * alpha
                                            )
                                            objectCenter = blended
                                            attachAnchorAt(blended)
                                            estimatedRadius = (rDist * 0.44f).coerceIn(0.14f, 0.50f)
                                            curWriter.updateObjectBounds(blended, estimatedRadius, targetAnchor)
                                        }
                                    }
                                }
                            }
                        }

                        guidance = dome.computeGuidance(camPos, objectCenter ?: lockedCenter)
                    }
                }
            }
            camImage.close()
        }

        val curCount = writer?.frameCount ?: 0
        val curLocked = objectCenter != null
        val curSector = guidance?.currentSector ?: -1
        val nowMs = System.currentTimeMillis()
        if (curCount != lastReportedCount ||
            curLocked != lastReportedLocked ||
            curSector != lastReportedSector ||
            (nowMs - lastUiDispatchMs) > 90L
        ) {
            lastReportedCount = curCount
            lastReportedLocked = curLocked
            lastReportedSector = curSector
            lastUiDispatchMs = nowMs
            onTelemetry(
                ArUiTelemetry(
                    sharpness = sharpness,
                    brightness = brightness,
                    trackingReady = true,
                    hasTargetLocked = curLocked,
                    surfaceHitLevel = surfaceHitLevel,
                    preLockDistCm = preLockDistCm,
                    hasDetectedPlane = hasDetectedPlane,
                    basePlaneY = basePlaneY,
                    frameCount = curCount,
                    sectorStates = dome.sectorStates(),
                    guidance = guidance,
                    targetScreenX = targetScreenX,
                    targetScreenY = targetScreenY,
                    targetInFront = targetInFront,
                    targetRadiusFrac = targetRadiusFrac,
                    justCapturedTick = captureTick
                ),
                writer
            )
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
