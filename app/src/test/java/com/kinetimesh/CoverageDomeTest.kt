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
    fun `computes directional guidance across rings until completion`() {
        val dome = CoverageDome(azimuthBins = 12, elevationRings = 3)
        val center = floatArrayOf(0f, 0f, 0f)
        val lowCam = floatArrayOf(0.5f, 0.05f, 0f) // ring 0

        // Initially recommends moving right along ring 0
        val g1 = dome.computeGuidance(lowCam, center)
        assertEquals(0, g1.currentRing)
        assertEquals(GuidanceAction.MOVE_RIGHT, g1.action)
        assertTrue(g1.nextTargetSector in 0 until 12)

        // Complete entire ring 0 -> should tell user to raise device (MOVE_UP)
        for (i in 0 until 12) dome.markSectorCaptured(i)
        val g2 = dome.computeGuidance(lowCam, center)
        assertEquals(GuidanceAction.MOVE_UP, g2.action)
        assertTrue(g2.nextTargetSector in 12 until 24)

        // Complete all 36 sectors -> COMPLETE
        for (i in 12 until 36) dome.markSectorCaptured(i)
        assertTrue(dome.isComplete())
        val g3 = dome.computeGuidance(lowCam, center)
        assertEquals(GuidanceAction.COMPLETE, g3.action)
    }

    @Test
    fun `keeps active phase locked and reports distance and elevation`() {
        val dome = CoverageDome(azimuthBins = 12, elevationRings = 3)
        val center = floatArrayOf(0f, 0f, 0f)

        // Active phase starts at 0 (Low: 0..20 deg). If camera is at 30 deg, guidance calmly asks MOVE_DOWN
        val midCam = floatArrayOf(0.6f, 0.35f, 0f) // ~30 deg, dist ~0.69m
        val gDown = dome.computeGuidance(midCam, center)
        assertEquals(0, gDown.targetRing)
        assertEquals(GuidanceAction.MOVE_DOWN, gDown.action)
        assertTrue(gDown.elevationDeg in 25f..35f)
        assertTrue(gDown.distanceMeters in 0.65f..0.75f)

        // Switching phase manually to 1 (Mid) lets user orbit immediately
        dome.setActiveRing(1)
        val gMid = dome.computeGuidance(midCam, center)
        assertEquals(1, gMid.targetRing)
        assertTrue(gMid.action == GuidanceAction.MOVE_RIGHT || gMid.action == GuidanceAction.MOVE_LEFT)

        // Too close (< 30cm) or too far (> 140cm) reports explicit distance action
        val closeCam = floatArrayOf(0.20f, 0.05f, 0f)
        assertEquals(GuidanceAction.TOO_CLOSE, dome.computeGuidance(closeCam, center).action)
        val farCam = floatArrayOf(1.60f, 0.30f, 0f)
        assertEquals(GuidanceAction.TOO_FAR, dome.computeGuidance(farCam, center).action)
    }
}
