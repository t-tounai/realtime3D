package com.ttounai.realtime3d

import kotlin.math.abs

/**
 * AIの奥行きは1コマごとに基準が変わり、そのままだと線が揺れる。
 * 基準をそろえたうえで、変化の小さい場所ほど強く時間方向にならす。
 */
class DepthStabilizer {
    /** 0(遠い)〜1(近い)にそろえた奥行き */
    var map = FloatArray(0)
        private set
    var width = 0
        private set
    var height = 0
        private set

    /** 0 = ならさない、1 = 最も強くならす */
    @Volatile
    var strength = 0.7f

    private var low = 0f
    private var high = 1f

    fun update(result: DepthResult, portrait: Boolean) {
        val w = if (portrait) 120 else 160
        val h = if (portrait) 160 else 120
        val small = shrink(result, w, h)

        val sorted = small.copyOf()
        sorted.sort()
        val newLow = sorted[sorted.size * 2 / 100]
        val newHigh = maxOf(sorted[sorted.size * 98 / 100], newLow + 0.001f)

        val restart = w != width || h != height
        if (restart) {
            width = w
            height = h
            map = FloatArray(w * h)
            low = newLow
            high = newHigh
        } else {
            // 場面が大きく変わったときだけ、基準を速く追いかける
            val jump = (abs(newLow - low) + abs(newHigh - high)) / (high - low)
            val speed = if (jump > 0.5f) 0.5f else 1f - 0.9f * strength
            low += (newLow - low) * speed
            high += (newHigh - high) * speed
        }

        val slow = 1f - 0.93f * strength
        val fast = 1f - 0.25f * strength
        for (i in map.indices) {
            val value = ((small[i] - low) / (high - low)).coerceIn(0f, 1.2f)
            if (restart) {
                map[i] = value
            } else {
                val change = value - map[i]
                val t = ((abs(change) - 0.03f) / 0.12f).coerceIn(0f, 1f)
                map[i] += change * (slow + (fast - slow) * t)
            }
        }
    }

    /** 範囲ごとの平均をとって小さくする。 */
    private fun shrink(source: DepthResult, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val y0 = y * source.height / h
            val y1 = maxOf((y + 1) * source.height / h, y0 + 1)
            for (x in 0 until w) {
                val x0 = x * source.width / w
                val x1 = maxOf((x + 1) * source.width / w, x0 + 1)
                var sum = 0f
                for (sy in y0 until y1) {
                    for (sx in x0 until x1) sum += source.values[sy * source.width + sx]
                }
                out[y * w + x] = sum / ((y1 - y0) * (x1 - x0))
            }
        }
        return out
    }
}
