package com.ttounai.realtime3d

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 全コマの位置・向きと、点の場所を同時に直す(バンドル調整)。
 * turn: 部屋 → カメラ の回転(右・下・奥の向き)、place: カメラの位置
 */
class PoseAdjuster(
    private val n: Int,
    private val focalX: DoubleArray,
    private val focalY: DoubleArray,
    private val centerX: DoubleArray,
    private val centerY: DoubleArray,
    private val turn: Array<DoubleArray>,
    private val place: Array<DoubleArray>,
    /** 点までの距離として認める範囲 */
    private val nearest: Double,
    private val farthest: Double,
    /** はじめの位置と向きから、どれだけ離れてよいか */
    private val positionTrust: Double,
    private val turnTrust: Double
) {
    // 観測: どのコマの、どの点が、画像のどこに見えたか
    var obsFrame = IntArray(0)
    var obsPoint = IntArray(0)
    var obsX = DoubleArray(0)
    var obsY = DoubleArray(0)
    var points = DoubleArray(0)

    /** 各コマからの視線が最も近づく場所を、点の場所とする。 */
    fun startPoints() {
        val count = points.size / 3
        val m = DoubleArray(count * 9)
        val v = DoubleArray(count * 3)
        val ray = DoubleArray(3)
        for (k in obsFrame.indices) {
            rayOf(k, ray)
            val p = obsPoint[k]
            val c = place[obsFrame[k]]
            for (i in 0..2) for (j in 0..2) {
                val value = (if (i == j) 1.0 else 0.0) - ray[i] * ray[j]
                m[p * 9 + i * 3 + j] += value
                v[p * 3 + i] += value * c[j]
            }
        }
        for (p in 0 until count) {
            val solved = solve3(m.copyOfRange(p * 9, p * 9 + 9), v[p * 3], v[p * 3 + 1], v[p * 3 + 2])
            for (c in 0..2) points[p * 3 + c] = if (solved == null) Double.NaN else solved[c]
        }
    }

    fun rayOf(k: Int, ray: DoubleArray) {
        val f = obsFrame[k]
        val u = (obsX[k] - centerX[f]) / focalX[f]
        val v = (obsY[k] - centerY[f]) / focalY[f]
        val r = turn[f]
        val length = sqrt(u * u + v * v + 1)
        for (c in 0..2) ray[c] = (r[c] * u + r[3 + c] * v + r[6 + c]) / length
    }

    /** errorOf で求めた、カメラから見た点の場所 */
    val seen = DoubleArray(3)

    /** 観測 k の点を、今の位置のカメラから見た場所。画像上のずれ(画素)を返す。 */
    fun errorOf(k: Int): Double {
        toCamera(obsFrame[k], obsPoint[k], seen)
        val f = obsFrame[k]
        if (!(seen[2] > nearest) || seen[2] > farthest) return Double.MAX_VALUE
        val ex = seen[0] / seen[2] * focalX[f] + centerX[f] - obsX[k]
        val ey = seen[1] / seen[2] * focalY[f] + centerY[f] - obsY[k]
        return sqrt(ex * ex + ey * ey)
    }

    fun toCamera(f: Int, p: Int, out: DoubleArray) {
        val dx = points[p * 3] - place[f][0]
        val dy = points[p * 3 + 1] - place[f][1]
        val dz = points[p * 3 + 2] - place[f][2]
        val r = turn[f]
        for (c in 0..2) out[c] = r[c * 3] * dx + r[c * 3 + 1] * dy + r[c * 3 + 2] * dz
    }

    /** ずれの大きい点を丸ごと外す。 */
    fun dropBad(limit: Double) {
        val bad = BooleanArray(points.size / 3)
        for (k in obsFrame.indices) if (errorOf(k) > limit) bad[obsPoint[k]] = true
        val renamed = IntArray(bad.size) { -1 }
        var count = 0
        for (p in bad.indices) if (!bad[p]) {
            for (c in 0..2) points[count * 3 + c] = points[p * 3 + c]
            renamed[p] = count++
        }
        points = points.copyOf(count * 3)
        val keep = obsFrame.indices.filter { renamed[obsPoint[it]] >= 0 }
        obsFrame = IntArray(keep.size) { obsFrame[keep[it]] }
        obsX = DoubleArray(keep.size) { obsX[keep[it]] }
        obsY = DoubleArray(keep.size) { obsY[keep[it]] }
        obsPoint = IntArray(keep.size) { renamed[obsPoint[keep[it]]] }
    }

    private fun cost(firstTurn: Array<DoubleArray>, firstPlace: Array<DoubleArray>, soft: Double): Double {
        var sum = 0.0
        for (k in obsFrame.indices) {
            val e = minOf(errorOf(k), 1e4) / soft
            sum += soft * soft * Math.log1p(e * e)
        }
        val w = DoubleArray(3)
        for (i in 0 until n) {
            turnGap(turn[i], firstTurn[i], w)
            for (c in 0..2) {
                val move = (place[i][c] - firstPlace[i][c]) / positionTrust
                val angle = w[c] / turnTrust
                sum += move * move + angle * angle
            }
        }
        return sum
    }

    /** a = (小さな回転) * b となる回転を、軸と角度の積で返す。 */
    private fun turnGap(a: DoubleArray, b: DoubleArray, out: DoubleArray) {
        fun at(i: Int, j: Int) = a[i * 3] * b[j * 3] + a[i * 3 + 1] * b[j * 3 + 1] + a[i * 3 + 2] * b[j * 3 + 2]
        out[0] = (at(2, 1) - at(1, 2)) / 2
        out[1] = (at(0, 2) - at(2, 0)) / 2
        out[2] = (at(1, 0) - at(0, 1)) / 2
    }

    /** 画像上のずれの合計が減る方向へ、全コマと全点を少しずつ動かす。 */
    fun adjust(firstTurn: Array<DoubleArray>, firstPlace: Array<DoubleArray>, soft: Double, rounds: Int) {
        val size = n * 6
        val count = points.size / 3
        val byPoint = Array(count) { IntArray(0) }
        val amount = IntArray(count)
        for (p in obsPoint) amount[p]++
        for (p in 0 until count) byPoint[p] = IntArray(amount[p])
        amount.fill(0)
        for (k in obsPoint.indices) byPoint[obsPoint[k]][amount[obsPoint[k]]++] = k

        var damping = 1e-3
        var now = cost(firstTurn, firstPlace, soft)
        val cross = DoubleArray(obsFrame.size * 18)
        val inverse = DoubleArray(count * 9)
        val pull = DoubleArray(count * 3)
        val jc = DoubleArray(12)
        val jp = DoubleArray(6)
        val gap = DoubleArray(3)
        for (round in 0 until rounds) {
            val h = DoubleArray(size * size)
            val g = DoubleArray(size)
            val v = DoubleArray(count * 9)
            pull.fill(0.0)
            for (k in obsFrame.indices) {
                val f = obsFrame[k]
                val p = obsPoint[k]
                val e = errorOf(k)
                if (e == Double.MAX_VALUE) {
                    cross.fill(0.0, k * 18, k * 18 + 18)
                    continue
                }
                val weight = 1 / (1 + e * e / (soft * soft))
                val x = seen[0]
                val y = seen[1]
                val z = seen[2]
                val r = turn[f]
                for (row in 0..1) {
                    val fx = if (row == 0) focalX[f] / z else 0.0
                    val fy = if (row == 0) 0.0 else focalY[f] / z
                    val fz = if (row == 0) -focalX[f] * x / (z * z) else -focalY[f] * y / (z * z)
                    jc[row * 6] = fz * y - fy * z
                    jc[row * 6 + 1] = fx * z - fz * x
                    jc[row * 6 + 2] = fy * x - fx * y
                    for (c in 0..2) {
                        val d = fx * r[c] + fy * r[3 + c] + fz * r[6 + c]
                        jp[row * 3 + c] = d
                        jc[row * 6 + 3 + c] = -d
                    }
                }
                val ex = x / z * focalX[f] + centerX[f] - obsX[k]
                val ey = y / z * focalY[f] + centerY[f] - obsY[k]
                val o = f * 6
                for (i in 0..5) {
                    g[o + i] += weight * (jc[i] * ex + jc[6 + i] * ey)
                    for (j in 0..5) h[(o + i) * size + o + j] += weight * (jc[i] * jc[j] + jc[6 + i] * jc[6 + j])
                    for (j in 0..2) cross[k * 18 + i * 3 + j] = weight * (jc[i] * jp[j] + jc[6 + i] * jp[3 + j])
                }
                for (i in 0..2) {
                    pull[p * 3 + i] += weight * (jp[i] * ex + jp[3 + i] * ey)
                    for (j in 0..2) v[p * 9 + i * 3 + j] += weight * (jp[i] * jp[j] + jp[3 + i] * jp[3 + j])
                }
            }
            for (f in 0 until n) {
                turnGap(turn[f], firstTurn[f], gap)
                for (c in 0..2) {
                    val a = f * 6 + c
                    h[a * size + a] += 1 / (turnTrust * turnTrust)
                    g[a] += gap[c] / (turnTrust * turnTrust)
                    val b = a + 3
                    h[b * size + b] += 1 / (positionTrust * positionTrust)
                    g[b] += (place[f][c] - firstPlace[f][c]) / (positionTrust * positionTrust)
                }
            }

            var improved = false
            for (attempt in 0 until 6) {
                val move = solveStep(h, g, v, cross, pull, inverse, byPoint, damping)
                if (move != null) {
                    val oldTurn = Array(n) { turn[it].copyOf() }
                    val oldPlace = Array(n) { place[it].copyOf() }
                    val oldPoints = points.copyOf()
                    applyStep(move, cross, pull, inverse, byPoint)
                    val next = cost(firstTurn, firstPlace, soft)
                    if (next < now) {
                        improved = now - next > now * 1e-5
                        now = next
                        damping = maxOf(damping / 5, 1e-9)
                        break
                    }
                    for (f in 0 until n) {
                        oldTurn[f].copyInto(turn[f])
                        oldPlace[f].copyInto(place[f])
                    }
                    oldPoints.copyInto(points)
                }
                damping *= 8
            }
            if (!improved) return
        }
    }

    /** 点の分を先に消去し、カメラの動きだけの方程式にして解く。 */
    private fun solveStep(
        h: DoubleArray, g: DoubleArray, v: DoubleArray, cross: DoubleArray, pull: DoubleArray,
        inverse: DoubleArray, byPoint: Array<IntArray>, damping: Double
    ): DoubleArray? {
        val size = n * 6
        val s = h.copyOf()
        val b = DoubleArray(size) { -g[it] }
        for (i in 0 until size) s[i * size + i] *= 1 + damping
        val half = DoubleArray(18)
        for (p in byPoint.indices) {
            val m = v.copyOfRange(p * 9, p * 9 + 9)
            for (i in 0..2) m[i * 4] = m[i * 4] * (1 + damping) + 1e-6
            var solvable = true
            for (c in 0..2) {
                val column = solve3(m, if (c == 0) 1.0 else 0.0, if (c == 1) 1.0 else 0.0, if (c == 2) 1.0 else 0.0)
                if (column == null) solvable = false
                for (i in 0..2) inverse[p * 9 + i * 3 + c] = if (column == null) 0.0 else column[i]
            }
            if (!solvable) for (i in 0..8) inverse[p * 9 + i] = 0.0
            for (k in byPoint[p]) {
                val o = obsFrame[k] * 6
                for (i in 0..5) for (j in 0..2) {
                    half[i * 3 + j] = cross[k * 18 + i * 3] * inverse[p * 9 + j] +
                        cross[k * 18 + i * 3 + 1] * inverse[p * 9 + 3 + j] +
                        cross[k * 18 + i * 3 + 2] * inverse[p * 9 + 6 + j]
                }
                for (i in 0..5) {
                    b[o + i] += half[i * 3] * pull[p * 3] + half[i * 3 + 1] * pull[p * 3 + 1] +
                        half[i * 3 + 2] * pull[p * 3 + 2]
                }
                for (q in byPoint[p]) {
                    val t = obsFrame[q] * 6
                    for (i in 0..5) for (j in 0..5) {
                        s[(o + i) * size + t + j] -= half[i * 3] * cross[q * 18 + j * 3] +
                            half[i * 3 + 1] * cross[q * 18 + j * 3 + 1] + half[i * 3 + 2] * cross[q * 18 + j * 3 + 2]
                    }
                }
            }
        }
        return solveSymmetric(s, b, size)
    }

    private fun solveSymmetric(a: DoubleArray, b: DoubleArray, size: Int): DoubleArray? {
        for (i in 0 until size) {
            for (j in 0..i) {
                var sum = a[i * size + j]
                for (k in 0 until j) sum -= a[i * size + k] * a[j * size + k]
                if (i == j) {
                    if (!(sum > 0)) return null
                    a[i * size + i] = sqrt(sum)
                } else {
                    a[i * size + j] = sum / a[j * size + j]
                }
            }
        }
        for (i in 0 until size) {
            for (k in 0 until i) b[i] -= a[i * size + k] * b[k]
            b[i] /= a[i * size + i]
        }
        for (i in size - 1 downTo 0) {
            for (k in i + 1 until size) b[i] -= a[k * size + i] * b[k]
            b[i] /= a[i * size + i]
        }
        return b
    }

    private fun applyStep(
        move: DoubleArray, cross: DoubleArray, pull: DoubleArray, inverse: DoubleArray, byPoint: Array<IntArray>
    ) {
        for (p in byPoint.indices) {
            val r = doubleArrayOf(-pull[p * 3], -pull[p * 3 + 1], -pull[p * 3 + 2])
            for (k in byPoint[p]) {
                val o = obsFrame[k] * 6
                for (j in 0..2) for (i in 0..5) r[j] -= cross[k * 18 + i * 3 + j] * move[o + i]
            }
            for (i in 0..2) {
                points[p * 3 + i] += inverse[p * 9 + i * 3] * r[0] + inverse[p * 9 + i * 3 + 1] * r[1] +
                    inverse[p * 9 + i * 3 + 2] * r[2]
            }
        }
        for (f in 0 until n) {
            val o = f * 6
            turn[f] = rotate(move[o], move[o + 1], move[o + 2], turn[f])
            for (c in 0..2) place[f][c] += move[o + 3 + c]
        }
    }
}

