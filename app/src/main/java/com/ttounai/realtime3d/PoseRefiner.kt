package com.ttounai.realtime3d

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 位置合わせで求まった点。frame のコマの画像上の位置と、そこまでの距離(m) */
class DepthPoint(val x: Float, val y: Float, val z: Float)

/**
 * 写真どうしで同じ模様の点を見つけ、全コマの位置・向きと、点の場所を同時に直す。
 * ARCoreの位置を出発点にし、そこから大きく離れないようにする。
 */
class PoseRefiner(private val frames: List<ScanFrame>, private val progress: (String) -> Unit) {
    companion object {
        /** ARCoreの位置のずれとして、この範囲(画素)までは探す */
        private const val SEARCH = 25f
        private const val RATIO = 0.8f
        private const val PAIRS_PER_FRAME = 9
        private const val POSITION_TRUST = 0.03
        private const val TURN_TRUST = 0.03
    }

    private val n = frames.size
    private val focalX = DoubleArray(n)
    private val focalY = DoubleArray(n)
    private val centerX = DoubleArray(n)
    private val centerY = DoubleArray(n)
    /** 部屋 → カメラ の回転(右・下・奥の向き)と、カメラの位置 */
    private val turn = Array(n) { DoubleArray(9) }
    private val place = Array(n) { DoubleArray(3) }

    private lateinit var features: Array<Features>

    // 観測: どのコマの、どの点が、画像のどこに見えたか
    private var obsFrame = IntArray(0)
    private var obsPoint = IntArray(0)
    private var obsX = DoubleArray(0)
    private var obsY = DoubleArray(0)
    private var points = DoubleArray(0)

    var summary = ""
        private set

    /** 直した位置をコマに書き込み、コマごとの「距離の分かった点」を返す。 */
    fun run(): List<List<DepthPoint>> {
        for ((i, frame) in frames.withIndex()) {
            val scale = ScanFrame.GRAY_WIDTH.toDouble() / ScanFrame.WIDTH
            focalX[i] = frame.focalX * scale
            focalY[i] = frame.focalY * scale
            centerX[i] = frame.centerX * scale
            centerY[i] = frame.centerY * scale
            val m = frame.pose
            for (c in 0..2) {
                turn[i][c] = m[c].toDouble()
                turn[i][3 + c] = -m[4 + c].toDouble()
                turn[i][6 + c] = -m[8 + c].toDouble()
                place[i][c] = m[12 + c].toDouble()
            }
        }
        progress("目印を探しています")
        val list = arrayOfNulls<Features>(n)
        parallel(n) { list[it] = FeatureFinder(ScanFrame.GRAY_WIDTH, ScanFrame.GRAY_HEIGHT).find(frames[it].gray) }
        features = list.requireNoNulls()

        progress("コマどうしを見比べています")
        joinTracks(matchAll())
        progress("位置を直しています")
        val firstTurn = Array(n) { turn[it].copyOf() }
        val firstPlace = Array(n) { place[it].copyOf() }
        if (obsFrame.isEmpty()) return List(n) { emptyList() }
        startPoints()
        // はじめは大きなずれも許し、合ってきたら基準を厳しくして誤った組を外す
        val limits = doubleArrayOf(40.0, 15.0, 6.0, 3.0)
        val softness = doubleArrayOf(6.0, 3.0, 1.0, 0.7)
        for (round in limits.indices) {
            if (round > 0) startPoints()
            dropBad(limits[round])
            if (obsFrame.size < 30) return List(n) { emptyList() }
            adjust(firstTurn, firstPlace, softness[round], if (round == 3) 15 else 10)
        }
        val result = collect()
        for ((i, frame) in frames.withIndex()) {
            for (c in 0..2) {
                frame.pose[c] = turn[i][c].toFloat()
                frame.pose[4 + c] = -turn[i][3 + c].toFloat()
                frame.pose[8 + c] = -turn[i][6 + c].toFloat()
                frame.pose[12 + c] = place[i][c].toFloat()
            }
        }
        return result
    }

    // ---- 模様の見比べ ----

    private class Pair(val a: Int, val b: Int) {
        var from = IntArray(0)
        var to = IntArray(0)
    }

