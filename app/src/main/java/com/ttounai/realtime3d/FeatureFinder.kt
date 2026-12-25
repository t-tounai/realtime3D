package com.ttounai.realtime3d

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** 画像の中の目印。1つにつき、位置と、まわりの模様を表す128個の数 */
class Features(val x: FloatArray, val y: FloatArray, val patterns: ByteArray) {
    val count: Int
        get() = x.size
}

/**
 * 模様のはっきりした点を探し、別の角度のコマと見比べられる形にする(SIFT)。
 * 大きさや傾きが変わっても、同じ点なら近い数の並びになる。
 */
class FeatureFinder(private val width: Int, private val height: Int) {
    companion object {
        const val PATTERN = 128
        private const val LAYERS = 3
        private const val SIGMA = 1.6f
        private const val CONTRAST = 0.0035f
        private const val EDGE = 10f
        /** 1か所に集まりすぎないよう、画面を分けて数を制限する */
        private const val CELL = 80
        private const val PER_CELL = 60
    }

    private class Plane(val w: Int, val h: Int) {
        val v = FloatArray(w * h)
    }

    private class Point(
        val octave: Int, val layer: Int, val x: Float, val y: Float, val sigma: Float, val strength: Float
    )

    fun find(gray: ByteArray): Features {
        // 2倍に拡大すると、細かい模様の目印が何倍も見つかる
        var base = blur(toDoublePlane(gray), sqrt(SIGMA * SIGMA - 1f))
        val pyramid = ArrayList<Array<Plane>>()
        val points = ArrayList<Point>()
        var octave = 0
        while (minOf(base.w, base.h) >= 32 && octave < 7) {
            val levels = arrayOfNulls<Plane>(LAYERS + 3)
            levels[0] = base
            val k = 2f.pow(1f / LAYERS)
            for (i in 1 until LAYERS + 3) {
                val before = SIGMA * k.pow(i - 1)
                levels[i] = blur(levels[i - 1]!!, before * sqrt(k * k - 1))
            }
            val ready = levels.requireNoNulls()
            findPoints(ready, octave, points)
            pyramid.add(ready)
            base = halve(ready[LAYERS])
            octave++
        }

        points.sortByDescending { it.strength }
        val columns = (width + CELL - 1) / CELL
        val used = IntArray(columns * ((height + CELL - 1) / CELL))
        val xs = FloatArray(points.size * 2)
        val ys = FloatArray(points.size * 2)
        val patterns = ArrayList<ByteArray>()
        for (point in points) {
            // 縮小した画像で見つけた点は、元の大きさに戻す
            val scale = (1 shl point.octave) / 2f
            val x = (point.x + 0.5f) * scale - 0.5f
            val y = (point.y + 0.5f) * scale - 0.5f
            val cell = (y / CELL).toInt().coerceAtLeast(0) * columns + (x / CELL).toInt().coerceAtLeast(0)
            if (cell >= used.size || used[cell] >= PER_CELL) continue
            used[cell]++
            val plane = pyramid[point.octave][point.layer]
            for (angle in directions(plane, point)) {
                if (patterns.size == xs.size) break
                xs[patterns.size] = x
                ys[patterns.size] = y
                patterns.add(describe(plane, point, angle))
            }
        }
        val all = ByteArray(patterns.size * PATTERN)
        for ((i, pattern) in patterns.withIndex()) pattern.copyInto(all, i * PATTERN)
        return Features(xs.copyOf(patterns.size), ys.copyOf(patterns.size), all)
    }

