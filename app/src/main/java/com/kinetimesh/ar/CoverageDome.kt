package com.kinetimesh.ar

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt

enum class GuidanceAction {
    MOVE_RIGHT,
    MOVE_LEFT,
    MOVE_UP,
    MOVE_DOWN,
    TOO_CLOSE,
    COMPLETE
}

data class GuidanceState(
    val currentSector: Int,
    val nextTargetSector: Int,
    val currentRing: Int,
    val targetRing: Int,
    val currentRingCaptured: Int,
    val ringCapturedCounts: IntArray,
    val action: GuidanceAction,
    val capturedSectors: Int,
    val totalSectors: Int
)

/**
 * Tracks angular coverage around the target object across 36 sectors
 * (3 elevation bands x 12 azimuth bins = 36 views).
 *
 * Ring 0: Low elevation (< 18 deg, eye-level / side view)
 * Ring 1: Mid elevation (18..42 deg, angled downward)
 * Ring 2: High elevation (>= 42 deg, top-down view)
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

    fun ringCapturedCount(ring: Int): Int {
        if (ring !in 0 until elevationRings) return 0
        val start = ring * azimuthBins
        var count = 0
        for (i in 0 until azimuthBins) {
            if (captured[start + i]) count++
        }
        return count
    }

    fun isComplete(): Boolean = capturedCount() >= totalSectors

    fun isGoodCoverage(): Boolean {
        val total = capturedCount()
        if (total >= 20) return true
        var wellCoveredRings = 0
        for (r in 0 until elevationRings) {
            if (ringCapturedCount(r) >= (azimuthBins * 3) / 4) wellCoveredRings++
        }
        return wellCoveredRings >= 2
    }

    /**
     * Maps camera position relative to objectCenter to a sector index [0, totalSectors-1].
     * Returns -1 if camera is too close horizontally.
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

    /**
     * Computes live user guidance: current sector, nearest missing sector, and
     * clear directional hint (walk right/left or raise/lower device).
     */
    fun computeGuidance(camPos: FloatArray, objCenter: FloatArray): GuidanceState {
        val done = capturedCount()
        val curSector = getSectorForCamera(camPos, objCenter)
        val curRing = if (curSector >= 0) curSector / azimuthBins else 0
        val ringCounts = IntArray(elevationRings) { r -> ringCapturedCount(r) }
        val curRingDone = ringCounts[curRing]

        if (done >= totalSectors) {
            return GuidanceState(
                currentSector = curSector,
                nextTargetSector = -1,
                currentRing = curRing,
                targetRing = curRing,
                currentRingCaptured = curRingDone,
                ringCapturedCounts = ringCounts,
                action = GuidanceAction.COMPLETE,
                capturedSectors = done,
                totalSectors = totalSectors
            )
        }

        if (curSector < 0) {
            val firstMissing = captured.indexOfFirst { !it }
            val tRing = if (firstMissing >= 0) firstMissing / azimuthBins else 0
            return GuidanceState(
                currentSector = -1,
                nextTargetSector = firstMissing,
                currentRing = 0,
                targetRing = tRing,
                currentRingCaptured = ringCounts[0],
                ringCapturedCounts = ringCounts,
                action = GuidanceAction.TOO_CLOSE,
                capturedSectors = done,
                totalSectors = totalSectors
            )
        }

        val curAz = curSector % azimuthBins

        // 1. If current elevation ring still has missing sectors, guide along this ring.
        // In ARCore right-handed Y-up coordinates, walking to the user's RIGHT decreases azimuth index.
        if (curRingDone < azimuthBins) {
            for (step in 1..azimuthBins / 2) {
                val rightAz = (curAz - step + azimuthBins) % azimuthBins
                val rightIdx = curRing * azimuthBins + rightAz
                if (!captured[rightIdx]) {
                    return GuidanceState(
                        currentSector = curSector,
                        nextTargetSector = rightIdx,
                        currentRing = curRing,
                        targetRing = curRing,
                        currentRingCaptured = curRingDone,
                        ringCapturedCounts = ringCounts,
                        action = GuidanceAction.MOVE_RIGHT,
                        capturedSectors = done,
                        totalSectors = totalSectors
                    )
                }
                val leftAz = (curAz + step) % azimuthBins
                val leftIdx = curRing * azimuthBins + leftAz
                if (!captured[leftIdx]) {
                    return GuidanceState(
                        currentSector = curSector,
                        nextTargetSector = leftIdx,
                        currentRing = curRing,
                        targetRing = curRing,
                        currentRingCaptured = curRingDone,
                        ringCapturedCounts = ringCounts,
                        action = GuidanceAction.MOVE_LEFT,
                        capturedSectors = done,
                        totalSectors = totalSectors
                    )
                }
            }
        }

        // 2. Current ring is complete: guide user up or down to the nearest incomplete ring.
        var targetRing = -1
        var bestRingDist = Int.MAX_VALUE
        for (r in 0 until elevationRings) {
            if (ringCounts[r] < azimuthBins) {
                val d = kotlin.math.abs(r - curRing)
                if (d < bestRingDist) {
                    bestRingDist = d
                    targetRing = r
                }
            }
        }

        if (targetRing >= 0) {
            // Find closest uncaptured azimuth in targetRing
            var bestTarget = targetRing * azimuthBins + curAz
            if (captured[bestTarget]) {
                for (step in 1..azimuthBins / 2) {
                    val rIdx = targetRing * azimuthBins + ((curAz - step + azimuthBins) % azimuthBins)
                    if (!captured[rIdx]) {
                        bestTarget = rIdx
                        break
                    }
                    val lIdx = targetRing * azimuthBins + ((curAz + step) % azimuthBins)
                    if (!captured[lIdx]) {
                        bestTarget = lIdx
                        break
                    }
                }
            }
            val action = if (targetRing > curRing) GuidanceAction.MOVE_UP else GuidanceAction.MOVE_DOWN
            return GuidanceState(
                currentSector = curSector,
                nextTargetSector = bestTarget,
                currentRing = curRing,
                targetRing = targetRing,
                currentRingCaptured = curRingDone,
                ringCapturedCounts = ringCounts,
                action = action,
                capturedSectors = done,
                totalSectors = totalSectors
            )
        }

        return GuidanceState(
            currentSector = curSector,
            nextTargetSector = -1,
            currentRing = curRing,
            targetRing = curRing,
            currentRingCaptured = curRingDone,
            ringCapturedCounts = ringCounts,
            action = GuidanceAction.COMPLETE,
            capturedSectors = done,
            totalSectors = totalSectors
        )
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
