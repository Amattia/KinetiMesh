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
    TOO_FAR,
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
    val totalSectors: Int,
    val elevationDeg: Float = 0f,
    val distanceMeters: Float = 0f,
    val targetRingMinDeg: Int = 0,
    val targetRingMaxDeg: Int = 20
)

/**
 * Tracks angular coverage around the target object across 36 sectors
 * (3 elevation phases x 12 azimuth bins = 36 views) with a LOCKED active phase
 * so hand jitter never causes erratic jumping between rings.
 *
 * Phase 0 (Low):  < 20 deg  (tablet at object level, 0..20 deg)
 * Phase 1 (Mid):  20..44 deg (angled ~32 deg downward toward center)
 * Phase 2 (High): >= 44 deg  (top-down view, 44..75 deg)
 */
class CoverageDome(
    val azimuthBins: Int = 12,
    val elevationRings: Int = 3
) {
    val totalSectors: Int = azimuthBins * elevationRings
    private val captured = BooleanArray(totalSectors)

    // Locked active scanning phase following the natural order:
    // 1. Mid/Center (ring 1, 20..44 deg) -> 2. Low (ring 0, 0..20 deg) -> 3. High (ring 2, 44..75 deg)
    var activeRing: Int = PHASE_ORDER[0]
        private set

    // Preferred circular walking direction: -1 = clockwise/right, +1 = counter-clockwise/left
    private var preferredAzDir: Int = -1
    private var lastObservedAz: Int = -1

    companion object {
        const val LOW_MID_DEG = 20.0
        const val MID_HIGH_DEG = 44.0
        const val MIN_DIST_M = 0.30f
        const val MAX_DIST_M = 1.40f
        val PHASE_ORDER = intArrayOf(1, 0, 2) // 1. Centro -> 2. Basso -> 3. Alto

        fun ringRangeDeg(ring: Int): Pair<Int, Int> = when (ring) {
            0 -> 0 to 20
            1 -> 20 to 44
            else -> 44 to 75
        }
    }

    fun reset() {
        captured.fill(false)
        activeRing = PHASE_ORDER[0]
        preferredAzDir = -1
        lastObservedAz = -1
    }

    fun setActiveRing(ring: Int) {
        if (ring in 0 until elevationRings) {
            activeRing = ring
        }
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
     * Returns camera distance (m) and elevation angle (deg) relative to objectCenter.
     */
    fun computeCameraMetrics(camPos: FloatArray, objCenter: FloatArray): Pair<Float, Float> {
        val dx = camPos[0] - objCenter[0]
        val dy = camPos[1] - objCenter[1]
        val dz = camPos[2] - objCenter[2]
        val horizDist = sqrt(dx * dx + dz * dz)
        val dist3d = sqrt(dx * dx + dy * dy + dz * dz)
        val elevDeg = Math.toDegrees(atan2(dy.toDouble(), horizDist.coerceAtLeast(1e-4f).toDouble())).toFloat()
        return dist3d to elevDeg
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

        // Elevation angle from horizontal [-15 deg .. +85 deg]
        val elevDeg = Math.toDegrees(atan2(dy.toDouble(), horizDist.toDouble()))
        val elIdx = when {
            elevDeg < LOW_MID_DEG -> 0
            elevDeg < MID_HIGH_DEG -> 1
            else -> 2
        }.coerceIn(0, elevationRings - 1)

        return elIdx * azimuthBins + azIdx
    }

    /**
     * Auto-advances activeRing in natural phase order: Centro (1) -> Basso (0) -> Alto (2).
     */
    private fun ensureActiveRingIncomplete() {
        if (ringCapturedCount(activeRing) < azimuthBins) return
        val curPos = PHASE_ORDER.indexOf(activeRing).coerceAtLeast(0)
        for (offset in 1 until PHASE_ORDER.size) {
            val cand = PHASE_ORDER[(curPos + offset) % PHASE_ORDER.size]
            if (ringCapturedCount(cand) < azimuthBins) {
                activeRing = cand
                return
            }
        }
    }

    /**
     * Computes calm, predictable, locked-phase guidance:
     * 1. Checks distance (too close / too far).
     * 2. Guides elevation cleanly into the LOCKED active phase (never jumps phases on hand jitter).
     * 3. Once at the right height, lets the user walk smoothly in ONE circular direction.
     */
    fun computeGuidance(camPos: FloatArray, objCenter: FloatArray): GuidanceState {
        val done = capturedCount()
        val (dist3d, elevDeg) = computeCameraMetrics(camPos, objCenter)
        val curSector = getSectorForCamera(camPos, objCenter)
        val curRing = if (curSector >= 0) curSector / azimuthBins else 0
        val ringCounts = IntArray(elevationRings) { r -> ringCapturedCount(r) }

        ensureActiveRingIncomplete()
        val targetRing = activeRing
        val (minDeg, maxDeg) = ringRangeDeg(targetRing)
        val targetRingDone = ringCounts[targetRing]

        if (done >= totalSectors) {
            return GuidanceState(
                currentSector = curSector,
                nextTargetSector = -1,
                currentRing = curRing,
                targetRing = targetRing,
                currentRingCaptured = targetRingDone,
                ringCapturedCounts = ringCounts,
                action = GuidanceAction.COMPLETE,
                capturedSectors = done,
                totalSectors = totalSectors,
                elevationDeg = elevDeg,
                distanceMeters = dist3d,
                targetRingMinDeg = minDeg,
                targetRingMaxDeg = maxDeg
            )
        }

        if (curSector < 0 || dist3d < MIN_DIST_M) {
            val firstMissing = firstMissingInRing(targetRing, 0)
            return GuidanceState(
                currentSector = curSector,
                nextTargetSector = firstMissing,
                currentRing = curRing,
                targetRing = targetRing,
                currentRingCaptured = targetRingDone,
                ringCapturedCounts = ringCounts,
                action = GuidanceAction.TOO_CLOSE,
                capturedSectors = done,
                totalSectors = totalSectors,
                elevationDeg = elevDeg,
                distanceMeters = dist3d,
                targetRingMinDeg = minDeg,
                targetRingMaxDeg = maxDeg
            )
        }

        val curAz = curSector % azimuthBins

        // Track user's actual circular walking direction smoothly
        if (lastObservedAz >= 0 && curAz != lastObservedAz) {
            val diff = (curAz - lastObservedAz + azimuthBins) % azimuthBins
            if (diff in 1..3) {
                preferredAzDir = 1
            } else if (diff >= azimuthBins - 3) {
                preferredAzDir = -1
            }
        }
        lastObservedAz = curAz

        if (dist3d > MAX_DIST_M) {
            return GuidanceState(
                currentSector = curSector,
                nextTargetSector = firstMissingInRing(targetRing, curAz),
                currentRing = curRing,
                targetRing = targetRing,
                currentRingCaptured = targetRingDone,
                ringCapturedCounts = ringCounts,
                action = GuidanceAction.TOO_FAR,
                capturedSectors = done,
                totalSectors = totalSectors,
                elevationDeg = elevDeg,
                distanceMeters = dist3d,
                targetRingMinDeg = minDeg,
                targetRingMaxDeg = maxDeg
            )
        }

        // If camera is outside the locked target phase, calmly guide height up/down into targetRing
        if (curRing != targetRing) {
            val action = if (targetRing > curRing) GuidanceAction.MOVE_UP else GuidanceAction.MOVE_DOWN
            return GuidanceState(
                currentSector = curSector,
                nextTargetSector = firstMissingInRing(targetRing, curAz),
                currentRing = curRing,
                targetRing = targetRing,
                currentRingCaptured = targetRingDone,
                ringCapturedCounts = ringCounts,
                action = action,
                capturedSectors = done,
                totalSectors = totalSectors,
                elevationDeg = elevDeg,
                distanceMeters = dist3d,
                targetRingMinDeg = minDeg,
                targetRingMaxDeg = maxDeg
            )
        }

        // Camera is inside the active phase! Continue smoothly in one circular direction.
        val nextIdx = firstMissingInRing(targetRing, curAz)
        val action = if (preferredAzDir < 0) GuidanceAction.MOVE_RIGHT else GuidanceAction.MOVE_LEFT
        return GuidanceState(
            currentSector = curSector,
            nextTargetSector = nextIdx,
            currentRing = curRing,
            targetRing = targetRing,
            currentRingCaptured = targetRingDone,
            ringCapturedCounts = ringCounts,
            action = action,
            capturedSectors = done,
            totalSectors = totalSectors,
            elevationDeg = elevDeg,
            distanceMeters = dist3d,
            targetRingMinDeg = minDeg,
            targetRingMaxDeg = maxDeg
        )
    }

    private fun firstMissingInRing(ring: Int, startAz: Int): Int {
        val base = ring * azimuthBins
        if (!captured[base + startAz]) return base + startAz
        for (step in 1 until azimuthBins) {
            val az = (startAz + preferredAzDir * step + azimuthBins * 2) % azimuthBins
            if (!captured[base + az]) return base + az
        }
        return captured.indexOfFirst { !it }
    }

    fun isSectorCaptured(sector: Int): Boolean {
        return sector in 0 until totalSectors && captured[sector]
    }

    fun markSectorCaptured(sector: Int) {
        if (sector in 0 until totalSectors) {
            captured[sector] = true
            ensureActiveRingIncomplete()
        }
    }
}