    /** 縦横2倍の大きさにする。間はなめらかにつなぐ。 */
    private fun toDoublePlane(gray: ByteArray): Plane {
        val out = Plane(width * 2, height * 2)
        for (y in 0 until out.h) {
            val sy = ((y - 0.5f) / 2).coerceIn(0f, height - 1.001f)
            val iy = sy.toInt()
            val ty = sy - iy
            for (x in 0 until out.w) {
                val sx = ((x - 0.5f) / 2).coerceIn(0f, width - 1.001f)
                val ix = sx.toInt()
                val tx = sx - ix
                val i = iy * width + ix
                val top = (gray[i].toInt() and 255) * (1 - tx) + (gray[i + 1].toInt() and 255) * tx
                val bottom = (gray[i + width].toInt() and 255) * (1 - tx) + (gray[i + width + 1].toInt() and 255) * tx
                out.v[y * out.w + x] = (top * (1 - ty) + bottom * ty) / 255f
            }
        }
        return out
    }

    private fun halve(source: Plane): Plane {
        val out = Plane(source.w / 2, source.h / 2)
        for (y in 0 until out.h) for (x in 0 until out.w) {
            // 4点の平均にして、位置が半画素ずれないようにする
            val i = y * 2 * source.w + x * 2
            out.v[y * out.w + x] =
                (source.v[i] + source.v[i + 1] + source.v[i + source.w] + source.v[i + source.w + 1]) / 4
        }
        return out
    }

