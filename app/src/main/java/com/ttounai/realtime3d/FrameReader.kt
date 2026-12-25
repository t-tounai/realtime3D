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

    /** ARCoreのカメラ画像(YUV)を読む。rotation: 正しい向きにする回転角 */
    fun read(image: android.media.Image, rotation: Int) {
        val w = image.width
        val h = image.height
        if (source.size != w * h * 4) source = ByteArray(w * h * 4)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yRow = ByteArray(w)
        val uRow = ByteArray((w / 2 - 1) * uPlane.pixelStride + 1)
        val vRow = ByteArray((w / 2 - 1) * vPlane.pixelStride + 1)
        val yBuffer = yPlane.buffer.duplicate()
        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()
        var o = 0
        for (y in 0 until h) {
            yBuffer.position(y * yPlane.rowStride)
            yBuffer.get(yRow)
            if (y % 2 == 0) {
                uBuffer.position(y / 2 * uPlane.rowStride)
                uBuffer.get(uRow)
                vBuffer.position(y / 2 * vPlane.rowStride)
                vBuffer.get(vRow)
            }
            for (x in 0 until w) {
                val light = (yRow[x].toInt() and 255) shl 10
                val u = (uRow[x / 2 * uPlane.pixelStride].toInt() and 255) - 128
                val v = (vRow[x / 2 * vPlane.pixelStride].toInt() and 255) - 128
                source[o] = ((light + 1436 * v) shr 10).coerceIn(0, 255).toByte()
                source[o + 1] = ((light - 352 * u - 731 * v) shr 10).coerceIn(0, 255).toByte()
                source[o + 2] = ((light + 1815 * u) shr 10).coerceIn(0, 255).toByte()
                o += 4
            }
        }
        convert(w, h, w * 4, 4, rotation)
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
