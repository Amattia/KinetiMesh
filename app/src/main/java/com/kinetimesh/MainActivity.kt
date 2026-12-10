package com.kinetimesh

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.kinetimesh.ar.ArScanScreen
import com.kinetimesh.data.ReconstructionReport
import com.kinetimesh.data.ScanModel
import com.kinetimesh.data.ScanRepository
import com.kinetimesh.nativebridge.NativeScanner
import com.kinetimesh.service.ReconstructionService
import com.kinetimesh.turntable.TurntableMatGenerator
import com.kinetimesh.turntable.TurntableScanScreen
import com.kinetimesh.ui.OnboardingTutorialScreen
import com.kinetimesh.ui.Scan3DColors
import com.kinetimesh.ui.Scan3DTheme
import com.kinetimesh.ui.SplashScreen
import com.kinetimesh.viewer.StlPreviewScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed class ScreenRoute {
    data object Splash : ScreenRoute()
    data object Tutorial : ScreenRoute()
    data object Home : ScreenRoute()
    data class ScanningAr(val scanDir: File) : ScreenRoute()
    data class ScanningTurntable(val scanDir: File) : ScreenRoute()
    data object Processing : ScreenRoute()
    data class Preview(val scan: ScanModel) : ScreenRoute()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Prevent phone/tablet display from sleeping during hands-free Turntable scans or 3D processing
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            Scan3DTheme {
                Scanner3DApp(filesDir = filesDir)
            }
        }
    }
}