    private fun matchAll(): List<Pair> {
        val chosen = HashSet<Long>()
        for (i in 0 until n) {
            for (step in 1..3) if (i + step < n) chosen.add(i.toLong() * n + i + step)
            // 一周して戻ってきたときなど、時間は離れていても近い所を見ているコマ
            val near = (0 until n).filter { abs(it - i) > 3 && facing(it, i) > 0.75 }
                .sortedBy { distance(it, i) + (1 - facing(it, i)) }
            val skip = maxOf(1, minOf(near.size, 24) / (PAIRS_PER_FRAME - 3))
            for (k in near.indices step skip) {
                if (k / skip >= PAIRS_PER_FRAME - 3) break
                chosen.add(minOf(i, near[k]).toLong() * n + maxOf(i, near[k]))
            }
        }
        val pairs = chosen.sorted().map { Pair((it / n).toInt(), (it % n).toInt()) }
        parallel(pairs.size) { match(pairs[it]) }
        return pairs
    }

    private fun facing(a: Int, b: Int): Double {
        return turn[a][6] * turn[b][6] + turn[a][7] * turn[b][7] + turn[a][8] * turn[b][8]
    }

    private fun distance(a: Int, b: Int): Double {
        val x = place[a][0] - place[b][0]
        val y = place[a][1] - place[b][1]
        val z = place[a][2] - place[b][2]
        return sqrt(x * x + y * y + z * z)
    }

    private fun match(pair: Pair) {
        val a = features[pair.a]
        val b = features[pair.b]
        if (a.count == 0 || b.count == 0) return
        val best = IntArray(a.count) { -1 }
        val bestBack = IntArray(b.count) { -1 }
        val scoreBack = IntArray(b.count)
        val line = FloatArray(4)
        for (i in 0 until a.count) {
            if (!searchLine(pair, a.x[i], a.y[i], line)) continue
            val dx = line[2] - line[0]
            val dy = line[3] - line[1]
            val length = dx * dx + dy * dy + 1e-6f
            var first = 0
            var second = 0
            var index = -1
            for (j in 0 until b.count) {
                // 点が見えるはずの線分から離れた候補は、見比べない
                val px = b.x[j] - line[0]
                val py = b.y[j] - line[1]
                val t = ((px * dx + py * dy) / length).coerceIn(0f, 1f)
                val ex = px - dx * t
                val ey = py - dy * t
                if (ex * ex + ey * ey > SEARCH * SEARCH) continue
                val score = similarity(a.patterns, i, b.patterns, j)
                if (score > scoreBack[j]) {
                    scoreBack[j] = score
                    bestBack[j] = i
                }
                if (score > first) {
                    // 同じ点に向き違いで2つ登録されたものは、別の候補とみなさない
                    if (index < 0 || !samePlace(b, index, j)) second = first
                    first = score
                    index = j
                } else if (score > second && !samePlace(b, index, j)) {
                    second = score
                }
            }
            if (index >= 0 && angle(first) < RATIO * angle(second) && angle(first) < 0.75) best[i] = index
        }
        val from = ArrayList<Int>()
        val to = ArrayList<Int>()
        for (i in 0 until a.count) {
            if (best[i] >= 0 && bestBack[best[i]] == i) {
                from.add(i)
                to.add(best[i])
            }
        }
        if (from.size < 12) return
        pair.from = from.toIntArray()
        pair.to = to.toIntArray()
    }

    private fun samePlace(f: Features, i: Int, j: Int): Boolean {
        return abs(f.x[i] - f.x[j]) < 0.01f && abs(f.y[i] - f.y[j]) < 0.01f
    }

    private fun angle(score: Int): Double = acos((score / 65536.0).coerceIn(0.0, 1.0))

    private fun similarity(a: ByteArray, i: Int, b: ByteArray, j: Int): Int {
        var sum = 0
        val p = i * FeatureFinder.PATTERN
        val q = j * FeatureFinder.PATTERN
        for (k in 0 until FeatureFinder.PATTERN) sum += a[p + k] * b[q + k]
        return sum
    }

