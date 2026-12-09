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

    var telemetry by remember { mutableStateOf(ArUiTelemetry()) }
    var autoCapture by remember { mutableStateOf(true) }
    var objectRadiusM by remember { mutableFloatStateOf(0.22f) }
    var qualityMode by remember { mutableIntStateOf(1) } // 0=Fast, 1=High, 2=Ultra
    var showGuideDialog by remember { mutableStateOf(false) }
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
                    depthMode = if (isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                        Config.DepthMode.AUTOMATIC
                    } else if (isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)) {
                        Config.DepthMode.RAW_DEPTH_ONLY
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
                            session = arSession,
                            displayRotation = displayRotation,
                            getObjectRadius = { objectRadiusM },
                            getAutoCapture = { autoCapture },
                            consumeManualTrigger = { manualCaptureRequested.getAndSet(false) },
                            consumeLockCenterTrigger = { lockCenterRequested.getAndSet(false) },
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

            // Right: Sharpness pill + Quick Guide (?) button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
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
                CoverageRingIndicator(
                    sectorStates = telemetry.sectorStates,
                    currentSector = guidance?.currentSector ?: -1,
                    nextTargetSector = guidance?.nextTargetSector ?: -1,
                    capturedSectors = guidance?.capturedSectors ?: 0,
                    totalSectors = dome.totalSectors
                )
                Spacer(Modifier.height(6.dp))

                // Explicit 3-level progress strip: Low (In basso) • Center (Al centro) • Top (Dall'alto)
                if (guidance != null) {
                    val counts = guidance.ringCapturedCounts
                    val levelSpecs = listOf(
                        Triple(0, stringResource(R.string.ar_ring_low), counts.getOrElse(0) { 0 }),
                        Triple(1, stringResource(R.string.ar_ring_mid), counts.getOrElse(1) { 0 }),
                        Triple(2, stringResource(R.string.ar_ring_high), counts.getOrElse(2) { 0 })
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        levelSpecs.forEach { (ringIdx, label, count) ->
                            val isCurrent = guidance.currentRing == ringIdx
                            val isDone = count >= dome.azimuthBins
                            val isTarget = guidance.targetRing == ringIdx &&
                                (guidance.action == GuidanceAction.MOVE_UP || guidance.action == GuidanceAction.MOVE_DOWN)
                            val borderColor = when {
                                isCurrent -> Color(0xFF00E5FF)
                                isTarget -> Color(0xFFFFD54F)
                                isDone -> Color(0xFF00E676)
                                else -> Color.White.copy(alpha = 0.20f)
                            }
                            val bgColor = when {
                                isDone -> Color(0xCC0D3B23)
                                isCurrent -> Color(0xCC0A2A3B)
                                else -> Color(0xAA0E1624)
                            }
                            Surface(
                                color = bgColor,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(if (isCurrent || isTarget) 1.5.dp else 1.dp, borderColor)
                            ) {
                                Text(
                                    text = if (isDone) "$label ✓" else "$label $count/12",
                                    color = if (isDone) Color(0xFF69F0AE) else Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isCurrent || isTarget) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                // Explicit directional + height guidance pill
                if (guidance != null) {
                    Spacer(Modifier.height(8.dp))
                    val offCenter = !telemetry.targetInFront ||
                        hypot(telemetry.targetScreenX - 0.5f, telemetry.targetScreenY - 0.5f) > 0.28f
                    val ringName = when (guidance.currentRing) {
                        0 -> stringResource(R.string.ar_ring_low)
                        1 -> stringResource(R.string.ar_ring_mid)
                        else -> stringResource(R.string.ar_ring_high)
                    }
                    val (guideBg, guideText) = when {
                        guidance.action == GuidanceAction.COMPLETE ->
                            Color(0xFF00C853) to stringResource(R.string.ar_guide_complete)
                        offCenter ->
                            Color(0xFFE65100) to stringResource(R.string.ar_recenter_hint)
                        guidance.action == GuidanceAction.TOO_CLOSE ->
                            Color(0xFFE65100) to stringResource(R.string.ar_guide_back)
                        guidance.action == GuidanceAction.MOVE_UP && guidance.targetRing == 2 ->
                            Color(0xFF0277BD) to stringResource(R.string.ar_guide_to_high)
                        guidance.action == GuidanceAction.MOVE_UP ->
                            Color(0xFF0277BD) to stringResource(R.string.ar_guide_to_mid_up)
                        guidance.action == GuidanceAction.MOVE_DOWN && guidance.targetRing == 0 ->
                            Color(0xFF0277BD) to stringResource(R.string.ar_guide_to_low)
                        guidance.action == GuidanceAction.MOVE_DOWN ->
                            Color(0xFF0277BD) to stringResource(R.string.ar_guide_to_mid_down)
                        guidance.action == GuidanceAction.MOVE_LEFT ->
                            Color(0xCC0E1624) to stringResource(R.string.ar_guide_left, ringName, guidance.currentRingCaptured)
                        else ->
                            Color(0xCC0E1624) to stringResource(R.string.ar_guide_right, ringName, guidance.currentRingCaptured)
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

                // Object size slider
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.ar_radius_cm, (objectRadiusM * 200).toInt()),
                        color = Color(0xFFB0BEC5),
                        style = MaterialTheme.typography.labelMedium
                    )
                    Spacer(Modifier.width(12.dp))
                    Slider(
                        value = objectRadiusM,
                        onValueChange = { objectRadiusM = it },
                        valueRange = 0.08f..0.45f,
                        enabled = !telemetry.hasTargetLocked,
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
 * Top-down 36-sector spherical coverage dome:
 * - Outer ring  = Low angle (ring 0, side view)
 * - Middle ring = Mid angle (ring 1, ~30° elevation)
 * - Inner ring  = High angle (ring 2, top-down view)
 * Highlights captured sectors (green), current camera position (cyan + white dot),
 * and next recommended sector (amber).
 */
@Composable
private fun CoverageRingIndicator(
    sectorStates: BooleanArray,
    currentSector: Int,
    nextTargetSector: Int,
    capturedSectors: Int,
    totalSectors: Int
) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(120.dp)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val sweep = 360f / 12f
            // Subtle dark backdrop so sectors stay crisp over bright backgrounds
            drawCircle(
                color = Color.Black.copy(alpha = 0.50f),
                radius = size.minDimension * 0.49f
            )

            // Intuitive top-down mapping: ring 0 (low) = outer, ring 1 (mid) = middle, ring 2 (high) = inner
            val ringRadii = floatArrayOf(
                size.minDimension * 0.44f, // ring 0 (low) -> outer
                size.minDimension * 0.34f, // ring 1 (mid) -> middle
                size.minDimension * 0.24f  // ring 2 (high) -> inner
            )

            for (ring in 0 until 3) {
                val radius = ringRadii[ring]
                for (az in 0 until 12) {
                    val idx = ring * 12 + az
                    val captured = idx < sectorStates.size && sectorStates[idx]
                    val isCurrent = (idx == currentSector)
                    val isNext = (idx == nextTargetSector)
                    val startAngle = az * sweep - 90f

                    val color = when {
                        isCurrent -> Color(0xFF00E5FF)
                        captured -> Color(0xFF00E676)
                        isNext -> Color(0xFFFFD54F)
                        else -> Color.White.copy(alpha = 0.24f)
                    }
                    val strokeW = when {
                        isCurrent -> 10f
                        isNext -> 8.5f
                        else -> 7f
                    }
                    drawArc(
                        color = color,
                        startAngle = startAngle,
                        sweepAngle = sweep - 5f,
                        useCenter = false,
                        topLeft = Offset(center.x - radius, center.y - radius),
                        size = Size(radius * 2, radius * 2),
                        style = Stroke(width = strokeW, cap = StrokeCap.Round)
                    )

                    if (isCurrent) {
                        val midRad = Math.toRadians((startAngle + (sweep - 5f) * 0.5f).toDouble())
                        val dotX = center.x + (radius * cos(midRad)).toFloat()
                        val dotY = center.y + (radius * sin(midRad)).toFloat()
                        drawCircle(color = Color.White, radius = 5.5f, center = Offset(dotX, dotY))
                    }
                }
            }
        }
        Surface(
            color = Color.Black.copy(alpha = 0.72f),
            shape = CircleShape
        ) {
            Text(
                text = "$capturedSectors/$totalSectors",
                color = if (capturedSectors >= 20) Color(0xFF69F0AE) else Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
            )
        }
    }
}

private class ArCameraGlRenderer(
    private val session: Session,
    private val displayRotation: Int,
    private val getObjectRadius: () -> Float,
    private val getAutoCapture: () -> Boolean,
    private val consumeManualTrigger: () -> Boolean,
    private val consumeLockCenterTrigger: () -> Boolean,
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
    private var lockedRadius = 0.20f
    private var basePlaneY = -0.15f
    private var hasDetectedPlane = false
    private var writer: ScanDatasetWriter? = null
    private var lastCaptureTimeMs = 0L
    private var lastUiDispatchMs = 0L
    private var lastReportedCount = -1
    private var lastReportedLocked = false
    private var lastReportedSector = -2
    private var captureTick = 0

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)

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

        // Pre-lock live hit test so the reticle turns green when a real plane is found
        var surfaceHitLevel = 0
        var planeHit: HitResult? = null
        var pointHit: HitResult? = null
        if (objectCenter == null) {
            val hits = frame.hitTest(viewWidth * 0.5f, viewHeight * 0.5f)
            planeHit = hits.firstOrNull {
                val tr = it.trackable
                tr is Plane && tr.trackingState == TrackingState.TRACKING && tr.isPoseInPolygon(it.hitPose)
            } ?: hits.firstOrNull { it.trackable is Plane }
            pointHit = hits.firstOrNull { it.trackable is DepthPoint || it.trackable is Point }
            surfaceHitLevel = when {
                planeHit != null -> 2
                pointHit != null -> 1
                else -> 0
            }
        }

        // Lock object center when requested
        if (consumeLockCenterTrigger() && objectCenter == null) {
            val radius = getObjectRadius()
            lockedRadius = radius
            val center = if (planeHit != null) {
                val p = planeHit.hitPose
                basePlaneY = p.ty()
                hasDetectedPlane = true
                floatArrayOf(p.tx(), p.ty() + radius * 0.70f, p.tz())
            } else if (pointHit != null) {
                val p = pointHit.hitPose
                basePlaneY = p.ty() - radius
                hasDetectedPlane = false
                floatArrayOf(p.tx(), p.ty(), p.tz())
            } else {
                // Fallback: 55 cm in front of camera, with base plane safely below the OBJECT (not camera)
                val fwd = cam.pose.zAxis
                val pos = cam.pose.translation
                val cx = pos[0] - fwd[0] * 0.55f
                val cy = pos[1] - fwd[1] * 0.55f
                val cz = pos[2] - fwd[2] * 0.55f
                basePlaneY = cy - radius
                hasDetectedPlane = false
                floatArrayOf(cx, cy, cz)
            }
            objectCenter = center
            dome.reset()
            writer = ScanDatasetWriter(
                scanDir = scanDir,
                objectCenter = center,
                objectRadius = radius,
                basePlaneY = basePlaneY,
                hasValidBasePlane = hasDetectedPlane
            )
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
                targetRadiusFrac = (lockedRadius * focalScale / clip[3] * 0.5f).coerceIn(0.08f, 0.34f)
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
                val sector = guidance?.currentSector ?: dome.getSectorForCamera(cam.pose.translation, lockedCenter)
                val now = System.currentTimeMillis()
                val manual = consumeManualTrigger()
                val centeredEnough = targetInFront &&
                    hypot(targetScreenX - 0.5f, targetScreenY - 0.5f) < 0.38f
                val autoReady = getAutoCapture() &&
                    !dome.isComplete() &&
                    centeredEnough &&
                    sector >= 0 &&
                    !dome.isSectorCaptured(sector) &&
                    sharpness >= 55.0 &&
                    (now - lastCaptureTimeMs > 450L)

                if (manual || autoReady) {
                    val depthImg = runCatching { frame.acquireDepthImage16Bits() }.getOrNull()
                        ?: runCatching { frame.acquireRawDepthImage16Bits() }.getOrNull()
                    if (curWriter.saveFrame(camImage, depthImg, cam.pose, cam.imageIntrinsics)) {
                        if (sector >= 0) dome.markSectorCaptured(sector)
                        lastCaptureTimeMs = now
                        captureTick++
                        guidance = dome.computeGuidance(cam.pose.translation, lockedCenter)
                    }
                    depthImg?.close()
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