@Composable
private fun Scanner3DApp(filesDir: File) {
    val context = LocalContext.current
    val repo = remember { ScanRepository(filesDir) }
    var route by remember { mutableStateOf<ScreenRoute>(ScreenRoute.Splash) }
    var scans by remember { mutableStateOf(repo.listScans()) }
    var vulkanSupported by remember { mutableStateOf(false) }
    var startupPermRequested by remember { mutableStateOf(false) }
    var pendingTurntableMode by remember { mutableStateOf<Boolean?>(null) }

    fun missingStartupPermissions(): Array<String> {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        return needed.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val mode = pendingTurntableMode
        pendingTurntableMode = null
        if (mode != null && grants[Manifest.permission.CAMERA] == true) {
            val dir = repo.createNewScanDir()
            route = if (mode) ScreenRoute.ScanningTurntable(dir) else ScreenRoute.ScanningAr(dir)
        }
    }

    // Request permissions once right after Splash finishes on first launch
    LaunchedEffect(route) {
        if (route is ScreenRoute.Home && !startupPermRequested) {
            startupPermRequested = true
            val missing = missingStartupPermissions()
            if (missing.isNotEmpty()) {
                permissionLauncher.launch(missing)
            }
        }
    }

    fun startNewScan(turntable: Boolean) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            val dir = repo.createNewScanDir()
            route = if (turntable) ScreenRoute.ScanningTurntable(dir) else ScreenRoute.ScanningAr(dir)
        } else {
            pendingTurntableMode = turntable
            permissionLauncher.launch(missingStartupPermissions())
        }
    }

    fun launchReconstruction(
        scanDir: File,
        frameCount: Int,
        basePlaneY: Float,
        qualityMode: Int,
        clipBasePlane: Boolean = true
    ) {
        ReconstructionService.resetState()
        val intent = Intent(context, ReconstructionService::class.java).apply {
            putExtra(ReconstructionService.EXTRA_SCAN_DIR, scanDir.absolutePath)
            putExtra(ReconstructionService.EXTRA_SCAN_NAME, "Scansione ${scans.size + 1}")
            putExtra(ReconstructionService.EXTRA_QUALITY_MODE, qualityMode)
            putExtra(ReconstructionService.EXTRA_SCALE_MULTIPLIER, 1.0f)
            putExtra(ReconstructionService.EXTRA_CLIP_BASE, clipBasePlane)
            putExtra(ReconstructionService.EXTRA_BASE_PLANE_Y, basePlaneY)
            putExtra(ReconstructionService.EXTRA_FRAME_COUNT, frameCount)
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure {
            runCatching { context.startService(intent) }
        }
        route = ScreenRoute.Processing
    }

    val prefs = remember { context.getSharedPreferences("kinetimesh_prefs", Context.MODE_PRIVATE) }
    val appScope = rememberCoroutineScope()
    var showIcpDialog by remember { mutableStateOf(false) }
    var icpMerging by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ScanModel?>(null) }

    renameTarget?.let { target ->
        var text by remember(target.id) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.rename_title)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = text.isNotBlank(),
                    onClick = {
                        repo.renameScan(target.id, text)
                        scans = repo.listScans()
                        renameTarget = null
                    }
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showIcpDialog) {
        val validScans = scans.filter { it.stlPath != null }
        var idxA by remember { mutableIntStateOf(0) }
        var idxB by remember { mutableIntStateOf(if (validScans.size > 1) 1 else 0) }
        AlertDialog(
            onDismissRequest = { if (!icpMerging) showIcpDialog = false },
            title = { Text(stringResource(R.string.icp_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.icp_desc),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (validScans.size >= 2) {
                        Text(stringResource(R.string.icp_base_a, validScans[idxA].name), fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            validScans.forEachIndexed { i, _ ->
                                FilterChip(selected = idxA == i, onClick = { idxA = i }, label = { Text("${i + 1}") })
                            }
                        }
                        Text(stringResource(R.string.icp_align_b, validScans[idxB].name), fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            validScans.forEachIndexed { i, _ ->
                                FilterChip(selected = idxB == i, onClick = { idxB = i }, label = { Text("${i + 1}") })
                            }
                        }
                    }
                    if (icpMerging) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !icpMerging && validScans.size >= 2 && idxA != idxB,
                    onClick = {
                        val sA = validScans[idxA]
                        val sB = validScans[idxB]
                        icpMerging = true
                        appScope.launch {
                            val outDir = repo.createNewScanDir()
                            val outStl = File(outDir, "model.stl")
                            val json = withContext(Dispatchers.Default) {
                                NativeScanner.nativeMergeStlsIcp(sA.stlPath!!, sB.stlPath!!, outStl.absolutePath)
                            }
                            val rep = ReconstructionReport.fromJson(json)
                            if (rep.success) {
                                repo.saveScanInfo(outDir, "ICP ${sA.name} + ${sB.name}", sA.frameCount + sB.frameCount, rep)
                                scans = repo.listScans()
                                showIcpDialog = false
                                icpMerging = false
                                val created = scans.firstOrNull { it.stlPath == outStl.absolutePath }
                                if (created != null) route = ScreenRoute.Preview(created)
                            } else {
                                outDir.deleteRecursively()
                                icpMerging = false
                            }
                        }
                    }
                ) { Text(stringResource(R.string.icp_confirm)) }
            },
            dismissButton = {
                TextButton(enabled = !icpMerging, onClick = { showIcpDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    when (val r = route) {
        is ScreenRoute.Splash -> {
            SplashScreen(
                onInitialized = { vulkan ->
                    vulkanSupported = vulkan
                    val tutorialDone = prefs.getBoolean("tutorial_completed", false)
                    route = if (tutorialDone) ScreenRoute.Home else ScreenRoute.Tutorial
                }
            )
        }
        is ScreenRoute.Tutorial -> {
            OnboardingTutorialScreen(
                onFinish = {
                    prefs.edit().putBoolean("tutorial_completed", true).apply()
                    route = ScreenRoute.Home
                }
            )
        }
        is ScreenRoute.Home -> {
            HomeScreen(
                scans = scans,
                vulkanSupported = vulkanSupported,
                onNewArScan = { startNewScan(turntable = false) },
                onNewTurntableScan = { startNewScan(turntable = true) },
                onPrintMat = { TurntableMatGenerator.generateAndShareMatPdf(context) },
                onOpenTutorial = { route = ScreenRoute.Tutorial },
                onOpenIcpMerge = { showIcpDialog = true },
                onRenameScan = { renameTarget = it },
                onOpenScan = { route = ScreenRoute.Preview(it) },
                onDeleteScan = {
                    repo.deleteScan(it.id)
                    scans = repo.listScans()
                }
            )
        }
        is ScreenRoute.ScanningAr -> {
            ArScanScreen(
                scanDir = r.scanDir,
                onBack = {
                    r.scanDir.deleteRecursively()
                    route = ScreenRoute.Home
                },
                onFinishCapture = { frameCount, basePlaneY, clipBasePlane, qualityMode ->
                    launchReconstruction(r.scanDir, frameCount, basePlaneY, qualityMode, clipBasePlane)
                }
            )
        }
        is ScreenRoute.ScanningTurntable -> {
            TurntableScanScreen(
                scanDir = r.scanDir,
                onBack = {
                    r.scanDir.deleteRecursively()
                    route = ScreenRoute.Home
                },
                onFinishCapture = { frameCount, basePlaneY, qualityMode ->
                    launchReconstruction(r.scanDir, frameCount, basePlaneY, qualityMode, clipBasePlane = true)
                }
            )
        }
        is ScreenRoute.Processing -> {
            ProcessingScreen(
                onCompleted = { stlPath ->
                    scans = repo.listScans()
                    val match = scans.firstOrNull { it.stlPath == stlPath }
                    route = if (match != null) ScreenRoute.Preview(match) else ScreenRoute.Home
                },
                onCancelToHome = {
                    scans = repo.listScans()
                    route = ScreenRoute.Home
                }
            )
        }
        is ScreenRoute.Preview -> {
            StlPreviewScreen(
                scan = r.scan,
                onBack = {
                    scans = repo.listScans()
                    route = ScreenRoute.Home
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    scans: List<ScanModel>,
    vulkanSupported: Boolean,
    onNewArScan: () -> Unit,
    onNewTurntableScan: () -> Unit,
    onPrintMat: () -> Unit,
    onOpenTutorial: () -> Unit,
    onOpenIcpMerge: () -> Unit,
    onRenameScan: (ScanModel) -> Unit,
    onOpenScan: (ScanModel) -> Unit,
    onDeleteScan: (ScanModel) -> Unit
) {
    Scaffold(
        containerColor = Scan3DColors.BgDeep,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Scan3DColors.BgDeep,
                    titleContentColor = Scan3DColors.TextPrimary
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_launcher_logo),
                            contentDescription = null,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(stringResource(R.string.app_name), fontWeight = FontWeight.ExtraBold)
                            Text(
                                text = stringResource(
                                    if (vulkanSupported) R.string.home_subtitle_vulkan else R.string.home_subtitle_cpu
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = Scan3DColors.CyanPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenTutorial) {
                        Icon(
                            Icons.AutoMirrored.Filled.HelpOutline,
                            contentDescription = stringResource(R.string.home_tutorial_cd),
                            tint = Scan3DColors.TextSecondary
                        )
                    }
                    BoxWithConstraints {
                        val compactTop = maxWidth < 160.dp
                        FilledTonalButton(
                            onClick = onPrintMat,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(
                                Icons.Default.Print,
                                contentDescription = stringResource(R.string.home_mat_a4),
                                modifier = Modifier.size(18.dp)
                            )
                            if (!compactTop) {
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.home_mat_a4), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            val isTablet = maxWidth >= 600.dp
            if (isTablet) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    Column(
                        modifier = Modifier.width(320.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            stringResource(R.string.home_modes_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = Scan3DColors.TextSecondary,
                            fontWeight = FontWeight.Bold
                        )
                        ScanModeCard(
                            modifier = Modifier.fillMaxWidth(),
                            title = stringResource(R.string.home_mode_turntable),
                            subtitle = stringResource(R.string.home_mode_turntable_sub_tablet),
                            icon = Icons.Default.Autorenew,
                            accent = Scan3DColors.CyanPrimary,
                            onClick = onNewTurntableScan
                        )
                        ScanModeCard(
                            modifier = Modifier.fillMaxWidth(),
                            title = stringResource(R.string.home_mode_ar),
                            subtitle = stringResource(R.string.home_mode_ar_sub_tablet),
                            icon = Icons.Default.ViewInAr,
                            accent = Color(0xFF538DFF),
                            onClick = onNewArScan
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.home_saved_header, scans.size),
                                style = MaterialTheme.typography.labelMedium,
                                color = Scan3DColors.TextSecondary,
                                fontWeight = FontWeight.Bold
                            )
                            if (scans.count { it.stlPath != null } >= 2) {
                                TextButton(onClick = onOpenIcpMerge) {
                                    Text(stringResource(R.string.icp_btn), color = Scan3DColors.CyanPrimary)
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        if (scans.isEmpty()) {
                            EmptyScansPlaceholder()
                        } else {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 270.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                gridItems(scans, key = { it.id }) { scan ->
                                    SavedScanCard(
                                        scan = scan,
                                        onOpen = { if (scan.stlPath != null) onOpenScan(scan) },
                                        onRename = { onRenameScan(scan) },
                                        onDelete = { onDeleteScan(scan) }
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    item {
                        Text(
                            stringResource(R.string.home_modes_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = Scan3DColors.TextSecondary,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            ScanModeCard(
                                modifier = Modifier.weight(1f),
                                title = stringResource(R.string.home_mode_turntable),
                                subtitle = stringResource(R.string.home_mode_turntable_sub_phone),
                                icon = Icons.Default.Autorenew,
                                accent = Scan3DColors.CyanPrimary,
                                onClick = onNewTurntableScan
                            )
                            ScanModeCard(
                                modifier = Modifier.weight(1f),
                                title = stringResource(R.string.home_mode_ar),
                                subtitle = stringResource(R.string.home_mode_ar_sub_phone),
                                icon = Icons.Default.ViewInAr,
                                accent = Color(0xFF538DFF),
                                onClick = onNewArScan
                            )
                        }
                    }

                    item {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.home_saved_header, scans.size),
                                style = MaterialTheme.typography.labelMedium,
                                color = Scan3DColors.TextSecondary,
                                fontWeight = FontWeight.Bold
                            )
                            if (scans.count { it.stlPath != null } >= 2) {
                                TextButton(onClick = onOpenIcpMerge) {
                                    Text(stringResource(R.string.icp_btn), color = Scan3DColors.CyanPrimary)
                                }
                            }
                        }
                    }

                    if (scans.isEmpty()) {
                        item { EmptyScansPlaceholder() }
                    } else {
                        items(scans, key = { it.id }) { scan ->
                            SavedScanCard(
                                scan = scan,
                                onOpen = { if (scan.stlPath != null) onOpenScan(scan) },
                                onRename = { onRenameScan(scan) },
                                onDelete = { onDeleteScan(scan) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyScansPlaceholder() {
    Surface(
        color = Scan3DColors.SurfaceCard,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Scan3DColors.BorderSubtle),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(Scan3DColors.CyanPrimary.copy(alpha = 0.12f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.ViewInAr,
                    contentDescription = null,
                    tint = Scan3DColors.CyanPrimary,
                    modifier = Modifier.size(30.dp)
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                stringResource(R.string.home_empty_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Scan3DColors.TextPrimary
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.home_empty_desc),
                style = MaterialTheme.typography.bodySmall,
                color = Scan3DColors.TextSecondary
            )
        }
    }
}

@Composable
private fun SavedScanCard(
    scan: ScanModel,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        onClick = onOpen,
        colors = CardDefaults.cardColors(containerColor = Scan3DColors.SurfaceCard),
        border = BorderStroke(1.dp, Scan3DColors.BorderSubtle),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(Scan3DColors.CyanPrimary.copy(alpha = 0.12f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.ViewInAr, contentDescription = null, tint = Scan3DColors.CyanPrimary)
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    scan.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Scan3DColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                if (scan.stlPath != null) {
                    Text(
                        text = stringResource(
                            R.string.home_scan_dims,
                            scan.sizeXmm, scan.sizeYmm, scan.sizeZmm, scan.triangleCount
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = Scan3DColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (scan.isWatertight) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = null,
                            tint = if (scan.isWatertight) Scan3DColors.EmeraldOk else Color(0xFFFFB74D),
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(
                                if (scan.isWatertight) R.string.home_watertight_ok else R.string.home_watertight_open
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (scan.isWatertight) Scan3DColors.EmeraldOk else Color(0xFFFFB74D),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Text(
                        stringResource(R.string.home_no_stl, scan.frameCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = Scan3DColors.TextSecondary
                    )
                }
            }
            IconButton(onClick = onRename) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = stringResource(R.string.rename_cd),
                    tint = Scan3DColors.TextSecondary
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = stringResource(R.string.home_delete),
                    tint = Scan3DColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun ScanModeCard(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Scan3DColors.SurfaceCard),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier
                .background(
                    Brush.verticalGradient(
                        listOf(accent.copy(alpha = 0.14f), Color.Transparent)
                    )
                )
                .padding(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(accent.copy(alpha = 0.18f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = accent)
            }
            Spacer(Modifier.height(12.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Scan3DColors.TextPrimary)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Scan3DColors.TextSecondary)
        }
    }
}

@Composable
private fun ProcessingScreen(
    onCompleted: (String) -> Unit,
    onCancelToHome: () -> Unit
) {
    val state by ReconstructionService.state.collectAsState()
    var showFallbackCancel by remember { mutableStateOf(false) }

    LaunchedEffect(state.outputStlPath, state.isRunning) {
        val out = state.outputStlPath
        if (!state.isRunning && out != null) {
            onCompleted(out)
        }
    }

    LaunchedEffect(state.isRunning, state.report) {
        if (!state.isRunning && state.report == null && state.outputStlPath == null) {
            kotlinx.coroutines.delay(5000L)
            showFallbackCancel = true
        } else {
            showFallbackCancel = false
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Scan3DColors.BgDeep) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                stringResource(R.string.proc_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = Scan3DColors.TextPrimary
            )
            Spacer(Modifier.height(24.dp))

            if (state.isRunning) {
                LinearProgressIndicator(
                    progress = { state.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .widthIn(max = 420.dp)
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(50)),
                    color = Scan3DColors.CyanPrimary,
                    trackColor = Scan3DColors.SurfaceElevated
                )
                Spacer(Modifier.height(16.dp))
                Text(state.stageLabel, style = MaterialTheme.typography.bodyLarge, color = Scan3DColors.TextPrimary)
                Spacer(Modifier.height(8.dp))
                Text(
                    "${(state.progress * 100).toInt()}%",
                    style = MaterialTheme.typography.labelLarge,
                    color = Scan3DColors.CyanPrimary,
                    fontWeight = FontWeight.Bold
                )
            } else if (state.report?.success == false) {
                Text(
                    state.report?.errorMessage?.ifBlank { null } ?: stringResource(R.string.proc_error_default),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(Modifier.height(20.dp))
                Button(onClick = onCancelToHome) { Text(stringResource(R.string.proc_back_home)) }
            } else if (state.outputStlPath == null) {
                CircularProgressIndicator(color = Scan3DColors.CyanPrimary)
                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.proc_starting),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Scan3DColors.TextSecondary
                )
                if (showFallbackCancel) {
                    Spacer(Modifier.height(20.dp))
                    OutlinedButton(onClick = onCancelToHome) {
                        Text(stringResource(R.string.proc_back_home))
                    }
                }
            }
        }
    }
}
