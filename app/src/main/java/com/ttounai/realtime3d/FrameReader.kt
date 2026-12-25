package com.ttounai.realtime3d

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** カメラの1コマを、正しい向きの SIZE x SIZE のRGB画像に直す。 */
class FrameReader {
    val rgb = ByteArray(DepthEngine.SIZE * DepthEngine.SIZE * 3)
    var portrait = true
        private set
    private var source = ByteArray(0)
    private var sourceWidth = 0
    private var sourceHeight = 0

    /** 直前に読んだARCoreのカメラ画像(回転前)の鮮明さ */
    fun sharpness(): Float = ScanFrame.measureSharpness(source, sourceWidth, sourceHeight)

    /** 直前に読んだARCoreのカメラ画像(回転前)をJPEGにする。 */
    fun jpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(sourceWidth, sourceHeight, Bitmap.Config.ARGB_8888)
        bitmap.setHasAlpha(false)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(source, 0, sourceWidth * sourceHeight * 4))
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** 直前に読んだARCoreのカメラ画像(回転前)を、模様を探すための白黒画像にする。 */
    fun sensorGray(width: Int, height: Int): ByteArray {
        val color = sensorColor(width, height)
        return ByteArray(width * height) { i ->
            val r = color[i * 3].toInt() and 255
            val g = color[i * 3 + 1].toInt() and 255
            val b = color[i * 3 + 2].toInt() and 255
            ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
    }

    /** 直前に読んだARCoreのカメラ画像(回転前)を、合成で使う大きさのRGBにする。 */
    fun sensorColor(width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height * 3)
        for (y in 0 until height) {
            val sy = ((y + 0.5f) * sourceHeight / height - 0.5f).coerceIn(0f, sourceHeight - 1.001f)
            val iy = sy.toInt()
            val ty = sy - iy
            for (x in 0 until width) {
                val sx = ((x + 0.5f) * sourceWidth / width - 0.5f).coerceIn(0f, sourceWidth - 1.001f)
                val ix = sx.toInt()
                val tx = sx - ix
                val i = (iy * sourceWidth + ix) * 4
                val j = i + sourceWidth * 4
                for (c in 0..2) {
                    val top = (source[i + c].toInt() and 255) * (1 - tx) + (source[i + 4 + c].toInt() and 255) * tx
                    val bottom = (source[j + c].toInt() and 255) * (1 - tx) + (source[j + 4 + c].toInt() and 255) * tx
                    out[(y * width + x) * 3 + c] = (top * (1 - ty) + bottom * ty + 0.5f).toInt().toByte()
                }
            }
        }
        return out
    }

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
        sourceWidth = w
        sourceHeight = h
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
