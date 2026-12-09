package com.kinetimesh.data

import org.json.JSONObject
import java.io.File

data class ScanModel(
    val id: String,
    val name: String,
    val createdAtMs: Long,
    val frameCount: Int,
    val stlPath: String?,
    val sizeXmm: Float = 0f,
    val sizeYmm: Float = 0f,
    val sizeZmm: Float = 0f,
    val triangleCount: Int = 0,
    val isWatertight: Boolean = false,
    val isManifold: Boolean = false
)

data class ReconstructionReport(
    val success: Boolean,
    val vertexCount: Int,
    val triangleCount: Int,
    val sizeXmm: Float,
    val sizeYmm: Float,
    val sizeZmm: Float,
    val isWatertight: Boolean,
    val isManifold: Boolean,
    val openBoundaryEdges: Int,
    val matchedPairs: Int,
    val finalReprojErrPx: Float,
    val errorMessage: String
) {
    companion object {
        fun fromJson(json: String): ReconstructionReport {
            val obj = JSONObject(json)
            return ReconstructionReport(
                success = obj.optBoolean("success", false),
                vertexCount = obj.optInt("vertexCount", 0),
                triangleCount = obj.optInt("triangleCount", 0),
                sizeXmm = obj.optDouble("sizeXmm", 0.0).toFloat(),
                sizeYmm = obj.optDouble("sizeYmm", 0.0).toFloat(),
                sizeZmm = obj.optDouble("sizeZmm", 0.0).toFloat(),
                isWatertight = obj.optBoolean("isWatertight", false),
                isManifold = obj.optBoolean("isManifold", false),
                openBoundaryEdges = obj.optInt("openBoundaryEdges", 0),
                matchedPairs = obj.optInt("matchedPairs", 0),
                finalReprojErrPx = obj.optDouble("finalReprojErrPx", 0.0).toFloat(),
                errorMessage = obj.optString("errorMessage", "")
            )
        }
    }
}

class ScanRepository(private val filesDir: File) {
    val scansRoot: File = File(filesDir, "scans").apply { mkdirs() }

    fun createNewScanDir(): File {
        val id = "scan_${System.currentTimeMillis()}"
        return File(scansRoot, id).apply { mkdirs() }
    }

    fun listScans(): List<ScanModel> {
        val dirs = scansRoot.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val infoFile = File(dir, "info.json")
            val stlFile = File(dir, "model.stl")
            val metaFile = File(dir, "scan_meta.txt")
            if (!metaFile.exists() && !stlFile.exists()) return@mapNotNull null

            if (infoFile.exists()) {
                val obj = runCatching { JSONObject(infoFile.readText()) }.getOrNull()
                if (obj != null) {
                    return@mapNotNull ScanModel(
                        id = dir.name,
                        name = obj.optString("name", dir.name),
                        createdAtMs = obj.optLong("createdAtMs", dir.lastModified()),
                        frameCount = obj.optInt("frameCount", 0),
                        stlPath = if (stlFile.exists()) stlFile.absolutePath else null,
                        sizeXmm = obj.optDouble("sizeXmm", 0.0).toFloat(),
                        sizeYmm = obj.optDouble("sizeYmm", 0.0).toFloat(),
                        sizeZmm = obj.optDouble("sizeZmm", 0.0).toFloat(),
                        triangleCount = obj.optInt("triangleCount", 0),
                        isWatertight = obj.optBoolean("isWatertight", false),
                        isManifold = obj.optBoolean("isManifold", false)
                    )
                }
            }
            ScanModel(
                id = dir.name,
                name = dir.name,
                createdAtMs = dir.lastModified(),
                frameCount = countFrames(dir),
                stlPath = if (stlFile.exists()) stlFile.absolutePath else null
            )
        }.sortedByDescending { it.createdAtMs }
    }

    fun saveScanInfo(dir: File, name: String, frameCount: Int, report: ReconstructionReport?) {
        val obj = JSONObject().apply {
            put("name", name)
            put("createdAtMs", System.currentTimeMillis())
            put("frameCount", frameCount)
            if (report != null && report.success) {
                put("sizeXmm", report.sizeXmm.toDouble())
                put("sizeYmm", report.sizeYmm.toDouble())
                put("sizeZmm", report.sizeZmm.toDouble())
                put("triangleCount", report.triangleCount)
                put("isWatertight", report.isWatertight)
                put("isManifold", report.isManifold)
            }
        }
        File(dir, "info.json").writeText(obj.toString(2))
    }

    fun renameScan(scanId: String, newName: String) {
        val dir = File(scansRoot, scanId)
        val infoFile = File(dir, "info.json")
        if (infoFile.exists()) {
            val obj = runCatching { JSONObject(infoFile.readText()) }.getOrNull() ?: JSONObject()
            obj.put("name", newName.trim())
            infoFile.writeText(obj.toString(2))
        }
    }

    fun deleteScan(scanId: String) {
        File(scansRoot, scanId).deleteRecursively()
    }

    private fun countFrames(dir: File): Int {
        return dir.listFiles { f -> f.name.startsWith("frame_") && f.name.endsWith(".gray") }?.size ?: 0
    }
}