/** 回転 r に、軸と角度の積 (x, y, z) の回転を加える。 */
fun rotate(x: Double, y: Double, z: Double, r: DoubleArray): DoubleArray {
    val angle = sqrt(x * x + y * y + z * z)
    if (angle < 1e-12) return r.copyOf()
    val a = x / angle
    val b = y / angle
    val c = z / angle
    val s = sin(angle)
    val k = cos(angle)
    val t = 1 - k
    val m = doubleArrayOf(
        t * a * a + k, t * a * b - s * c, t * a * c + s * b,
        t * a * b + s * c, t * b * b + k, t * b * c - s * a,
        t * a * c - s * b, t * b * c + s * a, t * c * c + k
    )
    val out = DoubleArray(9)
    for (i in 0..2) for (j in 0..2) {
        out[i * 3 + j] = m[i * 3] * r[j] + m[i * 3 + 1] * r[3 + j] + m[i * 3 + 2] * r[6 + j]
    }
    return out
}

/** 3つの向きを、長さ1で互いに垂直にする。わずかなゆがみも、コマをつなぐと積み重なるため。 */
fun straighten(r: DoubleArray) {
    for (row in intArrayOf(6, 3)) {
        if (row == 3) {
            val overlap = r[3] * r[6] + r[4] * r[7] + r[5] * r[8]
            for (c in 0..2) r[3 + c] -= overlap * r[6 + c]
        }
        val length = sqrt(r[row] * r[row] + r[row + 1] * r[row + 1] + r[row + 2] * r[row + 2])
        for (c in 0..2) r[row + c] /= length
    }
    r[0] = r[4] * r[8] - r[5] * r[7]
    r[1] = r[5] * r[6] - r[3] * r[8]
    r[2] = r[3] * r[7] - r[4] * r[6]
}
