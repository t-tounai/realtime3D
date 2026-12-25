package com.ttounai.realtime3d

import kotlin.math.abs

/**
 * 記録した1コマ。座標はカメラの画像そのまま(回転前)の向き。
 * pose: カメラ座標 → 部屋の座標 への変換(4x4、列ごとの並び)。カメラは -Z を向く。
 */
class ScanFrame(
    val focalX: Float,
    val focalY: Float,
    val centerX: Float,
    val centerY: Float,
    val pose: FloatArray,
    /** AIの奥行き。近いほど大きい相対値 */
    near: FloatArray,
    val color: ByteArray,
    /** ARCoreの奥行き(m)。0 は不明 */
    val reference: FloatArray,
    /** 画像の鮮明さ。ぶれるほど小さい */
    val sharpness: Float,
    /** 同じ模様を探すための白黒画像 */
    val gray: ByteArray
) {
    companion object {
        const val WIDTH = 512
        const val HEIGHT = 384
        const val GRAY_WIDTH = 640
        const val GRAY_HEIGHT = 480
        const val REF_WIDTH = 128
        const val REF_HEIGHT = 96
        /** 場所ごとの細かい補正の数 */
        const val FIX_WIDTH = 8
        const val FIX_HEIGHT = 6

        /**
         * 1点となりとの差が、4点となりとの差に比べてどれだけ残っているか。
         * ぶれると細かい差だけが減るので、映っている物の違いに左右されにくい。
         * 横と縦のうち、ぶれている方向(小さいほう)の値を返す。
         */
        fun measureSharpness(rgba: ByteArray, width: Int, height: Int): Float {
            val row = width * 4
            var result = Float.MAX_VALUE
            for (step in intArrayOf(4, row)) {
                var small = 0L
                var large = 0L
                for (y in 4 until height - 4 step 3) {
                    for (x in 4 until width - 4 step 3) {
                        // 緑は明るさに最も近い
                        val i = y * row + x * 4 + 1
                        small += abs((rgba[i + step].toInt() and 255) - (rgba[i - step].toInt() and 255))
                        large += abs((rgba[i + step * 4].toInt() and 255) - (rgba[i - step * 4].toInt() and 255))
                    }
                }
                if (large > 0) result = minOf(result, small.toFloat() / large)
            }
            return if (result == Float.MAX_VALUE) 0f else result
        }
    }

    // メモリを減らすため、奥行きは16ビットの整数で持つ
    val nearLow: Float
    val nearStep: Float
    private val nearCodes: ShortArray

    init {
        var low = Float.MAX_VALUE
        var high = -Float.MAX_VALUE
        for (value in near) {
            if (value < low) low = value
            if (value > high) high = value
        }
        nearLow = low
        nearStep = maxOf((high - low) / 65535f, 1e-9f)
        nearCodes = ShortArray(near.size) { ((near[it] - nearLow) / nearStep + 0.5f).toInt().coerceIn(0, 65535).toShort() }
    }

    /** 0〜65535。nearLow + 値 * nearStep で元に戻る */
    fun nearCode(index: Int): Int = nearCodes[index].toInt() and 0xFFFF

    fun nearAt(index: Int): Float = nearLow + nearCode(index) * nearStep

    // 1 / 距離 = (scale * near + offset) * (場所ごとの補正)
    var scale = 0f
    var offset = 0f
    val fix = FloatArray(FIX_WIDTH * FIX_HEIGHT)
    var usable = false

    /** 画素の間の位置(画素の中央が0.5)での値 */
    fun nearBetween(x: Float, y: Float): Float {
        val px = (x - 0.5f).coerceIn(0f, WIDTH - 1.001f)
        val py = (y - 0.5f).coerceIn(0f, HEIGHT - 1.001f)
        val ix = px.toInt()
        val iy = py.toInt()
        val tx = px - ix
        val ty = py - iy
        val i = iy * WIDTH + ix
        val top = nearAt(i) * (1 - tx) + nearAt(i + 1) * tx
        val bottom = nearAt(i + WIDTH) * (1 - tx) + nearAt(i + WIDTH + 1) * tx
        return top * (1 - ty) + bottom * ty
    }

    /** 距離(m)。求められないときは 0 */
    fun depthAt(x: Int, y: Int): Float {
        val inverse = (scale * nearAt(y * WIDTH + x) + offset) * (1f + fixAt(x, y))
        return if (inverse > 0.02f) 1f / inverse else 0f
    }

    fun fixAt(x: Int, y: Int): Float {
        val fx = ((x + 0.5f) / WIDTH * FIX_WIDTH - 0.5f).coerceIn(0f, FIX_WIDTH - 1.001f)
        val fy = ((y + 0.5f) / HEIGHT * FIX_HEIGHT - 0.5f).coerceIn(0f, FIX_HEIGHT - 1.001f)
        val ix = fx.toInt()
        val iy = fy.toInt()
        val tx = fx - ix
        val ty = fy - iy
        val i = iy * FIX_WIDTH + ix
        val top = fix[i] * (1 - tx) + fix[i + 1] * tx
        val bottom = fix[i + FIX_WIDTH] * (1 - tx) + fix[i + FIX_WIDTH + 1] * tx
        return top * (1 - ty) + bottom * ty
    }
}
