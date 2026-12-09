package com.kinetimesh

import com.kinetimesh.ar.CoverageDome
import com.kinetimesh.ar.GuidanceAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverageDomeTest {

    @Test
    fun `tracks 36 spherical sectors accurately`() {
        val dome = CoverageDome(azimuthBins = 12, elevationRings = 3)
        assertEquals(36, dome.totalSectors)
        assertEquals(0, dome.capturedCount())

        val center = floatArrayOf(0f, 0f, 0f)
        val cam1 = floatArrayOf(0.5f, 0.05f, 0f) // low elevation, 0 deg azimuth
        val s1 = dome.getSectorForCamera(cam1, center)
        assertTrue(s1 in 0 until 12)
        assertFalse(dome.isSectorCaptured(s1))

        dome.markSectorCaptured(s1)
        assertTrue(dome.isSectorCaptured(s1))
        assertEquals(1, dome.capturedCount())

        val cam2 = floatArrayOf(0f, 0.45f, 0.3f) // high elevation (~56 deg)
        val s2 = dome.getSectorForCamera(cam2, center)
        assertTrue(s2 in 24 until 36)
        dome.markSectorCaptured(s2)
        assertEquals(2, dome.capturedCount())
    }

    @Test
    fun `guides phases in Centro then Basso then Alto order until completion`() {
        val dome = CoverageDome(azimuthBins = 12, elevationRings = 3)
        val center = floatArrayOf(0f, 0f, 0f)
        val midCam = floatArrayOf(0.6f, 0.35f, 0f) // ~30 deg -> ring 1 (Centro)

        // Phase 1 starts at Centro (ring 1)
        val g1 = dome.computeGuidance(midCam, center)
        assertEquals(1, g1.targetRing)
        assertEquals(GuidanceAction.MOVE_RIGHT, g1.action)
        assertTrue(g1.nextTargetSector in 12 until 24)

        // Complete entire Centro (ring 1) -> auto-advances to Phase 2: Basso (ring 0) -> MOVE_DOWN
        for (i in 12 until 24) dome.markSectorCaptured(i)
        val g2 = dome.computeGuidance(midCam, center)
        assertEquals(0, g2.targetRing)
        assertEquals(GuidanceAction.MOVE_DOWN, g2.action)
        assertTrue(g2.nextTargetSector in 0 until 12)

        // Complete entire Basso (ring 0) -> auto-advances to Phase 3: Alto (ring 2) -> MOVE_UP
        for (i in 0 until 12) dome.markSectorCaptured(i)
        val g3 = dome.computeGuidance(midCam, center)
        assertEquals(2, g3.targetRing)
        assertEquals(GuidanceAction.MOVE_UP, g3.action)
        assertTrue(g3.nextTargetSector in 24 until 36)

        // Complete all 36 sectors -> COMPLETE
        for (i in 24 until 36) dome.markSectorCaptured(i)
        assertTrue(dome.isComplete())
        val g4 = dome.computeGuidance(midCam, center)
        assertEquals(GuidanceAction.COMPLETE, g4.action)
    }

    @Test
    fun `keeps active phase locked and reports distance and elevation`() {
        val dome = CoverageDome(azimuthBins = 12, elevationRings = 3)
        val center = floatArrayOf(0f, 0f, 0f)

        // Active phase starts at 1 (Centro: 20..44 deg). If camera is low (~6 deg), guidance calmly asks MOVE_UP
        val lowCam = floatArrayOf(0.6f, 0.06f, 0f)
        val gUp = dome.computeGuidance(lowCam, center)
        assertEquals(1, gUp.targetRing)
        assertEquals(GuidanceAction.MOVE_UP, gUp.action)
        assertTrue(gUp.elevationDeg in 3f..9f)
        assertTrue(gUp.distanceMeters in 0.55f..0.65f)

        // Switching phase manually to 0 (Basso) lets user orbit immediately
        dome.setActiveRing(0)
        val gLow = dome.computeGuidance(lowCam, center)
        assertEquals(0, gLow.targetRing)
        assertTrue(gLow.action == GuidanceAction.MOVE_RIGHT || gLow.action == GuidanceAction.MOVE_LEFT)

        // Too close (< 30cm) or too far (> 140cm) reports explicit distance action
        val closeCam = floatArrayOf(0.20f, 0.05f, 0f)
        assertEquals(GuidanceAction.TOO_CLOSE, dome.computeGuidance(closeCam, center).action)
        val farCam = floatArrayOf(1.60f, 0.30f, 0f)
        assertEquals(GuidanceAction.TOO_FAR, dome.computeGuidance(farCam, center).action)
    }
}
