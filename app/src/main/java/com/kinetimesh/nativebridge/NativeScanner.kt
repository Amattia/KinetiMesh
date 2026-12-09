package com.kinetimesh.nativebridge

import java.nio.ByteBuffer

interface ReconstructionProgressCallback {
    fun onProgress(stage: Int, progress: Float)
}

object NativeScanner {
    init {
        System.loadLibrary("scanner3d_native")
    }

    external fun nativeComputeSharpness(
        lumaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int
    ): Double

    external fun nativeIsVulkanSupported(): Boolean

    external fun nativeEstimateTurntablePose(
        lumaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        matRadiusMeters: Float
    ): FloatArray

    external fun nativeReconstructToStl(
        scanDir: String,
        outputStlPath: String,
        qualityMode: Int,
        scaleMultiplier: Float,
        clipBasePlane: Boolean,
        basePlaneY: Float,
        progressCallback: ReconstructionProgressCallback?
    ): String
}