    private fun blur(source: Plane, sigma: Float): Plane {
        val radius = ceil(sigma * 3f).toInt().coerceAtLeast(1)
        val kernel = FloatArray(radius + 1) { exp(-it * it / (2 * sigma * sigma)) }
        var total = kernel[0]
        for (i in 1..radius) total += kernel[i] * 2
        for (i in kernel.indices) kernel[i] /= total
        val w = source.w
        val h = source.h
        val middle = Plane(w, h)
        val row = FloatArray(w + radius * 2)
        for (y in 0 until h) {
            for (x in row.indices) row[x] = source.v[y * w + (x - radius).coerceIn(0, w - 1)]
            for (x in 0 until w) {
                var sum = row[x + radius] * kernel[0]
                for (r in 1..radius) sum += (row[x + radius - r] + row[x + radius + r]) * kernel[r]
                middle.v[y * w + x] = sum
            }
        }
        val out = Plane(w, h)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) out.v[o + x] = middle.v[o + x] * kernel[0]
            for (r in 1..radius) {
                val up = maxOf(y - r, 0) * w
                val down = minOf(y + r, h - 1) * w
                val weight = kernel[r]
                for (x in 0 until w) out.v[o + x] += (middle.v[up + x] + middle.v[down + x]) * weight
            }
        }
        return out
    }

    /** ぼかし具合の違う画像どうしの差が、まわり26点の中で最大か最小になる点を探す。 */
    private fun findPoints(levels: Array<Plane>, octave: Int, points: ArrayList<Point>) {
        val w = levels[0].w
        val h = levels[0].h
        val d = Array(LAYERS + 2) { i ->
            val a = levels[i].v
            val b = levels[i + 1].v
            FloatArray(w * h) { b[it] - a[it] }
        }
        val border = 6
        for (layer in 1..LAYERS) {
            val now = d[layer]
            for (y in border until h - border) {
                for (x in border until w - border) {
                    val i = y * w + x
                    val value = now[i]
                    if (abs(value) < CONTRAST * 0.5f || !isPeak(d, layer, i, w, value)) continue
                    refine(d, layer, x, y, w, h, octave, border, points)
                }
            }
        }
    }

    private fun isPeak(d: Array<FloatArray>, layer: Int, i: Int, w: Int, value: Float): Boolean {
        for (l in layer - 1..layer + 1) {
            val plane = d[l]
            for (dy in -1..1) for (dx in -1..1) {
                val other = plane[i + dy * w + dx]
                if (if (value > 0) other > value else other < value) return false
            }
        }
        return true
    }

    /** まわりの値に曲面をあてはめ、1画素より細かい位置を求める。 */
    private fun refine(
        d: Array<FloatArray>, startLayer: Int, startX: Int, startY: Int, w: Int, h: Int,
        octave: Int, border: Int, points: ArrayList<Point>
    ) {
        var layer = startLayer
        var x = startX
        var y = startY
        for (round in 0 until 5) {
            val a = d[layer - 1]
            val b = d[layer]
            val c = d[layer + 1]
            val i = y * w + x
            val gx = (b[i + 1] - b[i - 1]) / 2
            val gy = (b[i + w] - b[i - w]) / 2
            val gs = (c[i] - a[i]) / 2
            val xx = b[i + 1] + b[i - 1] - 2 * b[i]
            val yy = b[i + w] + b[i - w] - 2 * b[i]
            val ss = c[i] + a[i] - 2 * b[i]
            val xy = (b[i + w + 1] - b[i + w - 1] - b[i - w + 1] + b[i - w - 1]) / 4
            val xs = (c[i + 1] - c[i - 1] - a[i + 1] + a[i - 1]) / 4
            val ys = (c[i + w] - c[i - w] - a[i + w] + a[i - w]) / 4
            val m = doubleArrayOf(
                xx.toDouble(), xy.toDouble(), xs.toDouble(),
                xy.toDouble(), yy.toDouble(), ys.toDouble(),
                xs.toDouble(), ys.toDouble(), ss.toDouble()
            )
            val move = solve3(m, -gx.toDouble(), -gy.toDouble(), -gs.toDouble()) ?: return
            if (abs(move[0]) < 0.5 && abs(move[1]) < 0.5 && abs(move[2]) < 0.5) {
                val strength = abs(b[i] + 0.5f * (gx * move[0] + gy * move[1] + gs * move[2]).toFloat())
                if (strength < CONTRAST) return
                // 直線の縁は位置が定まらないので使わない
                val trace = xx + yy
                val det = xx * yy - xy * xy
                if (det <= 0 || trace * trace * EDGE >= (EDGE + 1) * (EDGE + 1) * det) return
                val sigma = SIGMA * 2f.pow((layer + move[2].toFloat()) / LAYERS)
                points.add(Point(octave, layer, x + move[0].toFloat(), y + move[1].toFloat(), sigma, strength))
                return
            }
            if (abs(move[0]) > 5 || abs(move[1]) > 5 || abs(move[2]) > 5) return
            x += Math.round(move[0]).toInt()
            y += Math.round(move[1]).toInt()
            layer += Math.round(move[2]).toInt()
            if (layer < 1 || layer > LAYERS || x < border || y < border || x >= w - border || y >= h - border) return
        }
    }

    /** まわりの明暗の向きを集計し、代表の向きを返す(はっきりしないときは複数)。 */
    private fun directions(plane: Plane, point: Point): List<Float> {
        val bins = 36
        val histogram = FloatArray(bins)
        val spread = 1.5f * point.sigma
        val radius = (spread * 3).toInt()
        val cx = Math.round(point.x)
        val cy = Math.round(point.y)
        for (dy in -radius..radius) {
            val y = cy + dy
            if (y < 1 || y >= plane.h - 1) continue
            for (dx in -radius..radius) {
                val x = cx + dx
                if (x < 1 || x >= plane.w - 1) continue
                val i = y * plane.w + x
                val gx = plane.v[i + 1] - plane.v[i - 1]
                val gy = plane.v[i + plane.w] - plane.v[i - plane.w]
                val weight = exp(-(dx * dx + dy * dy) / (2 * spread * spread))
                val bin = Math.round(atan2(gy, gx) / (2 * PI.toFloat()) * bins)
                histogram[Math.floorMod(bin, bins)] += weight * sqrt(gx * gx + gy * gy)
            }
        }
        val smooth = FloatArray(bins) { i ->
            fun at(k: Int) = histogram[Math.floorMod(i + k, bins)]
            (at(-2) + at(2)) / 16 + (at(-1) + at(1)) / 4 + at(0) * 6 / 16
        }
        val highest = smooth.max()
        val result = ArrayList<Float>()
        for (i in 0 until bins) {
            val before = smooth[(i + bins - 1) % bins]
            val after = smooth[(i + 1) % bins]
            if (smooth[i] > before && smooth[i] > after && smooth[i] >= highest * 0.8f) {
                val shift = 0.5f * (before - after) / (before - 2 * smooth[i] + after)
                result.add((i + shift) * 2 * PI.toFloat() / bins)
            }
        }
        return result
    }

    /** まわりを4x4に分け、それぞれの明暗の向きを8方向で集計する。 */
    private fun describe(plane: Plane, point: Point, angle: Float): ByteArray {
        val size = 3f * point.sigma
        val radius = minOf((size * 1.4142f * 2.5f + 0.5f).toInt(), 80)
        val cosA = cos(angle) / size
        val sinA = sin(angle) / size
        val sums = FloatArray(6 * 6 * 8)
        val cx = Math.round(point.x)
        val cy = Math.round(point.y)
        for (dy in -radius..radius) {
            val y = cy + dy
            if (y < 1 || y >= plane.h - 1) continue
            for (dx in -radius..radius) {
                val x = cx + dx
                if (x < 1 || x >= plane.w - 1) continue
                val px = x - point.x
                val py = y - point.y
                val u = px * cosA + py * sinA
                val v = -px * sinA + py * cosA
                val bu = u + 2.5f
                val bv = v + 2.5f
                if (bu <= 0f || bv <= 0f || bu >= 5f || bv >= 5f) continue
                val i = y * plane.w + x
                val gx = plane.v[i + 1] - plane.v[i - 1]
                val gy = plane.v[i + plane.w] - plane.v[i - plane.w]
                val power = sqrt(gx * gx + gy * gy) * exp(-(u * u + v * v) / 8f)
                val turn = (atan2(gy, gx) - angle) / (2 * PI.toFloat()) * 8
                val bo = turn - floor(turn / 8) * 8
                val iu = bu.toInt()
                val iv = bv.toInt()
                val io = bo.toInt()
                val tu = bu - iu
                val tv = bv - iv
                val to = bo - io
                for (a in 0..1) for (b in 0..1) for (c in 0..1) {
                    val weight = (if (a == 0) 1 - tu else tu) * (if (b == 0) 1 - tv else tv) * (if (c == 0) 1 - to else to)
                    sums[((iv + b) * 6 + iu + a) * 8 + (io + c and 7)] += power * weight
                }
            }
        }
        val out = FloatArray(PATTERN)
        for (v in 0..3) for (u in 0..3) for (o in 0..7) {
            out[(v * 4 + u) * 8 + o] = sums[((v + 1) * 6 + u + 1) * 8 + o]
        }
        normalize(out)
        // 強い明暗に引っぱられないよう、上限をつけてもう一度そろえる
        for (i in out.indices) out[i] = minOf(out[i], 0.2f)
        normalize(out)
        return ByteArray(PATTERN) { minOf(127, Math.round(out[it] * 256)).toByte() }
    }

    private fun normalize(values: FloatArray) {
        var sum = 1e-12f
        for (v in values) sum += v * v
        val scale = 1 / sqrt(sum)
        for (i in values.indices) values[i] *= scale
    }
}

/** 3元の連立一次方程式を解く。解けないときは null */
fun solve3(m: DoubleArray, a: Double, b: Double, c: Double): DoubleArray? {
    val x = m[4] * m[8] - m[5] * m[7]
    val y = m[5] * m[6] - m[3] * m[8]
    val z = m[3] * m[7] - m[4] * m[6]
    val det = m[0] * x + m[1] * y + m[2] * z
    if (abs(det) < 1e-30) return null
    return doubleArrayOf(
        (a * x + b * (m[2] * m[7] - m[1] * m[8]) + c * (m[1] * m[5] - m[2] * m[4])) / det,
        (a * y + b * (m[0] * m[8] - m[2] * m[6]) + c * (m[2] * m[3] - m[0] * m[5])) / det,
        (a * z + b * (m[1] * m[6] - m[0] * m[7]) + c * (m[0] * m[4] - m[1] * m[3])) / det
    )
}