    /** a の点が、距離15cm〜無限遠のとき、b のどこに見えるか(線分の両端)。 */
    private fun searchLine(pair: Pair, x: Float, y: Float, line: FloatArray): Boolean {
        val a = pair.a
        val b = pair.b
        val u = (x - centerX[a]) / focalX[a]
        val v = (y - centerY[a]) / focalY[a]
        val ra = turn[a]
        val rb = turn[b]
        val ray = DoubleArray(3)
        val gap = DoubleArray(3)
        for (c in 0..2) {
            val dx = ra[0] * u + ra[3] * v + ra[6]
            val dy = ra[1] * u + ra[4] * v + ra[7]
            val dz = ra[2] * u + ra[5] * v + ra[8]
            ray[c] = rb[c * 3] * dx + rb[c * 3 + 1] * dy + rb[c * 3 + 2] * dz
            gap[c] = rb[c * 3] * (place[a][0] - place[b][0]) + rb[c * 3 + 1] * (place[a][1] - place[b][1]) +
                rb[c * 3 + 2] * (place[a][2] - place[b][2])
        }
        if (ray[2] < 0.1) return false
        // 1/距離 を大きくしていき、カメラの後ろへ回る手前で止める
        var inverse = 1 / 0.15
        if (gap[2] < 0) inverse = minOf(inverse, (ray[2] - 0.1) / -gap[2])
        val far = ray[2]
        val near = ray[2] + gap[2] * inverse
        line[0] = (ray[0] / far * focalX[b] + centerX[b]).toFloat()
        line[1] = (ray[1] / far * focalY[b] + centerY[b]).toFloat()
        line[2] = ((ray[0] + gap[0] * inverse) / near * focalX[b] + centerX[b]).toFloat()
        line[3] = ((ray[1] + gap[1] * inverse) / near * focalY[b] + centerY[b]).toFloat()
        return true
    }

    /** 2コマずつの組をつなぎ、同じ点を見ているコマをまとめる。 */
    private fun joinTracks(pairs: List<Pair>) {
        val start = IntArray(n + 1)
        for (i in 0 until n) start[i + 1] = start[i] + features[i].count
        val parent = IntArray(start[n]) { it }
        fun root(i: Int): Int {
            var k = i
            while (parent[k] != k) {
                parent[k] = parent[parent[k]]
                k = parent[k]
            }
            return k
        }
        for (pair in pairs) {
            for (k in pair.from.indices) {
                parent[root(start[pair.a] + pair.from[k])] = root(start[pair.b] + pair.to[k])
            }
        }
        val members = HashMap<Int, ArrayList<Int>>()
        for (pair in pairs) {
            for (k in pair.from.indices) {
                val i = start[pair.a] + pair.from[k]
                val j = start[pair.b] + pair.to[k]
                val list = members.getOrPut(root(i)) { ArrayList() }
                if (!list.contains(i)) list.add(i)
                if (!list.contains(j)) list.add(j)
            }
        }
        val fs = ArrayList<Int>()
        val ps = ArrayList<Int>()
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        var count = 0
        for (list in members.values) {
            val owners = list.map { id ->
                val found = start.binarySearch(id)
                var frame = if (found >= 0) found else -found - 2
                while (start[frame + 1] <= id) frame++
                frame
            }
            // 1つのコマの2か所が同じ点になったら、どこかで間違えている
            if (owners.distinct().size != owners.size) continue
            for ((k, id) in list.withIndex()) {
                val f = owners[k]
                fs.add(f)
                ps.add(count)
                xs.add(features[f].x[id - start[f]].toDouble())
                ys.add(features[f].y[id - start[f]].toDouble())
            }
            count++
        }
        obsFrame = fs.toIntArray()
        obsPoint = ps.toIntArray()
        obsX = xs.toDoubleArray()
        obsY = ys.toDoubleArray()
        points = DoubleArray(count * 3)
    }

    // ---- 位置と点の場所を同時に直す ----

