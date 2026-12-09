package com.kinetimesh.ar

import android.media.Image
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Pose
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class ScanDatasetWriter(
    private val scanDir: File,
    private var objectCenter: FloatArray,
    private var objectRadius: Float,
    private var basePlaneY: Float,
    private var hasValidBasePlane: Boolean = true,
    private var autoBounds: Boolean = false
) {
    private val metaLines = mutableListOf<String>()
    var frameCount: Int = 0
        private set

    fun updateObjectBounds(center: FloatArray, radius: Float) {
        objectCenter = center
        objectRadius = radius
    }

    /**
     * Downsamples the Y-plane of YUV_420_888 to targetWidth (~640px) and saves frame_XXXX.gray + optional depth_XXXX.u16.
     */
    fun saveFrame(
        cameraImage: Image,
        depthImage: Image?,
        pose: Pose,
        intrinsics: CameraIntrinsics,
        targetWidth: Int = 640
    ): Boolean {
        val yPlane = cameraImage.planes[0]
        val srcW = cameraImage.width
        val srcH = cameraImage.height
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val srcBuf = yPlane.buffer

        val scale = targetWidth.toFloat() / srcW.toFloat()
        val dstW = targetWidth
        val dstH = (srcH * scale).toInt().coerceAtLeast(1)

        val outLuma = ByteArray(dstW * dstH)
        val dup = srcBuf.duplicate()
        if (pixelStride == 1) {
            val srcRow = ByteArray(srcW)
            for (y in 0 until dstH) {
                val sy = ((y / scale).toInt()).coerceIn(0, srcH - 1)
                dup.position(sy * rowStride)
                dup.get(srcRow, 0, srcW)
                val dstBase = y * dstW
                for (x in 0 until dstW) {
                    val sx = ((x / scale).toInt()).coerceIn(0, srcW - 1)
                    outLuma[dstBase + x] = srcRow[sx]
                }
            }
        } else {
            for (y in 0 until dstH) {
                val sy = ((y / scale).toInt()).coerceIn(0, srcH - 1)
                val rowBase = sy * rowStride
                val dstBase = y * dstW
                for (x in 0 until dstW) {
                    val sx = ((x / scale).toInt()).coerceIn(0, srcW - 1)
                    outLuma[dstBase + x] = dup.get(rowBase + sx * pixelStride)
                }
            }
        }

        val idx = frameCount
        val grayFile = File(scanDir, String.format(Locale.US, "frame_%04d.gray", idx))
        FileOutputStream(grayFile).use { it.write(outLuma) }

        // Save compact 160x120 RGB map for colored .3mf export (~57 KB/frame)
        if (cameraImage.planes.size >= 3) {
            saveCompactRgbFromImage(cameraImage, idx)
        }

        var depthW = 0
        var depthH = 0
        if (depthImage != null) {
            depthW = depthImage.width
            depthH = depthImage.height
            val dPlane = depthImage.planes[0]
            val dBuf = dPlane.buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val dBytes = ByteBuffer.allocate(depthW * depthH * 2).order(ByteOrder.LITTLE_ENDIAN)
            val dRowShorts = dPlane.rowStride / 2
            for (y in 0 until depthH) {
                for (x in 0 until depthW) {
                    dBytes.putShort(dBuf.get(y * dRowShorts + x))
                }
            }
            val depthFile = File(scanDir, String.format(Locale.US, "depth_%04d.u16", idx))
            FileOutputStream(depthFile).use { it.write(dBytes.array()) }
        }

        // ARCore camera pose: transforms camera-space to world-space.
        // Note: ARCore camera space is +X right, +Y up, -Z forward.
        // Standard computer-vision camera space is +X right, +Y down, +Z forward.
        // Flip Y and Z axes of the camera frame so projection (+Z forward, +Y down) matches image coordinates.
        val m = FloatArray(16)
        pose.toMatrix(m, 0) // column-major 4x4

        // Convert column-major m (ARCore cam->world) with diag(1, -1, -1) on camera axes:
        // Col 0 unchanged, Col 1 negated, Col 2 negated.
        val r00 = m[0];  val r01 = -m[4]; val r02 = -m[8]
        val r10 = m[1];  val r11 = -m[5]; val r12 = -m[9]
        val r20 = m[2];  val r21 = -m[6]; val r22 = -m[10]
        val tx = m[12];  val ty = m[13];  val tz = m[14]

        val focal = intrinsics.focalLength
        val pp = intrinsics.principalPoint
        val fx = focal[0] * scale
        val fy = focal[1] * scale
        val cx = pp[0] * scale
        val cy = pp[1] * scale

        metaLines += String.format(
            Locale.US,
            "frame %d %d %d %.4f %.4f %.4f %.4f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %d %d",
            idx, dstW, dstH, fx, fy, cx, cy,
            r00, r01, r02, r10, r11, r12, r20, r21, r22, tx, ty, tz,
            depthW, depthH
        )
        frameCount++
        return true
    }

    /**
     * Saves a downsampled grayscale frame with an explicit CV camera-to-world pose matrix
     * (R_cw[0..8], t_cw[0..2]) and intrinsics - used by Turntable Mode.
     */
    fun saveTurntableFrame(
        lumaBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        rowStride: Int,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        poseData: FloatArray,
        targetWidth: Int = 640
    ): Boolean {
        val scale = targetWidth.toFloat() / srcW.toFloat()
        val dstW = targetWidth
        val dstH = (srcH * scale).toInt().coerceAtLeast(1)

        val outLuma = ByteArray(dstW * dstH)
        for (y in 0 until dstH) {
            val sy = ((y / scale).toInt()).coerceIn(0, srcH - 1)
            val rowBase = sy * rowStride
            for (x in 0 until dstW) {
                val sx = ((x / scale).toInt()).coerceIn(0, srcW - 1)
                outLuma[y * dstW + x] = lumaBytes[rowBase + sx]
            }
        }

        val idx = frameCount
        val grayFile = File(scanDir, String.format(Locale.US, "frame_%04d.gray", idx))
        FileOutputStream(grayFile).use { it.write(outLuma) }

        metaLines += String.format(
            Locale.US,
            "frame %d %d %d %.4f %.4f %.4f %.4f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f %.6f 0 0",
            idx, dstW, dstH,
            fx * scale, fy * scale, cx * scale, cy * scale,
            poseData[3], poseData[4], poseData[5],
            poseData[6], poseData[7], poseData[8],
            poseData[9], poseData[10], poseData[11],
            poseData[12], poseData[13], poseData[14]
        )
        frameCount++
        return true
    }

    fun finalizeMetadata() {
        val header = listOf(
            String.format(Locale.US, "object_center %.6f %.6f %.6f", objectCenter[0], objectCenter[1], objectCenter[2]),
            String.format(Locale.US, "object_radius %.6f", objectRadius),
            String.format(Locale.US, "base_plane_y %.6f", basePlaneY),
            "base_plane_valid ${if (hasValidBasePlane) 1 else 0}",
            "auto_bounds ${if (autoBounds) 1 else 0}"
        )
        File(scanDir, "scan_meta.txt").writeText((header + metaLines).joinToString("\n"))
    }

    private fun saveCompactRgbFromImage(img: Image, idx: Int) {
        runCatching {
            val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
            val srcW = img.width; val srcH = img.height
            val dstW = 160; val dstH = (160f * srcH / srcW).toInt().coerceAtLeast(1)
            val rgb = ByteArray(dstW * dstH * 3)
            val yBuf = yP.buffer.duplicate(); val uBuf = uP.buffer.duplicate(); val vBuf = vP.buffer.duplicate()
            var out = 0
            for (y in 0 until dstH) {
                val sy = (y * srcH) / dstH
                val uvY = sy / 2
                for (x in 0 until dstW) {
                    val sx = (x * srcW) / dstW
                    val uvX = sx / 2
                    val yv = (yBuf.get(sy * yP.rowStride + sx * yP.pixelStride).toInt() and 0xFF) - 16
                    val uv = (uBuf.get(uvY * uP.rowStride + uvX * uP.pixelStride).toInt() and 0xFF) - 128
                    val vv = (vBuf.get(uvY * vP.rowStride + uvX * vP.pixelStride).toInt() and 0xFF) - 128
                    val r = (1.164f * yv + 1.596f * vv).toInt().coerceIn(0, 255)
                    val g = (1.164f * yv - 0.813f * vv - 0.391f * uv).toInt().coerceIn(0, 255)
                    val b = (1.164f * yv + 2.018f * uv).toInt().coerceIn(0, 255)
                    rgb[out++] = r.toByte(); rgb[out++] = g.toByte(); rgb[out++] = b.toByte()
                }
            }
            val rgbFile = File(scanDir, String.format(Locale.US, "frame_%04d.rgb", idx))
            FileOutputStream(rgbFile).use { it.write(byteArrayOf((dstW shr 8).toByte(), dstW.toByte(), (dstH shr 8).toByte(), dstH.toByte()) + rgb) }
        }
    }

    fun saveCompactRgbFromPlanes(
        yBuf: ByteBuffer, yStride: Int, yPixStride: Int,
        uBuf: ByteBuffer, uStride: Int, uPixStride: Int,
        vBuf: ByteBuffer, vStride: Int, vPixStride: Int,
        srcW: Int, srcH: Int, idx: Int
    ) {
        runCatching {
            val dstW = 160; val dstH = (160f * srcH / srcW).toInt().coerceAtLeast(1)
            val rgb = ByteArray(dstW * dstH * 3)
            val yb = yBuf.duplicate(); val ub = uBuf.duplicate(); val vb = vBuf.duplicate()
            var out = 0
            for (y in 0 until dstH) {
                val sy = (y * srcH) / dstH
                val uvY = sy / 2
                for (x in 0 until dstW) {
                    val sx = (x * srcW) / dstW
                    val uvX = sx / 2
                    val yv = (yb.get(sy * yStride + sx * yPixStride).toInt() and 0xFF) - 16
                    val uv = (ub.get(uvY * uStride + uvX * uPixStride).toInt() and 0xFF) - 128
                    val vv = (vb.get(uvY * vStride + uvX * vPixStride).toInt() and 0xFF) - 128
                    val r = (1.164f * yv + 1.596f * vv).toInt().coerceIn(0, 255)
                    val g = (1.164f * yv - 0.813f * vv - 0.391f * uv).toInt().coerceIn(0, 255)
                    val b = (1.164f * yv + 2.018f * uv).toInt().coerceIn(0, 255)
                    rgb[out++] = r.toByte(); rgb[out++] = g.toByte(); rgb[out++] = b.toByte()
                }
            }
            val rgbFile = File(scanDir, String.format(Locale.US, "frame_%04d.rgb", idx))
            FileOutputStream(rgbFile).use { it.write(byteArrayOf((dstW shr 8).toByte(), dstW.toByte(), (dstH shr 8).toByte(), dstH.toByte()) + rgb) }
        }
    }
}
