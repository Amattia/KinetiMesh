package com.kinetimesh.ar

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Tracks angular coverage around the target object across 36 sectors
 * (3 elevation bands x 12 azimuth bins = 36 views).
 */
class CoverageDome(
    val azimuthBins: Int = 12,
    val elevationRings: Int = 3
) {
    val totalSectors: Int = azimuthBins * elevationRings
    private val captured = BooleanArray(totalSectors)

    fun reset() {
        captured.fill(false)
    }

    fun capturedCount(): Int = captured.count { it }

    fun sectorStates(): BooleanArray = captured.copyOf()

    /**
     * Maps camera position relative to objectCenter to a sector index [0, totalSectors-1].
     * Returns -1 if camera is too close or below the table plane.
     */
    fun getSectorForCamera(camPos: FloatArray, objCenter: FloatArray): Int {
        val dx = camPos[0] - objCenter[0]
        val dy = camPos[1] - objCenter[1]
        val dz = camPos[2] - objCenter[2]
        val horizDist = sqrt(dx * dx + dz * dz)
        if (horizDist < 0.08f) return -1

        // Azimuth [0, 2*PI)
        var az = atan2(dz, dx).toDouble()
        if (az < 0) az += 2.0 * PI
        val azIdx = ((az / (2.0 * PI)) * azimuthBins).toInt().coerceIn(0, azimuthBins - 1)

        // Elevation angle from horizontal [-10 deg .. +75 deg]
        val elevRad = atan2(dy.toDouble(), horizDist.toDouble())
        val elevDeg = Math.toDegrees(elevRad)
        val elIdx = when {
            elevDeg < 18.0 -> 0
            elevDeg < 42.0 -> 1
            else -> 2
        }.coerceIn(0, elevationRings - 1)

        return elIdx * azimuthBins + azIdx
    }

    fun isSectorCaptured(sector: Int): Boolean {
        return sector in 0 until totalSectors && captured[sector]
    }

    fun markSectorCaptured(sector: Int) {
        if (sector in 0 until totalSectors) {
            captured[sector] = true
        }
    }
}