    /** 各コマからの視線が最も近づく場所を、点の場所とする。 */
    private fun startPoints() {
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

    private fun rayOf(k: Int, ray: DoubleArray) {
        val f = obsFrame[k]
        val u = (obsX[k] - centerX[f]) / focalX[f]
        val v = (obsY[k] - centerY[f]) / focalY[f]
        val r = turn[f]
        val length = sqrt(u * u + v * v + 1)
        for (c in 0..2) ray[c] = (r[c] * u + r[3 + c] * v + r[6 + c]) / length
    }

    private val seen = DoubleArray(3)

    /** 観測 k の点を、今の位置のカメラから見た場所。画像上のずれ(画素)を返す。 */
    private fun errorOf(k: Int): Double {
        toCamera(obsFrame[k], obsPoint[k], seen)
        val f = obsFrame[k]
        if (!(seen[2] > 0.08) || seen[2] > 15) return Double.MAX_VALUE
        val ex = seen[0] / seen[2] * focalX[f] + centerX[f] - obsX[k]
        val ey = seen[1] / seen[2] * focalY[f] + centerY[f] - obsY[k]
        return sqrt(ex * ex + ey * ey)
    }

    private fun toCamera(f: Int, p: Int, out: DoubleArray) {
        val dx = points[p * 3] - place[f][0]
        val dy = points[p * 3 + 1] - place[f][1]
        val dz = points[p * 3 + 2] - place[f][2]
        val r = turn[f]
        for (c in 0..2) out[c] = r[c * 3] * dx + r[c * 3 + 1] * dy + r[c * 3 + 2] * dz
    }

    /** ずれの大きい点を丸ごと外す。 */
    private fun dropBad(limit: Double) {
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
                val move = (place[i][c] - firstPlace[i][c]) / POSITION_TRUST
                val angle = w[c] / TURN_TRUST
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

    /** 画像上のずれの合計が減る方向へ、全コマと全点を少しずつ動かす(バンドル調整)。 */
    private fun adjust(firstTurn: Array<DoubleArray>, firstPlace: Array<DoubleArray>, soft: Double, rounds: Int) {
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
                    h[a * size + a] += 1 / (TURN_TRUST * TURN_TRUST)
                    g[a] += gap[c] / (TURN_TRUST * TURN_TRUST)
                    val b = a + 3
                    h[b * size + b] += 1 / (POSITION_TRUST * POSITION_TRUST)
                    g[b] += (place[f][c] - firstPlace[f][c]) / (POSITION_TRUST * POSITION_TRUST)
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

    private fun rotate(x: Double, y: Double, z: Double, r: DoubleArray): DoubleArray {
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

    /** ずれが小さく、十分に違う角度から見えた点だけを、距離の見本にする。 */
    private fun collect(): List<List<DepthPoint>> {
        val count = points.size / 3
        val good = BooleanArray(count) { true }
        val errors = DoubleArray(obsFrame.size)
        for (k in obsFrame.indices) {
            errors[k] = errorOf(k)
            if (errors[k] > 2) good[obsPoint[k]] = false
        }
        val rays = Array(count) { ArrayList<DoubleArray>() }
        for (k in obsFrame.indices) {
            val ray = DoubleArray(3)
            rayOf(k, ray)
            rays[obsPoint[k]].add(ray)
        }
        val narrow = cos(Math.toRadians(1.5))
        for (p in 0 until count) {
            var smallest = 1.0
            for (a in rays[p]) for (b in rays[p]) smallest = minOf(smallest, a[0] * b[0] + a[1] * b[1] + a[2] * b[2])
            if (smallest > narrow) good[p] = false
        }
        val scale = ScanFrame.WIDTH.toFloat() / ScanFrame.GRAY_WIDTH
        val result = List(n) { ArrayList<DepthPoint>() }
        for (k in obsFrame.indices) {
            if (!good[obsPoint[k]]) continue
            toCamera(obsFrame[k], obsPoint[k], seen)
            // 画素の中央を 0.5 とする数え方にそろえる
            result[obsFrame[k]].add(
                DepthPoint(
                    ((obsX[k] + 0.5) * scale).toFloat(), ((obsY[k] + 0.5) * scale).toFloat(), seen[2].toFloat()
                )
            )
        }
        errors.sort()
        summary = "目印 %d点 ずれ %.2f画素".format(good.count { it }, if (errors.isEmpty()) 0.0 else errors[errors.size / 2])
        return result
    }

    private fun parallel(count: Int, action: (Int) -> Unit) {
        IntStream.range(0, count).parallel().forEach { action(it) }
    }
}
