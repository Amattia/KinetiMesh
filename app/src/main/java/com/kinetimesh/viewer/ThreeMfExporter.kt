package com.kinetimesh.viewer

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/**
 * Exports a binary STL file (millimeters) to a valid .3mf archive
 * compatible with Bambu Studio, PrusaSlicer, and UltiMaker Cura.
 * If captured .rgb frames & scan_meta.txt are present, embeds per-vertex
 * 3MF ColorGroup properties for multi-color 3D printing.
 */
object ThreeMfExporter {

    private data class RgbFrame(
        val w: Int,
        val h: Int,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float,
        val rCw: FloatArray,
        val tCw: FloatArray,
        val rgb: ByteArray
    )

    private data class ColorMeta(
        val originX: Float,
        val originY: Float,
        val originZ: Float,
        val scaleMm: Float,
        val frames: List<RgbFrame>
    )

    private fun loadColorFrames(scanDir: File?): ColorMeta? {
        if (scanDir == null || !scanDir.exists()) return null
        val meta = File(scanDir, "scan_meta.txt")
        if (!meta.exists()) return null

        val objCenter = floatArrayOf(0f, 0f, 0f)
        var basePlaneY = 0f
        var meshOrigin: FloatArray? = null
        var scaleMm = 1000f
        val frames = ArrayList<RgbFrame>()

        for (line in meta.readLines()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.isEmpty()) continue
            when (parts[0]) {
                "object_center" -> if (parts.size >= 4) {
                    objCenter[0] = parts[1].toFloat(); objCenter[1] = parts[2].toFloat(); objCenter[2] = parts[3].toFloat()
                }
                "base_plane_y" -> if (parts.size >= 2) {
                    basePlaneY = parts[1].toFloat()
                }
                "mesh_world_origin" -> if (parts.size >= 5) {
                    meshOrigin = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                    scaleMm = parts[4].toFloat().coerceAtLeast(10f)
                }
                "frame" -> if (parts.size >= 20) {
                    val idx = parts[1].toInt()
                    val rgbFile = File(scanDir, String.format(Locale.US, "frame_%04d.rgb", idx))
                    if (!rgbFile.exists()) continue
                    val raw = rgbFile.readBytes()
                    if (raw.size < 4) continue
                    val rw = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                    val rh = ((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)
                    if (raw.size < 4 + rw * rh * 3) continue

                    val origW = parts[2].toFloat()
                    val origH = parts[3].toFloat()
                    val sx = rw / origW
                    val sy = rh / origH
                    val fx = parts[4].toFloat() * sx
                    val fy = parts[5].toFloat() * sy
                    val cx = parts[6].toFloat() * sx
                    val cy = parts[7].toFloat() * sy
                    val rCw = FloatArray(9) { k -> parts[8 + k].toFloat() }
                    val tCw = floatArrayOf(parts[17].toFloat(), parts[18].toFloat(), parts[19].toFloat())
                    frames.add(RgbFrame(rw, rh, fx, fy, cx, cy, rCw, tCw, raw.copyOfRange(4, 4 + rw * rh * 3)))
                }
            }
        }
        if (frames.isEmpty()) return null
        val ox = meshOrigin?.get(0) ?: objCenter[0]
        val oy = meshOrigin?.get(1) ?: basePlaneY
        val oz = meshOrigin?.get(2) ?: objCenter[2]
        return ColorMeta(ox, oy, oz, scaleMm, frames)
    }

