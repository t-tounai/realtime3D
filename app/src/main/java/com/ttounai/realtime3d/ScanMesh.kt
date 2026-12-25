package com.ttounai.realtime3d

import java.io.File
import java.nio.ByteBuffer

/** 合成した3D。位置と向きは1点につき3つ、色はRGBの3つずつ並ぶ。単位はメートル。 */
class ScanMesh(
    val positions: FloatArray,
    val normals: FloatArray,
    val colors: ByteArray,
    val triangles: IntArray,
    /** 線の間隔(m) */
    val lineSpacing: Float,
    /** 記録中のカメラの平均位置。最初にこの方向から見る。 */
    val viewFrom: FloatArray
) {
    val pointCount: Int
        get() = positions.size / 3

    fun save(file: File) {
        val buffer = ByteBuffer.allocate(
            4 * 7 + positions.size * 4 + normals.size * 4 + colors.size + triangles.size * 4
        )
        buffer.putInt(MARK).putInt(pointCount).putInt(triangles.size).putFloat(lineSpacing)
        for (v in viewFrom) buffer.putFloat(v)
        for (v in positions) buffer.putFloat(v)
        for (v in normals) buffer.putFloat(v)
        buffer.put(colors)
        for (v in triangles) buffer.putInt(v)
        // 途中で終わっても壊れたファイルが残らないよう、別名で書いてから置き換える
        val temporary = File(file.path + ".tmp")
        temporary.writeBytes(buffer.array())
        temporary.renameTo(file)
    }

    companion object {
        private const val MARK = 0x52334431

        fun load(file: File): ScanMesh {
            val buffer = ByteBuffer.wrap(file.readBytes())
            if (buffer.int != MARK) throw IllegalStateException("対応していないファイル")
            val points = buffer.int
            val indexCount = buffer.int
            val spacing = buffer.float
            val viewFrom = FloatArray(3) { buffer.float }
            val positions = FloatArray(points * 3) { buffer.float }
            val normals = FloatArray(points * 3) { buffer.float }
            val colors = ByteArray(points * 3)
            buffer.get(colors)
            val triangles = IntArray(indexCount) { buffer.int }
            return ScanMesh(positions, normals, colors, triangles, spacing, viewFrom)
        }
    }
}
