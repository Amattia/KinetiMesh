package com.kinetimesh

import com.kinetimesh.ar.CoverageDome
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
}
