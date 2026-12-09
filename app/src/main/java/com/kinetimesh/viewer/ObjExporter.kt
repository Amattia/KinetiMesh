package com.kinetimesh.viewer

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Exports a binary STL file (millimeters) to a Wavefront .obj mesh
 * with deduplicated vertices for Blender / CAD software.
 */
object ObjExporter {

    fun exportStlToObj(stlFile: File, outObjFile: File): Boolean {
        if (!stlFile.exists() || stlFile.length() < 84) return false
        val allBytes = stlFile.readBytes()
        val bb = ByteBuffer.wrap(allBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(80)
        val numTris = bb.int
        if (numTris <= 0 || numTris > 2_000_000 || allBytes.size < 84 + numTris * 50) return false

        data class VKey(val x: Int, val y: Int, val z: Int)
        val vertMap = HashMap<VKey, Int>(numTris)
        val vertices = ArrayList<FloatArray>(numTris)
        val faces = ArrayList<IntArray>(numTris)

        for (i in 0 until numTris) {
            bb.float; bb.float; bb.float
            val tri = IntArray(3)
            for (k in 0 until 3) {
                val x = bb.float
                val y = bb.float
                val z = bb.float
                val key = VKey((x * 1000f).toInt(), (y * 1000f).toInt(), (z * 1000f).toInt())
                val idx = vertMap[key]
                if (idx != null) {
                    tri[k] = idx
                } else {
                    val newIdx = vertices.size + 1 // OBJ is 1-indexed
                    vertices.add(floatArrayOf(x, y, z))
                    vertMap[key] = newIdx
                    tri[k] = newIdx
                }
            }
            bb.short
            if (tri[0] != tri[1] && tri[1] != tri[2] && tri[2] != tri[0]) {
                faces.add(tri)
            }
        }

        outObjFile.bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("# KinetiMesh Wavefront OBJ (units: mm)\n")
            for (v in vertices) {
                w.write(String.format(Locale.US, "v %.4f %.4f %.4f\n", v[0], v[1], v[2]))
            }
            for (f in faces) {
                w.write("f ${f[0]} ${f[1]} ${f[2]}\n")
            }
        }
        return outObjFile.exists() && outObjFile.length() > 0
    }
}
