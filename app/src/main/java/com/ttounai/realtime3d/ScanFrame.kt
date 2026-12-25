package com.ttounai.realtime3d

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
    val near: FloatArray,
    val color: ByteArray,
    /** ARCoreの奥行き(m)。0 は不明 */
    val reference: FloatArray
) {
    companion object {
        const val WIDTH = 256
        const val HEIGHT = 192
        const val REF_WIDTH = 64
        const val REF_HEIGHT = 48
        /** 場所ごとの細かい補正の数 */
        const val FIX_WIDTH = 8
        const val FIX_HEIGHT = 6
    }

    // 1 / 距離 = (scale * near + offset) * (場所ごとの補正)
    var scale = 0f
    var offset = 0f
    val fix = FloatArray(FIX_WIDTH * FIX_HEIGHT)
    var usable = false

    /** 距離(m)。求められないときは 0 */
    fun depthAt(x: Int, y: Int): Float {
        val inverse = (scale * near[y * WIDTH + x] + offset) * (1f + fixAt(x, y))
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
