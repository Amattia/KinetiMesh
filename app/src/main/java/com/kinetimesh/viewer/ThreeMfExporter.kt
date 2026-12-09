package com.kinetimesh.viewer

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports a binary STL file (millimeters) to a valid .3mf archive
 * compatible with Bambu Studio, PrusaSlicer, and UltiMaker Cura.
 */
object ThreeMfExporter {

    fun exportStlTo3mf(stlFile: File, out3mfFile: File): Boolean {
        if (!stlFile.exists() || stlFile.length() < 84) return false
        val allBytes = stlFile.readBytes()
        val bb = ByteBuffer.wrap(allBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(80)
        val numTris = bb.int
        if (numTris <= 0 || numTris > 2_000_000 || allBytes.size < 84 + numTris * 50) return false

        val vertMap = HashMap<Long, Int>(numTris)
        val vertices = ArrayList<FloatArray>(numTris)
        val triangles = ArrayList<IntArray>(numTris)

        fun quantKey(x: Float, y: Float, z: Float): Long {
            val qx = (x * 1000f).toLong() and 0x1FFFFFL
            val qy = (y * 1000f).toLong() and 0x1FFFFFL
            val qz = (z * 1000f).toLong() and 0x1FFFFFL
            return (qx shl 42) or (qy shl 21) or qz
        }

        for (i in 0 until numTris) {
            bb.float; bb.float; bb.float // skip face normal
            val tri = IntArray(3)
            for (k in 0 until 3) {
                val x = bb.float
                val y = bb.float
                val z = bb.float
                val key = quantKey(x, y, z)
                val idx = vertMap[key]
                if (idx != null) {
                    tri[k] = idx
                } else {
                    val newIdx = vertices.size
                    vertices.add(floatArrayOf(x, y, z))
                    vertMap[key] = newIdx
                    tri[k] = newIdx
                }
            }
            bb.short
            if (tri[0] != tri[1] && tri[1] != tri[2] && tri[2] != tri[0]) {
                triangles.add(tri)
            }
        }

        val contentTypes = """<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/>
</Types>"""

        val rels = """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Target="/3D/3dmodel.model" Id="rel0" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/>
</Relationships>"""

        val modelHeader = """<?xml version="1.0" encoding="UTF-8"?>
<model unit="millimeter" xml:lang="en-US" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02">
  <resources>
    <object id="1" type="model">
      <mesh>
        <vertices>
"""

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
            for (v in vertices) {
                writer.write(String.format(Locale.US, "          <vertex x=\"%.4f\" y=\"%.4f\" z=\"%.4f\"/>\n", v[0], v[1], v[2]))
            }
            writer.write("        </vertices>\n        <triangles>\n")
            for (t in triangles) {
                writer.write("          <triangle v1=\"${t[0]}\" v2=\"${t[1]}\" v3=\"${t[2]}\"/>\n")
            }
            writer.write("        </triangles>\n      </mesh>\n    </object>\n  </resources>\n  <build>\n    <item objectid=\"1\"/>\n  </build>\n</model>\n")
            writer.flush()
            zos.closeEntry()
        }

        return out3mfFile.exists() && out3mfFile.length() > 0
    }
}
