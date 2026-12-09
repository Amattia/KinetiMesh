package com.kinetimesh.viewer

import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.kinetimesh.R
import com.kinetimesh.data.ReconstructionReport
import com.kinetimesh.data.ScanModel
import com.kinetimesh.data.ScanRepository
import com.kinetimesh.nativebridge.NativeScanner
import com.kinetimesh.ui.Scan3DColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private data class PrinterProfile(
    val name: String,
    val volumeMm: FloatArray?
)

@Composable
fun StlPreviewScreen(
    scan: ScanModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var wireframe by remember { mutableStateOf(false) }
    var showEditPanel by remember { mutableStateOf(false) }
    var caliperActive by remember { mutableStateOf(false) }
    var caliperDistMm by remember { mutableStateOf<Float?>(null) }
    var caliperPointCount by remember { mutableIntStateOf(0) }
    var isEditing by remember { mutableStateOf(false) }
    var surfaceViewRef by remember { mutableStateOf<StlSurfaceView?>(null) }

    val prefs = remember { context.getSharedPreferences("kinetimesh_prefs", Context.MODE_PRIVATE) }
    var customW by remember { mutableFloatStateOf(prefs.getFloat("custom_printer_w", 200f)) }
    var customD by remember { mutableFloatStateOf(prefs.getFloat("custom_printer_d", 200f)) }
    var customH by remember { mutableFloatStateOf(prefs.getFloat("custom_printer_h", 200f)) }
    var showCustomPrinterDialog by remember { mutableStateOf(false) }

    val profiles = remember(customW, customD, customH) {
        listOf(
            PrinterProfile("Off", null),
            PrinterProfile("Bambu A1/P1S (256³)", floatArrayOf(256f, 256f, 256f)),
            PrinterProfile("Prusa MK4 (250×210×220)", floatArrayOf(250f, 210f, 220f)),
            PrinterProfile("Ender 3 (220×220×250)", floatArrayOf(220f, 220f, 250f)),
            PrinterProfile(
                "Custom (${customW.toInt()}×${customD.toInt()}×${customH.toInt()})",
                floatArrayOf(customW, customD, customH)
            )
        )
    }
    var selectedProfileIdx by remember { mutableIntStateOf(0) }

    var currentScan by remember(scan) { mutableStateOf(scan) }
    val stlFile = currentScan.stlPath?.let { File(it) }
    val origBackupFile = stlFile?.parentFile?.let { File(it, "model_orig.stl") }
    var hasOrigBackup by remember(stlFile) { mutableStateOf(origBackupFile?.exists() == true) }
    var loadedMesh by remember(stlFile) { mutableStateOf<StlMeshData?>(null) }
    var isLoading by remember(stlFile) { mutableStateOf(stlFile != null && stlFile.exists()) }
    var reloadKey by remember { mutableIntStateOf(0) }

    var scaleSlider by remember { mutableFloatStateOf(1.0f) }
    var trimBottomMm by remember { mutableFloatStateOf(0.0f) }
    var decimateCellMm by remember { mutableFloatStateOf(0.0f) }
    var hollowWallMm by remember { mutableFloatStateOf(2.5f) }

    LaunchedEffect(stlFile, reloadKey) {
        if (stlFile != null && stlFile.exists()) {
            isLoading = true
            loadedMesh = withContext(Dispatchers.IO) {
                StlMeshData.loadBinaryStl(stlFile)
            }
            isLoading = false
        } else {
            isLoading = false
        }
    }

    if (showCustomPrinterDialog) {
        var wTxt by remember { mutableStateOf(customW.toInt().toString()) }
        var dTxt by remember { mutableStateOf(customD.toInt().toString()) }
        var hTxt by remember { mutableStateOf(customH.toInt().toString()) }
        AlertDialog(
            onDismissRequest = { showCustomPrinterDialog = false },
            title = { Text(stringResource(R.string.custom_printer_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = wTxt,
                        onValueChange = { wTxt = it },
                        label = { Text("X (mm)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = dTxt,
                        onValueChange = { dTxt = it },
                        label = { Text("Y (mm)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = hTxt,
                        onValueChange = { hTxt = it },
                        label = { Text("Z (mm)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val nw = wTxt.toFloatOrNull()?.coerceIn(50f, 1000f) ?: customW
                        val nd = dTxt.toFloatOrNull()?.coerceIn(50f, 1000f) ?: customD
                        val nh = hTxt.toFloatOrNull()?.coerceIn(50f, 1000f) ?: customH
                        customW = nw; customD = nd; customH = nh
                        prefs.edit()
                            .putFloat("custom_printer_w", nw)
                            .putFloat("custom_printer_d", nd)
                            .putFloat("custom_printer_h", nh)
                            .apply()
                        selectedProfileIdx = profiles.lastIndex
                        surfaceViewRef?.requestRender()
                        showCustomPrinterDialog = false
                    }
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = { showCustomPrinterDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    Box(modifier = Modifier.fillMaxSize().background(Scan3DColors.BgDeep)) {
        when {
            isLoading || isEditing -> {
                CircularProgressIndicator(
                    color = Scan3DColors.CyanPrimary,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            loadedMesh != null -> {
                key(reloadKey) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            StlSurfaceView(
                                context = ctx,
                                mesh = loadedMesh,
                                isWireframe = { wireframe },
                                getPrinterVolumeMm = { profiles[selectedProfileIdx].volumeMm },
                                isCaliperActive = { caliperActive },
                                onCaliperDistanceMm = { d, cnt ->
                                    caliperDistMm = d
                                    caliperPointCount = cnt
                                }
                            ).also { surfaceViewRef = it }
                        }
                    )
                }
            }
            else -> {
                Text(
                    stringResource(R.string.stl_not_found),
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }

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
            FilledIconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }

            if (caliperActive) {
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text(
                        text = when {
                            caliperDistMm != null -> stringResource(R.string.caliper_dist, caliperDistMm!!)
                            caliperPointCount == 1 -> stringResource(R.string.caliper_pick_2)
                            else -> stringResource(R.string.caliper_pick_1)
                        },
                        color = Color(0xFFFFD54F),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalIconButton(
                    onClick = {
                        caliperActive = !caliperActive
                        if (!caliperActive) surfaceViewRef?.clearCaliperPoints()
                    }
                ) {
                    Icon(
                        Icons.Default.Straighten,
                        contentDescription = stringResource(R.string.caliper_cd),
                        tint = if (caliperActive) Color(0xFFFFD54F) else Color.White
                    )
                }
                FilledTonalIconButton(onClick = { showEditPanel = !showEditPanel }) {
                    Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.stl_edit_cd))
                }
                FilledTonalIconButton(
                    onClick = {
                        wireframe = !wireframe
                        surfaceViewRef?.requestRender()
                    }
                ) {
                    Icon(Icons.Default.GridOn, contentDescription = stringResource(R.string.stl_wireframe_cd))
                }
            }
        }

        // Bottom Print Specs, Printer Volume, Pre-Print Editor & Export Sheet
        Surface(
            modifier = Modifier
                .widthIn(max = 540.dp)
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(12.dp),
            color = Color(0xFF111C2D).copy(alpha = 0.95f),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = currentScan.name,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(
                        R.string.stl_dims,
                        currentScan.sizeXmm, currentScan.sizeYmm, currentScan.sizeZmm, currentScan.triangleCount
                    ),
                    color = Color(0xFFB0BEC5),
                    style = MaterialTheme.typography.bodySmall
                )

                val vol = profiles[selectedProfileIdx].volumeMm
                val fitsVolume = vol == null || (
                    currentScan.sizeXmm <= vol[0] &&
                        currentScan.sizeYmm <= vol[1] &&
                        currentScan.sizeZmm <= vol[2]
                    )

                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                stringResource(
                                    if (currentScan.isWatertight) R.string.stl_watertight_ok else R.string.stl_watertight_warn
                                )
                            )
                        }
                    )
                    if (vol != null) {
                        AssistChip(
                            onClick = {},
                            label = {
                                Text(
                                    stringResource(if (fitsVolume) R.string.printer_fits_ok else R.string.printer_fits_warn),
                                    color = if (fitsVolume) Scan3DColors.EmeraldOk else Color(0xFFFF5252)
                                )
                            }
                        )
                    }
                }

                // Printer Profile Selector
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    profiles.forEachIndexed { idx, prof ->
                        FilterChip(
                            selected = selectedProfileIdx == idx,
                            onClick = {
                                if (idx == profiles.lastIndex && selectedProfileIdx == idx) {
                                    showCustomPrinterDialog = true
                                } else {
                                    selectedProfileIdx = idx
                                    surfaceViewRef?.requestRender()
                                    if (idx == profiles.lastIndex) showCustomPrinterDialog = true
                                }
                            },
                            label = { Text(prof.name, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }

                AnimatedVisibility(visible = showEditPanel) {
                    Column(modifier = Modifier.padding(top = 8.dp)) {
                        HorizontalDivider(color = Scan3DColors.BorderSubtle)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.stl_scale, scaleSlider),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(value = scaleSlider, onValueChange = { scaleSlider = it }, valueRange = 0.5f..2.0f)
                        Text(
                            stringResource(R.string.stl_trim, trimBottomMm),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(value = trimBottomMm, onValueChange = { trimBottomMm = it }, valueRange = 0f..15f)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(stringResource(R.string.stl_decimate), color = Color(0xFFB0BEC5), style = MaterialTheme.typography.labelMedium)
                            listOf(
                                0f to stringResource(R.string.stl_decimate_off),
                                1.5f to "1.5mm",
                                3.0f to "3mm"
                            ).forEach { (cell, lbl) ->
                                FilterChip(
                                    selected = decimateCellMm == cell,
                                    onClick = { decimateCellMm = cell },
                                    label = { Text(lbl) }
                                )
                            }
                        }
                        FilledTonalButton(
                            onClick = {
                                if (stlFile != null && stlFile.exists()) {
                                    isEditing = true
                                    scope.launch {
                                        if (origBackupFile != null && !origBackupFile.exists()) {
                                            withContext(Dispatchers.IO) { stlFile.copyTo(origBackupFile, overwrite = false) }
                                            hasOrigBackup = true
                                        }
                                        val reportJson = withContext(Dispatchers.Default) {
                                            NativeScanner.nativeEditStl(
                                                stlFile.absolutePath,
                                                stlFile.absolutePath,
                                                scaleSlider,
                                                trimBottomMm,
                                                decimateCellMm
                                            )
                                        }
                                        val rep = ReconstructionReport.fromJson(reportJson)
                                        if (rep.success) {
                                            val parentDir = stlFile.parentFile
                                            if (parentDir != null) {
                                                ScanRepository(context.filesDir).saveScanInfo(
                                                    parentDir, currentScan.name, currentScan.frameCount, rep
                                                )
                                            }
                                            currentScan = currentScan.copy(
                                                sizeXmm = rep.sizeXmm,
                                                sizeYmm = rep.sizeYmm,
                                                sizeZmm = rep.sizeZmm,
                                                triangleCount = rep.triangleCount,
                                                isWatertight = rep.isWatertight,
                                                isManifold = rep.isManifold
                                            )
                                            scaleSlider = 1.0f; trimBottomMm = 0f; decimateCellMm = 0f
                                            reloadKey++
                                        }
                                        isEditing = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.stl_apply_edit))
                        }

                        Spacer(Modifier.height(6.dp))
                        // SLA Resin Hollowing
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.sla_wall_mm, hollowWallMm),
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium
                            )
                            Spacer(Modifier.width(8.dp))
                            Slider(
                                value = hollowWallMm,
                                onValueChange = { hollowWallMm = it },
                                valueRange = 1.5f..5.0f,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = {
                                    if (stlFile != null && stlFile.exists()) {
                                        isEditing = true
                                        scope.launch {
                                            if (origBackupFile != null && !origBackupFile.exists()) {
                                                withContext(Dispatchers.IO) { stlFile.copyTo(origBackupFile, overwrite = false) }
                                                hasOrigBackup = true
                                            }
                                            val reportJson = withContext(Dispatchers.Default) {
                                                NativeScanner.nativeHollowStl(
                                                    stlFile.absolutePath,
                                                    stlFile.absolutePath,
                                                    hollowWallMm
                                                )
                                            }
                                            val rep = ReconstructionReport.fromJson(reportJson)
                                            if (rep.success) {
                                                val parentDir = stlFile.parentFile
                                                if (parentDir != null) {
                                                    ScanRepository(context.filesDir).saveScanInfo(
                                                        parentDir, currentScan.name, currentScan.frameCount, rep
                                                    )
                                                }
                                                currentScan = currentScan.copy(
                                                    sizeXmm = rep.sizeXmm,
                                                    sizeYmm = rep.sizeYmm,
                                                    sizeZmm = rep.sizeZmm,
                                                    triangleCount = rep.triangleCount,
                                                    isWatertight = rep.isWatertight,
                                                    isManifold = rep.isManifold
                                                )
                                                reloadKey++
                                            }
                                            isEditing = false
                                        }
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.sla_hollow_btn))
                            }
                        }

                        if (hasOrigBackup) {
                            Spacer(Modifier.height(6.dp))
                            TextButton(
                                onClick = {
                                    if (stlFile != null && origBackupFile != null && origBackupFile.exists()) {
                                        isEditing = true
                                        scope.launch {
                                            val reportJson = withContext(Dispatchers.Default) {
                                                origBackupFile.copyTo(stlFile, overwrite = true)
                                                NativeScanner.nativeEditStl(stlFile.absolutePath, stlFile.absolutePath, 1.0f, 0.0f, 0.0f)
                                            }
                                            val rep = ReconstructionReport.fromJson(reportJson)
                                            if (rep.success) {
                                                stlFile.parentFile?.let {
                                                    ScanRepository(context.filesDir).saveScanInfo(it, currentScan.name, currentScan.frameCount, rep)
                                                }
                                                currentScan = currentScan.copy(
                                                    sizeXmm = rep.sizeXmm,
                                                    sizeYmm = rep.sizeYmm,
                                                    sizeZmm = rep.sizeZmm,
                                                    triangleCount = rep.triangleCount,
                                                    isWatertight = rep.isWatertight,
                                                    isManifold = rep.isManifold
                                                )
                                                reloadKey++
                                            }
                                            isEditing = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.stl_restore_orig))
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (stlFile != null && stlFile.exists()) {
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    stlFile
                                )
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/sla"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(share, context.getString(R.string.stl_share_title))
                                )
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = stlFile != null && stlFile.exists()
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("STL")
                    }

                    FilledTonalButton(
                        onClick = {
                            if (stlFile != null && stlFile.exists()) {
                                scope.launch {
                                    val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
                                    val out3mf = File(exportDir, "${currentScan.id}.3mf")
                                    val ok = withContext(Dispatchers.IO) {
                                        ThreeMfExporter.exportStlTo3mf(stlFile, out3mf)
                                    }
                                    if (ok) {
                                        val uri = FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            out3mf
                                        )
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/vnd.ms-package.3dmanufacturing-3dmodel+xml"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(
                                            Intent.createChooser(share, context.getString(R.string.stl_share_3mf_title))
                                        )
                                    }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = stlFile != null && stlFile.exists()
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("3MF")
                    }

                    FilledTonalButton(
                        onClick = {
                            if (stlFile != null && stlFile.exists()) {
                                scope.launch {
                                    val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
                                    val outObj = File(exportDir, "${currentScan.id}.obj")
                                    val ok = withContext(Dispatchers.IO) {
                                        ObjExporter.exportStlToObj(stlFile, outObj)
                                    }
                                    if (ok) {
                                        val uri = FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            outObj
                                        )
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(
                                            Intent.createChooser(share, context.getString(R.string.stl_share_obj_title))
                                        )
                                    }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = stlFile != null && stlFile.exists()
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("OBJ")
                    }
                }
            }
        }
    }
}
