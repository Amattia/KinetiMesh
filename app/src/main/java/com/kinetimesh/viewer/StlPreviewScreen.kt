package com.kinetimesh.viewer

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Share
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
import com.kinetimesh.data.ScanModel
import com.kinetimesh.ui.Scan3DColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun StlPreviewScreen(
    scan: ScanModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var wireframe by remember { mutableStateOf(false) }
    var surfaceViewRef by remember { mutableStateOf<StlSurfaceView?>(null) }

    val stlFile = scan.stlPath?.let { File(it) }
    var loadedMesh by remember(stlFile) { mutableStateOf<StlMeshData?>(null) }
    var isLoading by remember(stlFile) { mutableStateOf(stlFile != null && stlFile.exists()) }

    LaunchedEffect(stlFile) {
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
            isLoading -> {
                CircularProgressIndicator(
                    color = Scan3DColors.CyanPrimary,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            loadedMesh != null -> {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        StlSurfaceView(ctx, loadedMesh) { wireframe }.also { surfaceViewRef = it }
                    }
                )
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

            FilledTonalIconButton(
                onClick = {
                    wireframe = !wireframe
                    surfaceViewRef?.requestRender()
                }
            ) {
                Icon(Icons.Default.GridOn, contentDescription = stringResource(R.string.stl_wireframe_cd))
            }
        }

        // Bottom Print Specs & Share Sheet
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
                    text = scan.name,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        R.string.stl_dims,
                        scan.sizeXmm, scan.sizeYmm, scan.sizeZmm, scan.triangleCount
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
                                    if (scan.isWatertight) R.string.stl_watertight_ok else R.string.stl_watertight_warn
                                )
                            )
                        }
                    )
                }
                Spacer(Modifier.height(12.dp))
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
                    modifier = Modifier.fillMaxWidth(),
                    enabled = stlFile != null && stlFile.exists()
                ) {
                    Icon(Icons.Default.Share, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.stl_export_btn))
                }
            }
        }
    }
}
