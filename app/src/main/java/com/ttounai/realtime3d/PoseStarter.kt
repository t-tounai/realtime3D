package com.ttounai.realtime3d

import java.util.Random
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * 写真だけを手がかりに、カメラの位置と向きを一から求める。
 * 乗り物の中などでは、揺れや加減速のためにARCoreの位置が大きく狂うことがある。
 * 1. 似ているコマの組を選び、同じ模様の点を探す
 * 2. 2コマの組ごとに、つじつまの合う点だけを残す
 * 3. 条件の良い2コマから始めて、残りのコマを1つずつつなぐ
 * 4. ARCoreの記録と見比べて、実寸と上下の向きを合わせる
 */
class PoseStarter(
    private val features: Array<Features>,
    private val focalX: DoubleArray,
    private val focalY: DoubleArray,
    private val centerX: DoubleArray,
    private val centerY: DoubleArray,
    /** ARCoreの位置と向き。うまくいったら、求めた値に書き換える */
    private val turn: Array<DoubleArray>,
    private val place: Array<DoubleArray>
) {
    companion object {
        /** 似ているコマを選ぶときと、詳しく見比べるときに使う目印の数 */
        private const val QUICK = 350
        private const val DETAIL = 1300
        /** コマが多いときは、数を減らして時間を抑える */
        private const val DETAIL_MANY = 900
        private const val MANY = 40
        private const val PAIRS_PER_FRAME = 8
        private const val PAIR_TRIES = 250
        private const val JOIN_TRIES = 300
        /** 同じ点とみなす、画像上のずれ(画素) */
        private const val PAIR_ERROR = 1.5
        private const val JOIN_ERROR = 4.0
        private const val JOIN_MINIMUM = 12
    }

    private class Pair(val a: Int, val b: Int) {
        var from = IntArray(0)
        var to = IntArray(0)
        val turn = DoubleArray(9)
        val shift = DoubleArray(3)
    }

    private val n = features.size
    private val newTurn = Array(n) { turn[it].copyOf() }
    private val newPlace = Array(n) { DoubleArray(3) }
    /** 位置が決まったコマ */
    val joined = BooleanArray(n)

    // 同じ点を見ている目印のまとまり。trackFrame[t][k] のコマの、trackMark[t][k] 番の目印
    private var trackFrame = emptyArray<IntArray>()
    private var trackMark = emptyArray<IntArray>()
    private var points = emptyArray<DoubleArray?>()
    private var byFrame = emptyArray<IntArray>()

    /** 位置を求められたら true。だめなら turn と place は元のまま。 */
    fun run(): Boolean {
        if (n < 3) return false
        val pairs = choosePairs()
        parallel(pairs.size) { check(pairs[it]) }
        val good = pairs.filter { it.from.isNotEmpty() }
        makeTracks(good)
        if (!startWithTwo(good)) return false
        joinRest()
        if (joined.count { it } < maxOf(3, n / 3)) return false
        return fitToArCore()
    }

    // ---- 1. 同じ模様の点を探す ----

    private fun choosePairs(): List<Pair> {
        val all = ArrayList<Pair>()
        for (a in 0 until n) for (b in a + 1 until n) all.add(Pair(a, b))
        val score = IntArray(all.size)
        parallel(all.size) { score[it] = match(all[it].a, all[it].b, QUICK).size / 2 }
        val chosen = BooleanArray(all.size)
        val byFrame = Array(n) { ArrayList<Int>() }
        for ((k, pair) in all.withIndex()) {
            byFrame[pair.a].add(k)
            byFrame[pair.b].add(k)
            // 続けて撮ったコマは、必ず見比べる
            if (pair.b - pair.a <= 2) chosen[k] = true
        }
        for (list in byFrame) {
            for (k in list.sortedByDescending { score[it] }.take(PAIRS_PER_FRAME)) if (score[k] >= 8) chosen[k] = true
        }
        return all.filterIndexed { k, _ -> chosen[k] }
    }

    /** 互いに一番似ている目印の組を、a, b, a, b… の順に並べて返す。 */
    private fun match(frameA: Int, frameB: Int, limit: Int): IntArray {
        val a = features[frameA]
        val b = features[frameB]
        val countA = minOf(a.count, limit)
        val countB = minOf(b.count, limit)
        val best = IntArray(countA) { -1 }
        val bestBack = IntArray(countB) { -1 }
        val scoreBack = IntArray(countB)
        for (i in 0 until countA) {
            var first = 0
            var second = 0
            var index = -1
            for (j in 0 until countB) {
                val score = likeness(a.patterns, i, b.patterns, j)
                if (score > scoreBack[j]) {
                    scoreBack[j] = score
                    bestBack[j] = i
                }
                if (score > first) {
                    if (index < 0 || !samePlace(b, index, j)) second = first
                    first = score
                    index = j
                } else if (score > second && !samePlace(b, index, j)) {
                    second = score
                }
            }
            if (index >= 0 && angle(first) < 0.82 * angle(second)) best[i] = index
        }
        val out = ArrayList<Int>()
        for (i in 0 until countA) {
            if (best[i] >= 0 && bestBack[best[i]] == i) {
                out.add(i)
                out.add(best[i])
            }
        }
        return out.toIntArray()
    }

    private fun samePlace(f: Features, i: Int, j: Int): Boolean {
        return abs(f.x[i] - f.x[j]) < 0.01f && abs(f.y[i] - f.y[j]) < 0.01f
    }

    private fun angle(score: Int): Double = acos((score / 65536.0).coerceIn(0.0, 1.0))

    private fun likeness(a: ByteArray, i: Int, b: ByteArray, j: Int): Int {
        var sum = 0
        val p = i * FeatureFinder.PATTERN
        val q = j * FeatureFinder.PATTERN
        for (k in 0 until FeatureFinder.PATTERN) sum += a[p + k] * b[q + k]
        return sum
    }

    // ---- 2. 2コマの関係 ----

    /** 目印の方向。奥行きを1としたときの横と縦 */
    private fun side(f: Int, i: Int): Double = (features[f].x[i] - centerX[f]) / focalX[f]
    private fun down(f: Int, i: Int): Double = (features[f].y[i] - centerY[f]) / focalY[f]

    /** 2コマの間の動きを仮に決めては、合う点を数える。一番多く合った動きを採用する。 */
    private fun check(pair: Pair) {
        val list = match(pair.a, pair.b, if (n > MANY) DETAIL_MANY else DETAIL)
        val count = list.size / 2
        if (count < 20) return
        val a = DoubleArray(count * 2)
        val b = DoubleArray(count * 2)
        for (k in 0 until count) {
            a[k * 2] = side(pair.a, list[k * 2])
            a[k * 2 + 1] = down(pair.a, list[k * 2])
            b[k * 2] = side(pair.b, list[k * 2 + 1])
            b[k * 2 + 1] = down(pair.b, list[k * 2 + 1])
        }
        val random = Random(pair.a * 1000L + pair.b)
        val guess = multiply(turn[pair.b], turn[pair.a])
        val limit = PAIR_ERROR / focalX[pair.a]
        var most = 0
        val r = DoubleArray(9)
        val t = DoubleArray(3)
        val sample = IntArray(5)
        for (attempt in 0 until PAIR_TRIES) {
            pick(sample, count, random)
            // 向きは、ARCoreの値の近くから探し始める
            turnBy(0.06 * random.nextGaussian(), 0.06 * random.nextGaussian(), 0.06 * random.nextGaussian(), guess, r)
            for (c in 0..2) t[c] = random.nextGaussian()
            toLength1(t)
            if (!solvePair(a, b, sample, r, t, 10, 0.0)) continue
            val agree = countPair(a, b, r, t, limit, null)
            if (agree > most) {
                most = agree
                r.copyInto(pair.turn)
                t.copyInto(pair.shift)
            }
        }
        if (most < 15) return
        val inside = BooleanArray(count)
        for (round in 0 until 3) {
            most = countPair(a, b, pair.turn, pair.shift, limit, inside)
            val used = inside.indices.filter { inside[it] }.toIntArray()
            if (used.size < 15) return
            solvePair(a, b, used, pair.turn, pair.shift, 5, limit)
        }
        most = countPair(a, b, pair.turn, pair.shift, limit, inside)
        // たまたま合っただけの組を除く
        if (most < 15 || most < count * 0.25) return
        val used = inside.indices.filter { inside[it] }
        pair.from = IntArray(used.size) { list[used[it] * 2] }
        pair.to = IntArray(used.size) { list[used[it] * 2 + 1] }
    }

    /** b から見た点 = r * (a から見た点) + t となる r と t を、選んだ点から求める。t の長さは1とする。 */
    private fun solvePair(
        a: DoubleArray, b: DoubleArray, sample: IntArray, r: DoubleArray, t: DoubleArray, rounds: Int, soft: Double
    ): Boolean {
        val h = DoubleArray(25)
        val g = DoubleArray(5)
        val j = DoubleArray(5)
        val s1 = DoubleArray(3)
        val s2 = DoubleArray(3)
        var size = 1.0
        for (round in 0 until rounds) {
            h.fill(0.0)
            g.fill(0.0)
            sidesOf(t, s1, s2)
            size = 0.0
            for (k in sample) {
                val x = a[k * 2]
                val y = a[k * 2 + 1]
                val px = r[0] * x + r[1] * y + r[2]
                val py = r[3] * x + r[4] * y + r[5]
                val pz = r[6] * x + r[7] * y + r[8]
                val qx = b[k * 2]
                val qy = b[k * 2 + 1]
                // 視線 p, q と、動き t が1つの平面に乗るとき e は 0
                val cx = py - pz * qy
                val cy = pz * qx - px
                val cz = px * qy - py * qx
                val e = t[0] * cx + t[1] * cy + t[2] * cz
                val dx = qy * t[2] - t[1]
                val dy = t[0] - qx * t[2]
                val dz = qx * t[1] - qy * t[0]
                j[0] = py * dz - pz * dy
                j[1] = pz * dx - px * dz
                j[2] = px * dy - py * dx
                j[3] = s1[0] * cx + s1[1] * cy + s1[2] * cz
                j[4] = s2[0] * cx + s2[1] * cy + s2[2] * cz
                val w = if (soft > 0) 1 / (1 + e * e / (soft * soft)) else 1.0
                for (i in 0..4) {
                    g[i] -= w * j[i] * e
                    for (m in 0..4) h[i * 5 + m] += w * j[i] * j[m]
                }
                size += e * e
            }
            for (i in 0..4) h[i * 6] = h[i * 6] * 1.0001 + 1e-10
            if (!solve(h, g, 5)) return false
            if (abs(g[0]) + abs(g[1]) + abs(g[2]) > 1.0) return false
            turnBy(g[0], g[1], g[2], r.copyOf(), r)
            for (c in 0..2) t[c] += s1[c] * g[3] + s2[c] * g[4]
            toLength1(t)
        }
        return soft > 0 || size < 1e-6
    }

    private fun countPair(
        a: DoubleArray, b: DoubleArray, r: DoubleArray, t: DoubleArray, limit: Double, inside: BooleanArray?
    ): Int {
        // e = t x r。 q * (e * p) が 0 に近いほど合っている
        val e = DoubleArray(9)
        for (c in 0..2) {
            e[c] = t[1] * r[6 + c] - t[2] * r[3 + c]
            e[3 + c] = t[2] * r[c] - t[0] * r[6 + c]
            e[6 + c] = t[0] * r[3 + c] - t[1] * r[c]
        }
        var count = 0
        for (k in 0 until a.size / 2) {
            val x = a[k * 2]
            val y = a[k * 2 + 1]
            val u = b[k * 2]
            val v = b[k * 2 + 1]
            val ax = e[0] * x + e[1] * y + e[2]
            val ay = e[3] * x + e[4] * y + e[5]
            val az = e[6] * x + e[7] * y + e[8]
            val bx = e[0] * u + e[3] * v + e[6]
            val by = e[1] * u + e[4] * v + e[7]
            val gap = u * ax + v * ay + az
            val ok = gap * gap < limit * limit * (ax * ax + ay * ay + bx * bx + by * by)
            if (ok) count++
            if (inside != null) inside[k] = ok
        }
        return count
    }

    // ---- 3. コマをつなぐ ----

    private fun makeTracks(pairs: List<Pair>) {
        val maker = TrackMaker(features)
        for (pair in pairs.sortedByDescending { it.from.size }) {
            for (k in pair.from.indices) maker.join(pair.a, pair.from[k], pair.b, pair.to[k])
        }
        val good = maker.tracks()
        trackFrame = Array(good.size) { t -> IntArray(good[t].size) { good[t][it][0] } }
        trackMark = Array(good.size) { t -> IntArray(good[t].size) { good[t][it][1] } }
        points = arrayOfNulls(good.size)
        val lists = Array(n) { ArrayList<Int>() }
        for (t in good.indices) for (f in trackFrame[t]) lists[f].add(t)
        byFrame = Array(n) { lists[it].toIntArray() }
    }

    /** 合う点が多く、見る角度が十分に違う2コマから始める。 */
    private fun startWithTwo(pairs: List<Pair>): Boolean {
        val order = pairs.sortedByDescending { it.from.size * minOf(widthOf(it), 12.0) }
        for (pair in order.take(5)) {
            joined.fill(false)
            points.fill(null)
            val r = pair.turn
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0).copyInto(newTurn[pair.a])
            newPlace[pair.a].fill(0.0)
            r.copyInto(newTurn[pair.b])
            for (c in 0..2) {
                newPlace[pair.b][c] = -(r[c] * pair.shift[0] + r[3 + c] * pair.shift[1] + r[6 + c] * pair.shift[2])
            }
            joined[pair.a] = true
            joined[pair.b] = true
            addPoints()
            // 動きの前後が逆のときは、点がカメラの後ろに回る
            var count = points.count { it != null }
            if (count < pair.from.size * 0.4) {
                for (c in 0..2) newPlace[pair.b][c] = -newPlace[pair.b][c]
                points.fill(null)
                addPoints()
                count = points.count { it != null }
            }
            if (count < 30) continue
            // 点までの距離がだいたい1になる大きさにそろえる
            val depths = points.filterNotNull().map { it[2] }.sorted()
            val scale = 1 / depths[depths.size / 2]
            for (c in 0..2) newPlace[pair.b][c] *= scale
            for (point in points) if (point != null) for (c in 0..2) point[c] *= scale
            adjustAll(3)
            return true
        }
        return false
    }

    /** 2コマから同じ点を見る角度の違い(度)。真ん中の値 */
    private fun widthOf(pair: Pair): Double {
        val r = pair.turn
        val t = pair.shift
        val angles = DoubleArray(pair.from.size) { k ->
            val x = side(pair.a, pair.from[k])
            val y = down(pair.a, pair.from[k])
            val p = doubleArrayOf(
                r[0] * x + r[1] * y + r[2], r[3] * x + r[4] * y + r[5], r[6] * x + r[7] * y + r[8]
            )
            val q = doubleArrayOf(side(pair.b, pair.to[k]), down(pair.b, pair.to[k]), 1.0)
            // 動きの向きに沿った点は、角度が違って見えない
            toLength1(p)
            toLength1(q)
            Math.toDegrees(acos((p[0] * q[0] + p[1] * q[1] + p[2] * q[2]).coerceIn(-1.0, 1.0)))
        }
        angles.sort()
        return if (t[0].isNaN() || angles.isEmpty()) 0.0 else angles[angles.size / 2]
    }

    private fun joinRest() {
        var failed = BooleanArray(n)
        var adjustedAt = 2
        while (true) {
            var next = -1
            var most = JOIN_MINIMUM - 1
            for (f in 0 until n) {
                if (joined[f] || failed[f]) continue
                val seen = byFrame[f].count { points[it] != null }
                if (seen > most) {
                    most = seen
                    next = f
                }
            }
            if (next < 0) break
            if (!join(next)) {
                failed[next] = true
                continue
            }
            joined[next] = true
            // 点が増えると、つなげなかったコマもつながることがある
            failed = BooleanArray(n)
            addPoints()
            val count = joined.count { it }
            if (count <= 6 || count >= adjustedAt * 1.2) {
                adjustAll(2)
                addPoints()
                adjustedAt = count
            }
        }
        adjustAll(4)
        addPoints()
        adjustAll(4)
    }

    /** 場所の分かっている点の見え方から、このコマの位置と向きを求める。 */
    private fun join(f: Int): Boolean {
        val known = byFrame[f].filter { points[it] != null }.toIntArray()
        val count = known.size
        val target = Array(count) { points[known[it]]!! }
        val u = DoubleArray(count)
        val v = DoubleArray(count)
        val shared = IntArray(n)
        for (k in 0 until count) {
            val t = known[k]
            for (i in trackFrame[t].indices) {
                val other = trackFrame[t][i]
                shared[other]++
                if (other == f) {
                    u[k] = features[f].x[trackMark[t][i]].toDouble()
                    v[k] = features[f].y[trackMark[t][i]].toDouble()
                }
            }
        }
        // 同じ点を多く見ているコマの近くから探し始める
        val near = (0 until n).filter { joined[it] && shared[it] > 0 }.sortedByDescending { shared[it] }.take(3)
        val random = Random(f.toLong())
        val r = DoubleArray(9)
        val p = DoubleArray(3)
        val bestTurn = DoubleArray(9)
        val bestPlace = DoubleArray(3)
        val sample = IntArray(4)
        val everything = IntArray(count) { it }
        var most = 0
        for (attempt in 0 until JOIN_TRIES) {
            val other = near[attempt % near.size]
            multiplyPlain(multiply(turn[f], turn[other]), newTurn[other]).copyInto(r)
            newPlace[other].copyInto(p)
            // はじめの数回は、全部の点を使って求める
            val whole = attempt < near.size
            if (!whole) pick(sample, count, random)
            val solved = if (whole) solvePlace(f, target, u, v, everything, r, p, 15, 20.0)
            else solvePlace(f, target, u, v, sample, r, p, 8, 0.0)
            if (!solved) continue
            val agree = countPlace(f, target, u, v, r, p, null)
            if (agree > most) {
                most = agree
                r.copyInto(bestTurn)
                p.copyInto(bestPlace)
            }
        }
        if (most < JOIN_MINIMUM) return false
        val inside = BooleanArray(count)
        for (round in 0 until 3) {
            countPlace(f, target, u, v, bestTurn, bestPlace, inside)
            val used = everything.filter { inside[it] }.toIntArray()
            if (used.size < JOIN_MINIMUM) return false
            solvePlace(f, target, u, v, used, bestTurn, bestPlace, 5, 1.0)
        }
        most = countPlace(f, target, u, v, bestTurn, bestPlace, inside)
        if (most < JOIN_MINIMUM || most < count * 0.3) return false
        bestTurn.copyInto(newTurn[f])
        bestPlace.copyInto(newPlace[f])
        // 合わない点は、このコマでは使わない
        for (k in 0 until count) if (!inside[k]) forget(known[k], f)
        return true
    }

    private fun solvePlace(
        f: Int, target: Array<DoubleArray>, u: DoubleArray, v: DoubleArray, sample: IntArray,
        r: DoubleArray, p: DoubleArray, rounds: Int, soft: Double
    ): Boolean {
        val h = DoubleArray(36)
        val g = DoubleArray(6)
        val j = DoubleArray(6)
        var size = 0.0
        for (round in 0 until rounds) {
            h.fill(0.0)
            g.fill(0.0)
            size = 0.0
            for (k in sample) {
                val dx = target[k][0] - p[0]
                val dy = target[k][1] - p[1]
                val dz = target[k][2] - p[2]
                val x = r[0] * dx + r[1] * dy + r[2] * dz
                val y = r[3] * dx + r[4] * dy + r[5] * dz
                val z = r[6] * dx + r[7] * dy + r[8] * dz
                if (z < 0.03) {
                    if (soft > 0) continue
                    return false
                }
                val ex = x / z * focalX[f] + centerX[f] - u[k]
                val ey = y / z * focalY[f] + centerY[f] - v[k]
                val e = ex * ex + ey * ey
                val w = if (soft > 0) 1 / (1 + e / (soft * soft)) else 1.0
                size += e
                for (row in 0..1) {
                    val fx = if (row == 0) focalX[f] / z else 0.0
                    val fy = if (row == 0) 0.0 else focalY[f] / z
                    val fz = if (row == 0) -focalX[f] * x / (z * z) else -focalY[f] * y / (z * z)
                    j[0] = fz * y - fy * z
                    j[1] = fx * z - fz * x
                    j[2] = fy * x - fx * y
                    for (c in 0..2) j[3 + c] = -(fx * r[c] + fy * r[3 + c] + fz * r[6 + c])
                    val error = if (row == 0) ex else ey
                    for (i in 0..5) {
                        g[i] -= w * j[i] * error
                        for (m in 0..5) h[i * 6 + m] += w * j[i] * j[m]
                    }
                }
            }
            for (i in 0..5) h[i * 7] = h[i * 7] * 1.001 + 1e-9
            if (!solve(h, g, 6)) return false
            if (abs(g[0]) + abs(g[1]) + abs(g[2]) > 1.5) return false
            turnBy(g[0], g[1], g[2], r.copyOf(), r)
            for (c in 0..2) p[c] += g[3 + c]
        }
        return soft > 0 || size < 16
    }

    private fun countPlace(
        f: Int, target: Array<DoubleArray>, u: DoubleArray, v: DoubleArray, r: DoubleArray, p: DoubleArray,
        inside: BooleanArray?
    ): Int {
        var count = 0
        for (k in target.indices) {
            val e = errorAt(f, target[k], r, p, u[k], v[k])
            if (e < JOIN_ERROR) count++
            if (inside != null) inside[k] = e < JOIN_ERROR
        }
        return count
    }

    private fun errorAt(f: Int, point: DoubleArray, r: DoubleArray, p: DoubleArray, u: Double, v: Double): Double {
        val dx = point[0] - p[0]
        val dy = point[1] - p[1]
        val dz = point[2] - p[2]
        val z = r[6] * dx + r[7] * dy + r[8] * dz
        if (z < 0.03) return Double.MAX_VALUE
        val ex = (r[0] * dx + r[1] * dy + r[2] * dz) / z * focalX[f] + centerX[f] - u
        val ey = (r[3] * dx + r[4] * dy + r[5] * dz) / z * focalY[f] + centerY[f] - v
        return sqrt(ex * ex + ey * ey)
    }

    private fun forget(track: Int, f: Int) {
        val keep = trackFrame[track].indices.filter { trackFrame[track][it] != f }
        val frames = trackFrame[track]
        val marks = trackMark[track]
        trackFrame[track] = IntArray(keep.size) { frames[keep[it]] }
        trackMark[track] = IntArray(keep.size) { marks[keep[it]] }
        byFrame[f] = byFrame[f].filter { it != track }.toIntArray()
        if (trackFrame[track].count { joined[it] } < 2) points[track] = null
    }

    /** 位置の決まったコマ2つ以上から見える点の、場所を求める。 */
    private fun addPoints() {
        parallel(points.size) { t ->
            if (points[t] == null) points[t] = locate(t)
        }
    }

    private fun locate(t: Int): DoubleArray? {
        val m = DoubleArray(9)
        val b = DoubleArray(3)
        val rays = ArrayList<DoubleArray>()
        for (i in trackFrame[t].indices) {
            val f = trackFrame[t][i]
            if (!joined[f]) continue
            val x = side(f, trackMark[t][i])
            val y = down(f, trackMark[t][i])
            val r = newTurn[f]
            val ray = DoubleArray(3) { r[it] * x + r[3 + it] * y + r[6 + it] }
            toLength1(ray)
            rays.add(ray)
            for (j in 0..2) for (k in 0..2) {
                val value = (if (j == k) 1.0 else 0.0) - ray[j] * ray[k]
                m[j * 3 + k] += value
                b[j] += value * newPlace[f][k]
            }
        }
        if (rays.size < 2) return null
        var smallest = 1.0
        for (p in rays) for (q in rays) smallest = minOf(smallest, p[0] * q[0] + p[1] * q[1] + p[2] * q[2])
        // ほとんど同じ向きから見た点は、距離が決まらない
        if (smallest > 0.99966) return null
        val point = solve3(m, b[0], b[1], b[2]) ?: return null
        for (i in trackFrame[t].indices) {
            val f = trackFrame[t][i]
            if (!joined[f]) continue
            val mark = trackMark[t][i]
            val u = features[f].x[mark].toDouble()
            val v = features[f].y[mark].toDouble()
            if (errorAt(f, point, newTurn[f], newPlace[f], u, v) > JOIN_ERROR) return null
        }
        return point
    }

    /** ここまでにつないだコマと点を、まとめて直す。 */
    private fun adjustAll(rounds: Int) {
        val used = points.indices.filter { points[it] != null }
        if (used.size < 20) return
        // つないだコマだけに番号を付け直して、計算を軽くする
        val frames = (0 until n).filter { joined[it] }
        val number = IntArray(n) { -1 }
        for ((k, f) in frames.withIndex()) number[f] = k
        fun part(from: DoubleArray) = DoubleArray(frames.size) { from[frames[it]] }
        val partTurn = Array(frames.size) { newTurn[frames[it]] }
        val partPlace = Array(frames.size) { newPlace[frames[it]] }
        val adjuster = PoseAdjuster(
            frames.size, part(focalX), part(focalY), part(centerX), part(centerY), partTurn, partPlace,
            0.02, 100.0, 20.0, 20.0
        )
        val list = ArrayList<IntArray>()
        for ((p, t) in used.withIndex()) {
            for (i in trackFrame[t].indices) if (joined[trackFrame[t][i]]) list.add(intArrayOf(trackFrame[t][i], p, trackMark[t][i]))
        }
        adjuster.obsFrame = IntArray(list.size) { number[list[it][0]] }
        adjuster.obsPoint = IntArray(list.size) { list[it][1] }
        adjuster.obsX = DoubleArray(list.size) { features[list[it][0]].x[list[it][2]].toDouble() }
        adjuster.obsY = DoubleArray(list.size) { features[list[it][0]].y[list[it][2]].toDouble() }
        adjuster.points = DoubleArray(used.size * 3) { points[used[it / 3]]!![it % 3] }
        adjuster.adjust(
            Array(frames.size) { partTurn[it].copyOf() }, Array(frames.size) { partPlace[it].copyOf() }, 1.0, rounds * 3
        )
        for ((k, f) in frames.withIndex()) {
            newTurn[f] = partTurn[k]
            newPlace[f] = partPlace[k]
        }
        for (k in used.indices) for (c in 0..2) points[used[k]]!![c] = adjuster.points[k * 3 + c]
        // 直しても合わない点は、外す
        for (k in list.indices) if (adjuster.errorOf(k) > 3.0) points[used[list[k][1]]] = null
    }

    // ---- 4. ARCoreの記録に合わせる ----

    /** 一部のコマでARCoreが狂っていても、残りの多数に合わせる。 */
    private fun fitToArCore(): Boolean {
        val list = (0 until n).filter { joined[it] }
        val ratios = ArrayList<Double>()
        for (i in list.indices) for (j in i + 1..minOf(i + 3, list.size - 1)) {
            val real = distance(place[list[i]], place[list[j]])
            val mine = distance(newPlace[list[i]], newPlace[list[j]])
            if (mine > 1e-4 && real > 0.02) ratios.add(real / mine)
        }
        if (ratios.size < 2) return false
        ratios.sort()
        var scale = ratios[ratios.size / 2]
        // 写真の座標 → 部屋の座標 の回転を、コマごとに求める。多数と合うものだけを平均する
        val turns = list.map { f ->
            val out = DoubleArray(9)
            for (i in 0..2) for (j in 0..2) for (k in 0..2) out[i * 3 + j] += turn[f][k * 3 + i] * newTurn[f][k * 3 + j]
            out
        }
        val middle = turns[middleOf(list.size) { a, b -> gap(turns[a], turns[b]) }]
        val whole = DoubleArray(9)
        for (one in turns) if (gap(one, middle) < 0.05) for (i in 0..8) whole[i] += one[i]
        straighten(whole)

        // 位置も同じように、多数と合うコマだけで実寸と場所を決める
        val moved = Array(n) { f -> DoubleArray(3) { i -> (0..2).sumOf { whole[i * 3 + it] * newPlace[f][it] } } }
        fun shiftOf(f: Int) = DoubleArray(3) { place[f][it] - scale * moved[f][it] }
        val shifts = list.map { shiftOf(it) }
        val center = shifts[middleOf(list.size) { a, b -> distance(shifts[a], shifts[b]) }]
        val sure = list.filter { distance(shiftOf(it), center) < 0.06 }
        val shift = DoubleArray(3)
        if (sure.size >= 3) {
            val realMean = DoubleArray(3) { c -> sure.sumOf { place[it][c] } / sure.size }
            val mean = DoubleArray(3) { c -> sure.sumOf { moved[it][c] } / sure.size }
            val across = sure.sumOf { f -> (0..2).sumOf { (place[f][it] - realMean[it]) * (moved[f][it] - mean[it]) } }
            val own = sure.sumOf { f -> (0..2).sumOf { (moved[f][it] - mean[it]) * (moved[f][it] - mean[it]) } }
            // 動きが小さいときは、比の真ん中の値から大きく変えない
            if (own > 0) scale = (across / own).coerceIn(scale * 0.9, scale * 1.1)
            for (c in 0..2) shift[c] = realMean[c] - scale * mean[c]
        } else {
            center.copyInto(shift)
        }

        val realTurn = Array(n) { turn[it].copyOf() }
        val realPlace = Array(n) { place[it].copyOf() }
        for (f in list) {
            for (i in 0..2) for (j in 0..2) {
                turn[f][i * 3 + j] = (0..2).sumOf { newTurn[f][i * 3 + it] * whole[j * 3 + it] }
            }
            for (c in 0..2) place[f][c] = scale * moved[f][c] + shift[c]
        }
        fillGaps(realTurn, realPlace)
        return true
    }

    /** つながらなかったコマは、前後のコマでARCoreの動きが正しかったときだけ、その動きで補う。 */
    private fun fillGaps(realTurn: Array<DoubleArray>, realPlace: Array<DoubleArray>) {
        val sure = joined.copyOf()
        for (f in 0 until n) {
            if (sure[f]) continue
            var before = f - 1
            while (before >= 0 && !sure[before]) before--
            var after = f + 1
            while (after < n && !sure[after]) after++
            if (before < 0 || after >= n) continue
            val (turnAfter, placeAfter) = follow(realTurn, realPlace, before, after)
            if (distance(placeAfter, place[after]) > 0.03 || gap(turnAfter, turn[after]) > 0.05) continue
            val (turnHere, placeHere) = follow(realTurn, realPlace, before, f)
            turnHere.copyInto(turn[f])
            placeHere.copyInto(place[f])
            joined[f] = true
        }
    }

    /** from のコマの正しい位置から、ARCoreの動きをたどった to の向きと位置 */
    private fun follow(
        realTurn: Array<DoubleArray>, realPlace: Array<DoubleArray>, from: Int, to: Int
    ): kotlin.Pair<DoubleArray, DoubleArray> {
        val nextTurn = multiplyPlain(multiply(realTurn[to], realTurn[from]), turn[from])
        val move = DoubleArray(3) { i -> (0..2).sumOf { realTurn[from][i * 3 + it] * (realPlace[to][it] - realPlace[from][it]) } }
        val nextPlace = DoubleArray(3) { c -> place[from][c] + (0..2).sumOf { turn[from][it * 3 + c] * move[it] } }
        return kotlin.Pair(nextTurn, nextPlace)
    }

    private fun middleOf(count: Int, distance: (Int, Int) -> Double): Int {
        var best = 0
        var smallest = Double.MAX_VALUE
        for (a in 0 until count) {
            val gaps = DoubleArray(count) { distance(a, it) }
            gaps.sort()
            if (gaps[count / 2] < smallest) {
                smallest = gaps[count / 2]
                best = a
            }
        }
        return best
    }

    // ---- 小さな計算 ----

    private fun distance(a: DoubleArray, b: DoubleArray): Double {
        return sqrt((0..2).sumOf { (a[it] - b[it]) * (a[it] - b[it]) })
    }

    /** 2つの回転の違い(ラジアン) */
    private fun gap(a: DoubleArray, b: DoubleArray): Double {
        return acos((((0..8).sumOf { a[it] * b[it] } - 1) / 2).coerceIn(-1.0, 1.0))
    }

    /** a * (b の逆回転) */
    private fun multiply(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) for (k in 0..2) out[i * 3 + j] += a[i * 3 + k] * b[j * 3 + k]
        return out
    }

    private fun multiplyPlain(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) for (k in 0..2) out[i * 3 + j] += a[i * 3 + k] * b[k * 3 + j]
        return out
    }

    private fun turnBy(x: Double, y: Double, z: Double, r: DoubleArray, out: DoubleArray) {
        rotate(x, y, z, r).copyInto(out)
    }

    private fun toLength1(v: DoubleArray) {
        val length = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        for (c in 0..2) v[c] /= length
    }

    /** t に垂直な2つの向き */
    private fun sidesOf(t: DoubleArray, a: DoubleArray, b: DoubleArray) {
        val x = if (abs(t[0]) < 0.6) 1.0 else 0.0
        val y = 1 - x
        a[0] = -t[2] * y
        a[1] = t[2] * x
        a[2] = t[0] * y - t[1] * x
        toLength1(a)
        b[0] = t[1] * a[2] - t[2] * a[1]
        b[1] = t[2] * a[0] - t[0] * a[2]
        b[2] = t[0] * a[1] - t[1] * a[0]
    }

    private fun pick(sample: IntArray, count: Int, random: Random) {
        for (i in sample.indices) {
            do {
                sample[i] = random.nextInt(count)
            } while ((0 until i).any { sample[it] == sample[i] })
        }
    }

    /** a * x = b を解き、答えを b に入れる。 */
    private fun solve(a: DoubleArray, b: DoubleArray, size: Int): Boolean {
        for (i in 0 until size) {
            var top = i
            for (k in i + 1 until size) if (abs(a[k * size + i]) > abs(a[top * size + i])) top = k
            if (!(abs(a[top * size + i]) > 1e-14)) return false
            if (top != i) {
                for (k in 0 until size) {
                    val keep = a[i * size + k]
                    a[i * size + k] = a[top * size + k]
                    a[top * size + k] = keep
                }
                val keep = b[i]
                b[i] = b[top]
                b[top] = keep
            }
            for (k in i + 1 until size) {
                val rate = a[k * size + i] / a[i * size + i]
                for (m in i until size) a[k * size + m] -= rate * a[i * size + m]
                b[k] -= rate * b[i]
            }
        }
        for (i in size - 1 downTo 0) {
            for (k in i + 1 until size) b[i] -= a[i * size + k] * b[k]
            b[i] /= a[i * size + i]
        }
        return true
    }

    private fun parallel(count: Int, action: (Int) -> Unit) {
        IntStream.range(0, count).parallel().forEach { action(it) }
    }
}
