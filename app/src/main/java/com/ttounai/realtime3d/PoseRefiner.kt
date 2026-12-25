package com.ttounai.realtime3d

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sqrt

/** 位置合わせで求まった点。frame のコマの画像上の位置と、そこまでの距離(m) */
class DepthPoint(val x: Float, val y: Float, val z: Float)

/**
 * 写真どうしで同じ模様の点を見つけ、全コマの位置・向きと、点の場所を同時に直す。
 * 写真だけで求めた位置(PoseStarter)を出発点にする。求められないときは、ARCoreの位置を使う。
 */
class PoseRefiner(private val frames: List<ScanFrame>, private val progress: (String) -> Unit) {
    companion object {
        /** ARCoreの位置のずれとして、この範囲(画素)までは探す */
        private const val SEARCH = 25f
        /** 写真だけで求めた位置は、もっと正確 */
        private const val SEARCH_SURE = 5f
        private const val RATIO = 0.8f
        /** 探す範囲が狭いときは、似た候補があっても間違えにくい */
        private const val RATIO_SURE = 0.9f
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

    private val adjuster =
        PoseAdjuster(n, focalX, focalY, centerX, centerY, turn, place, 0.08, 15.0, POSITION_TRUST, TURN_TRUST)

    /** 位置の分かったコマ。写真でもARCoreでも決められなかったコマは false */
    val placed = BooleanArray(n) { true }
    private var fromPhotos = false
    private var search = SEARCH
    private var ratio = RATIO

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
            straighten(turn[i])
        }
        progress("目印を探しています")
        val list = arrayOfNulls<Features>(n)
        parallel(n) { list[it] = FeatureFinder(ScanFrame.GRAY_WIDTH, ScanFrame.GRAY_HEIGHT).find(frames[it].gray) }
        features = list.requireNoNulls()

        progress("写真からカメラの位置を求めています")
        val starter = PoseStarter(features, focalX, focalY, centerX, centerY, turn, place)
        if (starter.run()) {
            starter.joined.copyInto(placed)
            fromPhotos = true
            search = SEARCH_SURE
            ratio = RATIO_SURE
        }
        progress("コマどうしを見比べています")
        joinTracks(matchAll())
        progress("位置を直しています")
        val firstTurn = Array(n) { turn[it].copyOf() }
        val firstPlace = Array(n) { place[it].copyOf() }
        if (adjuster.obsFrame.isEmpty()) return List(n) { emptyList() }
        adjuster.startPoints()
        // はじめは大きなずれも許し、合ってきたら基準を厳しくして誤った組を外す
        val limits = doubleArrayOf(40.0, 15.0, 6.0, 3.0)
        val softness = doubleArrayOf(6.0, 3.0, 1.0, 0.7)
        for (round in limits.indices) {
            if (round > 0) adjuster.startPoints()
            adjuster.dropBad(limits[round])
            if (adjuster.obsFrame.size < 30) return List(n) { emptyList() }
            adjuster.adjust(firstTurn, firstPlace, softness[round], if (round == 3) 15 else 10)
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
            if (!placed[i]) continue
            for (step in 1..3) if (i + step < n && placed[i + step]) chosen.add(i.toLong() * n + i + step)
            // 一周して戻ってきたときなど、時間は離れていても近い所を見ているコマ
            val near = (0 until n).filter { placed[it] && abs(it - i) > 3 && facing(it, i) > 0.75 }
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
                if (ex * ex + ey * ey > search * search) continue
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
            if (index >= 0 && angle(first) < ratio * angle(second) && angle(first) < 0.75) best[i] = index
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
        val maker = TrackMaker(features)
        for (pair in pairs.sortedByDescending { it.from.size }) {
            for (k in pair.from.indices) maker.join(pair.a, pair.from[k], pair.b, pair.to[k])
        }
        val tracks = maker.tracks()
        val marks = tracks.flatten()
        adjuster.obsFrame = IntArray(marks.size) { marks[it][0] }
        adjuster.obsPoint = tracks.flatMapIndexed { t, list -> List(list.size) { t } }.toIntArray()
        adjuster.obsX = DoubleArray(marks.size) { features[marks[it][0]].x[marks[it][1]].toDouble() }
        adjuster.obsY = DoubleArray(marks.size) { features[marks[it][0]].y[marks[it][1]].toDouble() }
        adjuster.points = DoubleArray(tracks.size * 3)
    }

    /** ずれが小さく、十分に違う角度から見えた点だけを、距離の見本にする。 */
    private fun collect(): List<List<DepthPoint>> {
        val obsFrame = adjuster.obsFrame
        val obsPoint = adjuster.obsPoint
        val seen = adjuster.seen
        val count = adjuster.points.size / 3
        val good = BooleanArray(count) { true }
        val errors = DoubleArray(obsFrame.size)
        for (k in obsFrame.indices) {
            errors[k] = adjuster.errorOf(k)
            if (errors[k] > 2) good[obsPoint[k]] = false
        }
        val rays = Array(count) { ArrayList<DoubleArray>() }
        for (k in obsFrame.indices) {
            val ray = DoubleArray(3)
            adjuster.rayOf(k, ray)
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
            adjuster.toCamera(obsFrame[k], obsPoint[k], seen)
            // 画素の中央を 0.5 とする数え方にそろえる
            result[obsFrame[k]].add(
                DepthPoint(
                    ((adjuster.obsX[k] + 0.5) * scale).toFloat(), ((adjuster.obsY[k] + 0.5) * scale).toFloat(), seen[2].toFloat()
                )
            )
        }
        errors.sort()
        // 写真だけでつながらず、ARCoreの位置を使ったときは、結果の画面で分かるようにする
        val source = if (fromPhotos) "写真から" else "ARCoreから"
        summary = "位置は$source  目印 %d点 ずれ %.2f画素".format(good.count { it }, if (errors.isEmpty()) 0.0 else errors[errors.size / 2])
        return result
    }

    private fun parallel(count: Int, action: (Int) -> Unit) {
        IntStream.range(0, count).parallel().forEach { action(it) }
    }
}
