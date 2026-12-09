package com.kinetimesh.viewer

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import java.util.Locale

@Composable
fun StlPreviewScreen(
    scan: ScanModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var wireframe by remember { mutableStateOf(false) }
    var showEditPanel by remember { mutableStateOf(false) }
    var isEditing by remember { mutableStateOf(false) }
    var surfaceViewRef by remember { mutableStateOf<StlSurfaceView?>(null) }

    var currentScan by remember(scan) { mutableStateOf(scan) }
    val stlFile = currentScan.stlPath?.let { File(it) }
    var loadedMesh by remember(stlFile) { mutableStateOf<StlMeshData?>(null) }
    var isLoading by remember(stlFile) { mutableStateOf(stlFile != null && stlFile.exists()) }
    var reloadKey by remember { mutableIntStateOf(0) }

    var scaleSlider by remember { mutableFloatStateOf(1.0f) }
    var trimBottomMm by remember { mutableFloatStateOf(0.0f) }
    var decimateCellMm by remember { mutableFloatStateOf(0.0f) }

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
                            StlSurfaceView(ctx, loadedMesh) { wireframe }.also { surfaceViewRef = it }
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

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

        // Bottom Print Specs, Pre-Print Editor & Export Sheet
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
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        R.string.stl_dims,
                        currentScan.sizeXmm, currentScan.sizeYmm, currentScan.sizeZmm, currentScan.triangleCount
                    ),
                    color = Color(0xFFB0BEC5),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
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
                }

                AnimatedVisibility(visible = showEditPanel) {
                    Column(modifier = Modifier.padding(top = 10.dp)) {
                        HorizontalDivider(color = Scan3DColors.BorderSubtle)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.stl_scale, scaleSlider),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = scaleSlider,
                            onValueChange = { scaleSlider = it },
                            valueRange = 0.5f..2.0f
                        )
                        Text(
                            stringResource(R.string.stl_trim, trimBottomMm),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = trimBottomMm,
                            onValueChange = { trimBottomMm = it },
                            valueRange = 0f..15f
                        )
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
                        Spacer(Modifier.height(6.dp))
                        FilledTonalButton(
                            onClick = {
                                if (stlFile != null && stlFile.exists()) {
                                    isEditing = true
                                    scope.launch {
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
                                            scaleSlider = 1.0f
                                            trimBottomMm = 0f
                                            decimateCellMm = 0f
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
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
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
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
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
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("3MF")
                    }
                }
            }
        }
    }
}