    private fun sampleVertexHexColor(
        vxMm: Float, vyMm: Float, vzMm: Float,
        nxMm: Float, nyMm: Float, nzMm: Float,
        meta: ColorMeta
    ): String {
        val invScale = 1.0f / meta.scaleMm
        // Exact inverse of prepareMeshFor3DPrinting: p_mm = (wx*s - cx, -wz*s - cy, wy*s - minZ)
        val wx = meta.originX + vxMm * invScale
        val wy = meta.originY + vzMm * invScale
        val wz = meta.originZ - vyMm * invScale

        // Convert Z-up STL vertex normal (nx, ny, nz) back to ARCore Y-up world normal (wxN, wyN, wzN)
        val nLen = kotlin.math.sqrt(nxMm * nxMm + nyMm * nyMm + nzMm * nzMm)
        val hasNormal = nLen > 1e-4f
        val wxN = if (hasNormal) nxMm / nLen else 0f
        val wyN = if (hasNormal) nzMm / nLen else 0f
        val wzN = if (hasNormal) -nyMm / nLen else 0f

        var bestScore = -1f
        var bestR = 190; var bestG = 210; var bestB = 225

        for (f in meta.frames) {
            val dx = wx - f.tCw[0]
            val dy = wy - f.tCw[1]
            val dz = wz - f.tCw[2]
            if (hasNormal) {
                val dist = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-4f)
                // View direction from surface vertex toward camera must align with outward normal!
                val facing = -(dx * wxN + dy * wyN + dz * wzN) / dist
                if (facing < 0.15f) continue
                val cx = f.rCw[0] * dx + f.rCw[3] * dy + f.rCw[6] * dz
                val cy = f.rCw[1] * dx + f.rCw[4] * dy + f.rCw[7] * dz
                val cz = f.rCw[2] * dx + f.rCw[5] * dy + f.rCw[8] * dz
                if (cz <= 0.05f) continue
                val u = (f.fx * (cx / cz) + f.cx).roundToInt()
                val v = (f.fy * (cy / cz) + f.cy).roundToInt()
                val score = facing / (cz + 0.15f)
                if (u in 1 until f.w - 1 && v in 1 until f.h - 1 && score > bestScore) {
                    bestScore = score
                    val off = (v * f.w + u) * 3
                    bestR = (f.rgb[off].toInt() and 0xF8)
                    bestG = (f.rgb[off + 1].toInt() and 0xF8)
                    bestB = (f.rgb[off + 2].toInt() and 0xF8)
                }
            } else {
                val cx = f.rCw[0] * dx + f.rCw[3] * dy + f.rCw[6] * dz
                val cy = f.rCw[1] * dx + f.rCw[4] * dy + f.rCw[7] * dz
                val cz = f.rCw[2] * dx + f.rCw[5] * dy + f.rCw[8] * dz
                if (cz <= 0.05f) continue
                val u = (f.fx * (cx / cz) + f.cx).roundToInt()
                val v = (f.fy * (cy / cz) + f.cy).roundToInt()
                val score = 1f / (cz + 0.15f)
                if (u in 1 until f.w - 1 && v in 1 until f.h - 1 && score > bestScore) {
                    bestScore = score
                    val off = (v * f.w + u) * 3
                    bestR = (f.rgb[off].toInt() and 0xF8)
                    bestG = (f.rgb[off + 1].toInt() and 0xF8)
                    bestB = (f.rgb[off + 2].toInt() and 0xF8)
                }
            }
        }
        return String.format(Locale.US, "#%02X%02X%02XFF", bestR, bestG, bestB)
    }

    fun exportStlTo3mf(stlFile: File, out3mfFile: File): Boolean {
        if (!stlFile.exists() || stlFile.length() < 84) return false
        val allBytes = stlFile.readBytes()
        val bb = ByteBuffer.wrap(allBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(80)
        val numTris = bb.int
        if (numTris <= 0 || numTris > 2_000_000 || allBytes.size < 84 + numTris * 50) return false

        data class VKey(val x: Int, val y: Int, val z: Int)
        val vertMap = HashMap<VKey, Int>(numTris)
        val vertices = ArrayList<FloatArray>(numTris)
        val triangles = ArrayList<IntArray>(numTris)

        val vertNormals = ArrayList<FloatArray>(numTris)

        fun quantKey(x: Float, y: Float, z: Float): VKey {
            return VKey((x * 1000f).toInt(), (y * 1000f).toInt(), (z * 1000f).toInt())
        }

        for (i in 0 until numTris) {
            val fnx = bb.float; val fny = bb.float; val fnz = bb.float
            val tri = IntArray(3)
            for (k in 0 until 3) {
                val x = bb.float
                val y = bb.float
                val z = bb.float
                val key = quantKey(x, y, z)
                val idx = vertMap[key]
                if (idx != null) {
                    tri[k] = idx
                    val vn = vertNormals[idx]
                    vn[0] += fnx; vn[1] += fny; vn[2] += fnz
                } else {
                    val newIdx = vertices.size
                    vertices.add(floatArrayOf(x, y, z))
                    vertNormals.add(floatArrayOf(fnx, fny, fnz))
                    vertMap[key] = newIdx
                    tri[k] = newIdx
                }
            }
            bb.short
            if (tri[0] != tri[1] && tri[1] != tri[2] && tri[2] != tri[0]) {
                triangles.add(tri)
            }
        }

        val colorData = loadColorFrames(stlFile.parentFile)
        val palette = LinkedHashMap<String, Int>()
        val vertexColorIndices = if (colorData != null) {
            IntArray(vertices.size) { vi ->
                val v = vertices[vi]
                val n = vertNormals[vi]
                val hex = sampleVertexHexColor(v[0], v[1], v[2], n[0], n[1], n[2], colorData)
                palette.getOrPut(hex) { palette.size }
            }
        } else null

        val contentTypes = """<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/>
</Types>"""

        val rels = """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Target="/3D/3dmodel.model" Id="rel0" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/>
</Relationships>"""

        val modelHeader = if (vertexColorIndices != null) {
            """<?xml version="1.0" encoding="UTF-8"?>
<model unit="millimeter" xml:lang="en-US" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02" xmlns:m="http://schemas.microsoft.com/3dmanufacturing/material/2015/02">
  <resources>
    <m:colorgroup id="2">
"""
        } else {
            """<?xml version="1.0" encoding="UTF-8"?>
<model unit="millimeter" xml:lang="en-US" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">
  <resources>
"""
        }

        ZipOutputStream(FileOutputStream(out3mfFile)).use { zos ->
            zos.putNextEntry(ZipEntry("[Content_Types].xml"))
            zos.write(contentTypes.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("_rels/.rels"))
            zos.write(rels.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("3D/3dmodel.model"))
            val writer = zos.bufferedWriter(Charsets.UTF_8)
            writer.write(modelHeader)
            if (vertexColorIndices != null) {
                for (hex in palette.keys) {
                    writer.write("      <m:color color=\"$hex\"/>\n")
                }
                writer.write("    </m:colorgroup>\n")
            }
            writer.write("    <object id=\"1\" type=\"model\">\n      <mesh>\n        <vertices>\n")
            for (v in vertices) {
                writer.write(String.format(Locale.US, "          <vertex x=\"%.4f\" y=\"%.4f\" z=\"%.4f\"/>\n", v[0], v[1], v[2]))
            }
            writer.write("        </vertices>\n        <triangles>\n")
            for (t in triangles) {
                if (vertexColorIndices != null) {
                    val c0 = vertexColorIndices[t[0]]
                    val c1 = vertexColorIndices[t[1]]
                    val c2 = vertexColorIndices[t[2]]
                    writer.write("          <triangle v1=\"${t[0]}\" v2=\"${t[1]}\" v3=\"${t[2]}\" pid=\"2\" p1=\"$c0\" p2=\"$c1\" p3=\"$c2\"/>\n")
                } else {
                    writer.write("          <triangle v1=\"${t[0]}\" v2=\"${t[1]}\" v3=\"${t[2]}\"/>\n")
                }
            }
            writer.write("        </triangles>\n      </mesh>\n    </object>\n  </resources>\n  <build>\n    <item objectid=\"1\"/>\n  </build>\n</model>\n")
            writer.flush()
            zos.closeEntry()
        }

        return out3mfFile.exists() && out3mfFile.length() > 0
    }
}
