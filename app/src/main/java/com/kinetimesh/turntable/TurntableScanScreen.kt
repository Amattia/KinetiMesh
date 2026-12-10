package com.kinetimesh.turntable

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Print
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kinetimesh.R
import com.kinetimesh.ar.ScanDatasetWriter
import com.kinetimesh.nativebridge.NativeScanner
import com.kinetimesh.ui.TurntableSetupDiagram
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

private const val TURNTABLE_SECTORS = 24
private const val TURNTABLE_STEP_DEG = 360f / TURNTABLE_SECTORS // 15° per shot
private const val MIN_TURNTABLE_FRAMES = 12

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
@Composable
fun TurntableScanScreen(
    scanDir: File,
    onBack: () -> Unit,
    onFinishCapture: (frameCount: Int, basePlaneY: Float, qualityMode: Int) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    BackHandler(onBack = onBack)

    var capturedCount by remember { mutableIntStateOf(0) }
    var markersFound by remember { mutableIntStateOf(0) }
    var poseDetected by remember { mutableStateOf(false) }
    var currentAngleDeg by remember { mutableFloatStateOf(0f) }
    var cameraDistCm by remember { mutableIntStateOf(0) }
    var cameraElevDeg by remember { mutableIntStateOf(0) }
    var sharpnessScore by remember { mutableDoubleStateOf(0.0) }
    var brightnessScore by remember { mutableDoubleStateOf(128.0) }
    var aeLocked by remember { mutableStateOf(false) }
    var showGuideDialog by remember { mutableStateOf(false) }
    var cameraControlRef by remember { mutableStateOf<Camera2CameraControl?>(null) }
    var autoCapture by remember { mutableStateOf(true) }
    var qualityMode by remember { mutableIntStateOf(1) }
    var sectorStates by remember { mutableStateOf(BooleanArray(TURNTABLE_SECTORS)) }
    val manualCaptureRequested = remember { AtomicBoolean(false) }

    val sectors = remember { BooleanArray(TURNTABLE_SECTORS) }
    val bleController = remember { TurntableBleController(context) }
    val bleConnectedName by bleController.connectedName.collectAsState()
    val bleScanning by bleController.isScanning.collectAsState()

    val blePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            bleController.startScan()
        }
    }

    // Automatic mat-calibrated bounds: encloses the entire Ø144 mm x 135 mm inner object zone
    // above the A4 mat while ray-culling the R=90 mm printed black calibration markers!
    val writer = remember {
        ScanDatasetWriter(
            scanDir = scanDir,
            objectCenter = floatArrayOf(0f, 0.060f, 0f),
            objectRadius = 0.082f,
            basePlaneY = 0.002f // Turntable mat plane is at Y = 0
        )
    }
    val executor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            bleController.close()
            executor.shutdown()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    keepScreenOn = true
                }
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    val cameraProvider = cameraProviderFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }

                    val resSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1280, 720),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()

                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .build()

                    val calibratedIntr = java.util.concurrent.atomic.AtomicReference<FloatArray?>(null)
                    var fx = 0f; var fy = 0f; var cx = 0f; var cy = 0f
                    var usedCalibratedIntr = false
                    var lastCaptureMs = 0L
                    var directScratch: ByteBuffer? = null

                    analysis.setAnalyzer(executor) { imageProxy ->
                        val w = imageProxy.width
                        val h = imageProxy.height
                        val cal = calibratedIntr.get()
                        if (!usedCalibratedIntr && cal != null && cal.size >= 6 && cal[4] > 0f && cal[5] > 0f) {
                            // Camera2 crops the 4:3 active sensor array uniformly around center for 16:9 streams
                            val s = max(w.toFloat() / cal[4], h.toFloat() / cal[5])
                            fx = cal[0] * s
                            fy = cal[1] * s
                            cx = cal[2] * s - (cal[4] * s - w) * 0.5f
                            cy = cal[3] * s - (cal[5] * s - h) * 0.5f
                            usedCalibratedIntr = true
                        } else if (fx == 0f) {
                            val f = 0.86f * max(w, h)
                            fx = f; fy = f
                            cx = w * 0.5f; cy = h * 0.5f
                        }

                        val yPlane = imageProxy.planes[0]
                        val rawBuf = yPlane.buffer
                        val stride = yPlane.rowStride

                        val directBuf = if (rawBuf.isDirect && rawBuf.position() == 0) {
                            rawBuf
                        } else {
                            val dup = rawBuf.duplicate()
                            dup.rewind()
                            val cap = dup.remaining()
                            val scratch = directScratch?.takeIf { it.capacity() >= cap }
                                ?: ByteBuffer.allocateDirect(cap).also { directScratch = it }
                            scratch.clear()
                            scratch.put(dup)
                            scratch.flip()
                            scratch
                        }

                        val sharp = NativeScanner.nativeComputeSharpness(directBuf, w, h, stride)
                        val bright = NativeScanner.nativeComputeBrightness(directBuf, w, h, stride)
                        val poseData = NativeScanner.nativeEstimateTurntablePose(
                            lumaBuffer = directBuf,
                            width = w,
                            height = h,
                            rowStride = stride,
                            fx = fx,
                            fy = fy,
                            cx = cx,
                            cy = cy,
                            matRadiusMeters = TurntableMatGenerator.MAT_RADIUS_MM * 0.001f
                        )

                        val detected = poseData[0] > 0.5f
                        val found = poseData[1].toInt()
                        val angle = poseData[2]
                        val tx = poseData[12]
                        val ty = poseData[13]
                        val tz = poseData[14]
                        val distM = sqrt(tx * tx + ty * ty + tz * tz)
                        val distCm = (distM * 100f).toInt()
                        val elevDeg = (atan2(ty.toDouble(), hypot(tx.toDouble(), tz.toDouble())) * 180.0 / Math.PI).toInt()
                        val sectorIdx = ((angle / TURNTABLE_STEP_DEG).toInt()).coerceIn(0, TURNTABLE_SECTORS - 1)

                        val now = System.currentTimeMillis()
                        val manual = manualCaptureRequested.getAndSet(false)

                        val autoReady = autoCapture &&
                            detected &&
                            sharp >= 45.0 &&
                            bright >= 38.0 &&
                            distCm in 20..68 &&
                            elevDeg in 20..68 &&
                            !sectors[sectorIdx] &&
                            (now - lastCaptureMs > 320L)

                        if ((manual && detected) || autoReady) {
                            directBuf.rewind()
                            val bytes = ByteArray(directBuf.remaining())
                            directBuf.get(bytes)
                            val savedIdx = writer.frameCount
                            if (writer.saveTurntableFrame(bytes, w, h, stride, fx, fy, cx, cy, poseData)) {
                                if (imageProxy.planes.size >= 3) {
                                    val uP = imageProxy.planes[1]; val vP = imageProxy.planes[2]
                                    writer.saveCompactRgbFromPlanes(
                                        yPlane.buffer, stride, yPlane.pixelStride,
                                        uP.buffer, uP.rowStride, uP.pixelStride,
                                        vP.buffer, vP.rowStride, vP.pixelStride,
                                        w, h, savedIdx
                                    )
                                }
                                sectors[sectorIdx] = true
                                lastCaptureMs = now
                                bleController.sendStepCommand(15)
                            }
                        }

                        ContextCompat.getMainExecutor(ctx).execute {
                            sharpnessScore = sharp
                            brightnessScore = bright
                            poseDetected = detected
                            markersFound = found
                            currentAngleDeg = angle
                            cameraDistCm = if (detected) distCm else 0
                            cameraElevDeg = if (detected) elevDeg else 0
                            capturedCount = writer.frameCount
                            sectorStates = sectors.copyOf()
                        }

                        imageProxy.close()
                    }

                    runCatching {
                        cameraProvider.unbindAll()
                        val camera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                        cameraControlRef = Camera2CameraControl.from(camera.cameraControl)
                        val c2Info = Camera2CameraInfo.from(camera.cameraInfo)
                        val cal = c2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
                        val activeArray = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                        if (cal != null && cal.size >= 4 && cal[0] > 10f && activeArray != null && activeArray.width() > 0) {
                            calibratedIntr.set(
                                floatArrayOf(
                                    cal[0], cal[1], cal[2], cal[3],
                                    activeArray.width().toFloat(),
                                    activeArray.height().toFloat()
                                )
                            )
                        }
                    }
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            }
        )

        // Top Bar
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

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.68f),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(if (poseDetected) Color(0xFF4CAF50) else Color(0xFFFF5252), CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (poseDetected) {
                                stringResource(R.string.tt_mat_ok, currentAngleDeg.toInt())
                            } else {
                                stringResource(R.string.tt_markers, markersFound)
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                if (poseDetected && cameraDistCm > 0) {
                    val placementOk = cameraDistCm in 26..52 && cameraElevDeg in 26..54
                    Surface(
                        color = Color.Black.copy(alpha = 0.68f),
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(
                            1.dp,
                            if (placementOk) Color(0xFF00E676).copy(alpha = 0.65f) else Color(0xFFFFB74D)
                        )
                    ) {
                        Text(
                            text = stringResource(R.string.tt_pose_pill, cameraDistCm, cameraElevDeg),
                            color = if (placementOk) Color(0xFF69F0AE) else Color(0xFFFFB74D),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalIconButton(
                    onClick = {
                        aeLocked = !aeLocked
                        cameraControlRef?.setCaptureRequestOptions(
                            CaptureRequestOptions.Builder()
                                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                                .build()
                        )
                    }
                ) {
                    Icon(
                        imageVector = if (aeLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                        contentDescription = stringResource(R.string.tt_ae_lock_cd),
                        tint = if (aeLocked) Color(0xFF00E676) else Color.White
                    )
                }

                FilledTonalIconButton(
                    onClick = {
                        if (bleConnectedName != null) {
                            bleController.close()
                        } else if (bleScanning) {
                            bleController.stopScan()
                        } else {
                            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                            } else {
                                arrayOf(Manifest.permission.BLUETOOTH)
                            }
                            val missing = perms.filter {
                                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                            }
                            if (missing.isEmpty()) bleController.startScan()
                            else blePermLauncher.launch(missing.toTypedArray())
                        }
                    }
                ) {
                    Icon(
                        imageVector = if (bleConnectedName != null) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                        contentDescription = "BLE Turntable",
                        tint = if (bleConnectedName != null) Color(0xFF00E676) else if (bleScanning) Color(0xFF29D8FF) else Color.White
                    )
                }

                FilledTonalIconButton(
                    onClick = { TurntableMatGenerator.generateAndShareMatPdf(context) }
                ) {
                    Icon(Icons.Default.Print, contentDescription = stringResource(R.string.tt_print_mat))
                }

                FilledTonalIconButton(
                    onClick = { showGuideDialog = true }
                ) {
                    Icon(Icons.AutoMirrored.Filled.HelpOutline, contentDescription = stringResource(R.string.home_tutorial_cd))
                }
            }
        }

        // 24-sector (15° per step) Turntable Ring with live cyan angle cursor
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 68.dp)
        ) {
            val activeSector = if (poseDetected) {
                ((currentAngleDeg / TURNTABLE_STEP_DEG).toInt()).coerceIn(0, TURNTABLE_SECTORS - 1)
            } else -1
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(104.dp)) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val sweep = 360f / TURNTABLE_SECTORS.toFloat()
                    val radius = size.minDimension * 0.40f
                    for (i in 0 until TURNTABLE_SECTORS) {
                        val isCaptured = sectorStates[i]
                        val isCurrent = i == activeSector
                        drawArc(
                            color = when {
                                isCurrent && isCaptured -> Color(0xFF69F0AE)
                                isCurrent -> Color(0xFF29D8FF)
                                isCaptured -> Color(0xFF00E676)
                                else -> Color.White.copy(alpha = 0.25f)
                            },
                            startAngle = i * sweep - 90f,
                            sweepAngle = sweep - 3.5f,
                            useCenter = false,
                            topLeft = Offset(center.x - radius, center.y - radius),
                            size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
                            style = Stroke(width = if (isCurrent) 15f else 12f, cap = StrokeCap.Round)
                        )
                    }
                    if (poseDetected) {
                        val rad = Math.toRadians((currentAngleDeg - 90f).toDouble())
                        val dotPos = Offset(
                            center.x + (radius * cos(rad)).toFloat(),
                            center.y + (radius * sin(rad)).toFloat()
                        )
                        drawCircle(color = Color(0xFF29D8FF).copy(alpha = 0.35f), radius = 12f, center = dotPos)
                        drawCircle(color = Color.White, radius = 5f, center = dotPos)
                    }
                }
                Surface(color = Color.Black.copy(alpha = 0.72f), shape = CircleShape) {
                    Text(
                        text = "$capturedCount/$TURNTABLE_SECTORS",
                        color = if (capturedCount >= 16) Color(0xFF69F0AE) else Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        if (showGuideDialog) {
            AlertDialog(
                onDismissRequest = { showGuideDialog = false },
                title = {
                    Text(
                        stringResource(R.string.tut_tt_setup_title),
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column {
                        Text(
                            stringResource(R.string.tut_tt_setup_desc),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(10.dp))
                        TurntableSetupDiagram()
                    }
                },
                confirmButton = {
                    Button(onClick = { showGuideDialog = false }) {
                        Text(stringResource(R.string.ar_guide_got_it))
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showGuideDialog = false
                        TurntableMatGenerator.generateAndShareMatPdf(context)
                    }) {
                        Text(stringResource(R.string.tt_print_mat))
                    }
                }
            )
        }

        // Bottom Controls (automatic mat bounds — no manual object size slider needed!)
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
            val placementWarn = poseDetected && (cameraDistCm !in 24..58 || cameraElevDeg !in 23..60)
            val statusText = when {
                brightnessScore < 38.0 -> stringResource(R.string.light_too_dark)
                brightnessScore > 225.0 -> stringResource(R.string.light_too_bright)
                !poseDetected -> stringResource(R.string.tt_status_aim)
                cameraDistCm < 24 -> stringResource(R.string.tt_warn_too_close, cameraDistCm)
                cameraDistCm > 58 -> stringResource(R.string.tt_warn_too_far, cameraDistCm)
                cameraElevDeg < 23 -> stringResource(R.string.tt_warn_too_low, cameraElevDeg)
                cameraElevDeg > 60 -> stringResource(R.string.tt_warn_too_high, cameraElevDeg)
                capturedCount >= TURNTABLE_SECTORS -> stringResource(R.string.tt_status_done)
                capturedCount >= 16 -> stringResource(R.string.tt_status_ready, capturedCount)
                else -> stringResource(R.string.tt_status_ok, capturedCount, sharpnessScore.toInt())
            }
            val statusColor = when {
                brightnessScore < 38.0 || brightnessScore > 225.0 || placementWarn -> Color(0xFFFFB74D)
                capturedCount >= 16 && poseDetected -> Color(0xFF69F0AE)
                else -> Color.White
            }

            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = statusText,
                    color = statusColor,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(10.dp))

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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = autoCapture, onCheckedChange = { autoCapture = it })
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.auto_label), color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }

                    FilledIconButton(
                        onClick = { manualCaptureRequested.set(true) },
                        enabled = poseDetected,
                        modifier = Modifier.size(52.dp)
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = stringResource(R.string.capture_cd))
                    }

                    Button(
                        onClick = {
                            writer.finalizeMetadata()
                            onFinishCapture(capturedCount, 0.002f, qualityMode)
                        },
                        enabled = capturedCount >= MIN_TURNTABLE_FRAMES,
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
