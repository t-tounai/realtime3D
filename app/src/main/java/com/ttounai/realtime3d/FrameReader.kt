package com.ttounai.realtime3d

import androidx.camera.core.ImageProxy

/** カメラの1コマを、正しい向きの SIZE x SIZE のRGB画像に直す。 */
class FrameReader {
    val rgb = ByteArray(DepthEngine.SIZE * DepthEngine.SIZE * 3)
    var portrait = true
        private set
    private var source = ByteArray(0)

    fun read(image: ImageProxy) {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        if (source.size < buffer.remaining()) source = ByteArray(buffer.remaining())
        buffer.get(source, 0, buffer.remaining())
        convert(image.width, image.height, plane.rowStride, plane.pixelStride, image.imageInfo.rotationDegrees)
    }

    /** 動作確認用: 写真を1コマとして読む。 */
    fun read(bitmap: android.graphics.Bitmap) {
        val buffer = java.nio.ByteBuffer.allocate(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(buffer)
        source = buffer.array()
        convert(bitmap.width, bitmap.height, bitmap.rowBytes, 4, 0)
    }

    private fun convert(width: Int, height: Int, rowStride: Int, pixelStride: Int, rotation: Int) {
        val size = DepthEngine.SIZE
        val turned = rotation == 90 || rotation == 270
        portrait = if (turned) width > height else height > width
        var o = 0
        for (y in 0 until size) {
            val v = (y + 0.5f) / size
            for (x in 0 until size) {
                val u = (x + 0.5f) / size
                // 正しい向きでの位置(u,v)が、元の画像のどこにあたるか
                val su: Float
                val sv: Float
                when (rotation) {
                    90 -> { su = v; sv = 1f - u }
                    180 -> { su = 1f - u; sv = 1f - v }
                    270 -> { su = 1f - v; sv = u }
                    else -> { su = u; sv = v }
                }
                val px = (su * width - 0.5f).coerceIn(0f, width - 1.001f)
                val py = (sv * height - 0.5f).coerceIn(0f, height - 1.001f)
                val ix = px.toInt()
                val iy = py.toInt()
                val fx = ((px - ix) * 256).toInt()
                val fy = ((py - iy) * 256).toInt()
                val a = iy * rowStride + ix * pixelStride
                val b = a + rowStride
                for (c in 0..2) {
                    val top = (source[a + c].toInt() and 255) * (256 - fx) + (source[a + pixelStride + c].toInt() and 255) * fx
                    val bottom = (source[b + c].toInt() and 255) * (256 - fx) + (source[b + pixelStride + c].toInt() and 255) * fx
                    rgb[o++] = ((top * (256 - fy) + bottom * fy) shr 16).toByte()
                }
            }
        }
    }
}
