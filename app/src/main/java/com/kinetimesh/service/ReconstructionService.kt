package com.kinetimesh.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.kinetimesh.R
import com.kinetimesh.data.ReconstructionReport
import com.kinetimesh.data.ScanRepository
import com.kinetimesh.nativebridge.NativeScanner
import com.kinetimesh.nativebridge.ReconstructionProgressCallback
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

data class ReconstructionUiState(
    val isRunning: Boolean = false,
    val scanDir: String = "",
    val stage: Int = 0,
    val stageLabel: String = "",
    val progress: Float = 0f,
    val report: ReconstructionReport? = null,
    val outputStlPath: String? = null
)

class ReconstructionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (_state.value.isRunning) return START_NOT_STICKY
        val scanDir = intent?.getStringExtra(EXTRA_SCAN_DIR) ?: return START_NOT_STICKY
        val scanName = intent.getStringExtra(EXTRA_SCAN_NAME) ?: "Scansione 3D"
        val qualityMode = intent.getIntExtra(EXTRA_QUALITY_MODE, 1)
        val scaleMultiplier = intent.getFloatExtra(EXTRA_SCALE_MULTIPLIER, 1.0f)
        val clipBase = intent.getBooleanExtra(EXTRA_CLIP_BASE, true)
        val basePlaneY = intent.getFloatExtra(EXTRA_BASE_PLANE_Y, -0.15f)
        val frameCount = intent.getIntExtra(EXTRA_FRAME_COUNT, 0)

        val startNotif = buildNotification(getString(R.string.proc_starting), 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(NOTIF_ID, startNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }.onFailure {
                runCatching { startForeground(NOTIF_ID, startNotif) }
            }
        } else {
            runCatching { startForeground(NOTIF_ID, startNotif) }
        }

        scope.launch {
            val outStl = File(scanDir, "model.stl").absolutePath
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            var lastNotifMs = 0L
            var lastNotifStage = -1
            _state.value = ReconstructionUiState(
                isRunning = true,
                scanDir = scanDir,
                stage = 1,
                stageLabel = getString(R.string.proc_stage_1),
                progress = 0f
            )

            val callback = object : ReconstructionProgressCallback {
                override fun onProgress(stage: Int, progress: Float) {
                    val label = when (stage) {
                        1 -> getString(R.string.proc_stage_1)
                        2 -> getString(R.string.proc_stage_2)
                        3 -> getString(R.string.proc_stage_3)
                        4 -> getString(R.string.proc_stage_4)
                        else -> getString(R.string.proc_starting)
                    }
                    val overall = ((stage - 1) + progress.coerceIn(0f, 1f)) / 4f
                    _state.value = _state.value.copy(
                        stage = stage,
                        stageLabel = label,
                        progress = overall
                    )
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastNotifMs >= 250L || stage != lastNotifStage) {
                        lastNotifMs = nowMs
                        lastNotifStage = stage
                        runCatching {
                            nm.notify(NOTIF_ID, buildNotification(label, (overall * 100).toInt()))
                        }
                    }
                }
            }

            try {
                val reportJson = NativeScanner.nativeReconstructToStl(
                    scanDir = scanDir,
                    outputStlPath = outStl,
                    qualityMode = qualityMode,
                    scaleMultiplier = scaleMultiplier,
                    clipBasePlane = clipBase,
                    basePlaneY = basePlaneY,
                    progressCallback = callback
                )

                val report = ReconstructionReport.fromJson(reportJson)
                val scanFolder = File(scanDir)
                val repo = ScanRepository(filesDir)
                repo.saveScanInfo(scanFolder, scanName, frameCount, report)

                // Debug builds keep raw frames so scans can be re-run offline for diagnosis
                val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                if (report.success && !isDebuggable) {
                    // Free temporary raw frames & depth maps (~20-40 MB) once STL is verified
                    scanFolder.listFiles { f ->
                        (f.name.startsWith("frame_") && f.name.endsWith(".gray")) ||
                            (f.name.startsWith("depth_") && f.name.endsWith(".u16"))
                    }?.forEach { it.delete() }
                }

                _state.value = ReconstructionUiState(
                    isRunning = false,
                    scanDir = scanDir,
                    stage = 4,
                    stageLabel = if (report.success) getString(R.string.proc_done) else report.errorMessage,
                    progress = if (report.success) 1f else 0f,
                    report = report,
                    outputStlPath = if (report.success) outStl else null
                )
            } catch (t: Throwable) {
                _state.value = ReconstructionUiState(
                    isRunning = false,
                    scanDir = scanDir,
                    stage = 4,
                    stageLabel = t.message ?: "Errore imprevisto nella ricostruzione",
                    progress = 0f,
                    report = ReconstructionReport(
                        success = false,
                        vertexCount = 0,
                        triangleCount = 0,
                        sizeXmm = 0f,
                        sizeYmm = 0f,
                        sizeZmm = 0f,
                        isWatertight = false,
                        isManifold = false,
                        openBoundaryEdges = 0,
                        matchedPairs = 0,
                        finalReprojErrPx = 0f,
                        errorMessage = t.message ?: "Errore imprevisto"
                    ),
                    outputStlPath = null
                )
            } finally {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Ricostruzione 3D Offline",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String, pct: Int): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.proc_notif_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "scanner3d_recon"
        private const val NOTIF_ID = 1001

        const val EXTRA_SCAN_DIR = "scan_dir"
        const val EXTRA_SCAN_NAME = "scan_name"
        const val EXTRA_QUALITY_MODE = "quality_mode"
        const val EXTRA_SCALE_MULTIPLIER = "scale_multiplier"
        const val EXTRA_CLIP_BASE = "clip_base"
        const val EXTRA_BASE_PLANE_Y = "base_plane_y"
        const val EXTRA_FRAME_COUNT = "frame_count"

        private val _state = MutableStateFlow(ReconstructionUiState())
        val state: StateFlow<ReconstructionUiState> = _state

        fun resetState() {
            _state.value = ReconstructionUiState()
        }
    }
}
