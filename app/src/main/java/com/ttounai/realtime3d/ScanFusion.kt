package com.ttounai.realtime3d

import java.util.concurrent.ConcurrentHashMap
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/** 撮る場所に合わせた設定。長さの単位はメートル。 */
enum class ScanPlace(
    val label: String,
    /** マスの大きさ */
    val voxel: Float,
    /** 面の前後どこまでを平均するか。コマどうしのずれより広くとる */
    val band: Float,
    val farthest: Float,
    val lineSpacing: Float
) {
    DESK("机の上", 0.005f, 0.03f, 1.6f, 0.05f),
    ROOM("部屋", 0.02f, 0.10f, 5f, 0.2f),
    CORRIDOR("通路", 0.025f, 0.12f, 6f, 0.25f)
}

/**
 * 記録したコマを1つの3Dにまとめる。
 * 1. ぶれたコマを除き、写真どうしの見比べでカメラの位置を直す(PoseRefiner)
 * 2. AIの奥行きを、見比べで分かった距離とほかのコマに合わせて実寸に直す
 * 3. 空間を小さなマスに分け、面までの距離を全コマで平均する(TSDF)
 * 4. 平均した距離が0になる所をつないで面にする(Surface Nets)
 */
class ScanFusion(
    private val allFrames: List<ScanFrame>,
    private val place: ScanPlace,
    private val progress: (String) -> Unit
) {
    private var frames = allFrames
    private val voxel = place.voxel
    private val band = place.band

    fun run(): ScanMesh {
        frames = removeBlurred(allFrames)
        val refiner = PoseRefiner(frames, progress)
        val found = refiner.run()
        summary = refiner.summary
        for ((i, frame) in frames.withIndex()) known[frame] = found[i]
        progress("距離を合わせています")
        fitDepths()
        val good = frames.filter { it.usable }
        if (good.size < 3) throw IllegalStateException("距離を測れたコマが足りません(${good.size}コマ)")
        for ((index, frame) in good.withIndex()) {
            progress("合成しています ${index + 1} / ${good.size}")
            integrate(frame)
        }
        progress("面を作っています")
        return buildMesh(good)
    }

    /** 全体の中で目立ってぶれたコマを除く。多くても4分の1まで。 */
    private fun removeBlurred(list: List<ScanFrame>): List<ScanFrame> {
        if (list.size < 8) return list
        val sorted = list.map { it.sharpness }.sorted()
        val limit = minOf(sorted[sorted.size / 2] * 0.65f, sorted[sorted.size / 4])
        middleSharpness = maxOf(sorted[sorted.size / 2], 1e-6f)
        return list.filter { it.sharpness >= limit }
    }

    private var middleSharpness = 1f

    /** 写真どうしの見比べで距離が分かった点 */
    private val known = HashMap<ScanFrame, List<DepthPoint>>()
    var summary = ""
        private set
    /** 写真の見比べで距離を合わせられず、ARCoreの奥行きで代用したコマの数 */
    var backupCount = 0
        private set

    // ---- 1. 距離合わせ ----

    /** 1 / 距離 の見本。near の値、正しい 1/距離、重み、画像上の位置 */
    private class Samples(capacity: Int) {
        val near = FloatArray(capacity)
        val inverse = FloatArray(capacity)
        val weight = FloatArray(capacity)
        val pixel = IntArray(capacity)
        var count = 0

        fun add(n: Float, inv: Float, w: Float, p: Int) {
            if (count == near.size) return
            near[count] = n
            inverse[count] = inv
            weight[count] = w
            pixel[count] = p
            count++
        }
    }

    private fun fitDepths() {
        parallel(frames.size) { index ->
            val frame = frames[index]
            frame.usable = fitLine(frame, knownSamples(frame), 40)
        }
        // 目印が足りないコマだけ、ARCoreの奥行きで代用する
        val backup = frames.filter { !it.usable }
        for (frame in backup) {
            known.remove(frame)
            frame.usable = fitLine(frame, referenceSamples(frame), 1000)
        }
        backupCount = backup.count { it.usable }
        // となりのコマと食い違わないように、少しずつ寄せ合う
        val neighbors = frames.map { findNeighbors(it) }
        for (round in 0 until 6) {
            parallel(frames.size) { index ->
                val frame = frames[index]
                if (frame.usable) {
                    val samples = if (known.containsKey(frame)) knownSamples(frame) else referenceSamples(frame)
                    addNeighborSamples(frame, neighbors[index], samples)
                    val oldScale = frame.scale
                    val oldOffset = frame.offset
                    if (fitLine(frame, samples, 40)) {
                        // 全コマ同時に動かすので、半分ずつ動かして行き過ぎを防ぐ
                        frame.scale = (frame.scale + oldScale) / 2
                        frame.offset = (frame.offset + oldOffset) / 2
                    } else {
                        frame.scale = oldScale
                        frame.offset = oldOffset
                    }
                    if (round >= 2) fitLocal(frame, samples)
                }
            }
        }
    }

    private fun knownSamples(frame: ScanFrame): Samples {
        val list = known[frame] ?: emptyList()
        val samples = Samples(list.size + 8 * 1400)
        for (point in list) {
            if (point.z > place.farthest * 1.5f) continue
            val x = point.x.toInt()
            val y = point.y.toInt()
            if (x < 2 || y < 2 || x >= ScanFrame.WIDTH - 2 || y >= ScanFrame.HEIGHT - 2) continue
            samples.add(frame.nearBetween(point.x, point.y), 1f / point.z, 2f, y * ScanFrame.WIDTH + x)
        }
        return samples
    }

    private fun referenceSamples(frame: ScanFrame): Samples {
        val samples = Samples(ScanFrame.REF_WIDTH * ScanFrame.REF_HEIGHT + 8 * 1400)
        val step = ScanFrame.WIDTH / ScanFrame.REF_WIDTH
        for (y in 0 until ScanFrame.REF_HEIGHT) {
            for (x in 0 until ScanFrame.REF_WIDTH) {
                val z = frame.reference[y * ScanFrame.REF_WIDTH + x]
                if (z < 0.2f || z > 7f) continue
                val p = (y * step + step / 2) * ScanFrame.WIDTH + x * step + step / 2
                // 近いほどARCoreの精度が良い
                samples.add(frame.nearAt(p), 1f / z, 0.25f / (1f + z * z * 0.1f), p)
            }
        }
        return samples
    }

    /** 外れた値の影響を弱めながら、1/距離 = scale * near + offset を求める。 */
    private fun fitLine(frame: ScanFrame, samples: Samples, minimum: Int): Boolean {
        if (samples.count < minimum) return false
        var a = 0.0
        var b = 0.0
        var limit = 0.0
        for (round in 0 until 10) {
            var sw = 0.0
            var sx = 0.0
            var sy = 0.0
            var sxx = 0.0
            var sxy = 0.0
            for (i in 0 until samples.count) {
                val x = samples.near[i].toDouble()
                // 場所ごとの補正は別に求めるので、その分を除いて比べる
                val p = samples.pixel[i]
                val y = samples.inverse[i] / (1.0 + frame.fixAt(p % ScanFrame.WIDTH, p / ScanFrame.WIDTH))
                // 距離の「割合」のずれを小さくする
                var w = samples.weight[i] / (y * y)
                if (round > 0) {
                    val error = abs(a * x + b - y) / y
                    val t = error / limit
                    w *= if (t < 1) (1 - t * t) * (1 - t * t) else 0.0
                }
                sw += w
                sx += w * x
                sy += w * y
                sxx += w * x * x
                sxy += w * x * y
            }
            if (sw <= 0) return false
            val spread = sxx - sx * sx / sw
            if (spread < 1e-9 * sxx) return false
            a = (sxy - sx * sy / sw) / spread
            b = (sy - a * sx) / sw
            limit = maxOf(0.06, 0.5 * Math.pow(0.7, round.toDouble()))
        }
        if (a <= 0 || a.isNaN() || b.isNaN()) return false
        // 直線の近くに半分も集まらないなら、その見本は当てにならない
        var close = 0
        for (i in 0 until samples.count) {
            val p = samples.pixel[i]
            val y = samples.inverse[i] / (1.0 + frame.fixAt(p % ScanFrame.WIDTH, p / ScanFrame.WIDTH))
            if (abs(a * samples.near[i] + b - y) < 0.1 * y) close++
        }
        if (close < samples.count * 0.5) return false
        frame.scale = a.toFloat()
        frame.offset = b.toFloat()
        return true
    }

    /** AIの奥行きは画面の場所によって少しゆがむ。残ったずれを、なめらかに直す。 */
    private fun fitLocal(frame: ScanFrame, samples: Samples) {
        val size = frame.fix.size
        val sum = FloatArray(size)
        val weights = FloatArray(size)
        for (i in 0 until samples.count) {
            val p = samples.pixel[i]
            val x = p % ScanFrame.WIDTH
            val y = p / ScanFrame.WIDTH
            val now = (frame.scale * samples.near[i] + frame.offset) * (1f + frame.fixAt(x, y))
            if (now <= 0.02f) continue
            val error = samples.inverse[i] / now - 1f
            if (abs(error) > 0.12f) continue
            val cell = (y * ScanFrame.FIX_HEIGHT / ScanFrame.HEIGHT) * ScanFrame.FIX_WIDTH +
                x * ScanFrame.FIX_WIDTH / ScanFrame.WIDTH
            sum[cell] += error * samples.weight[i]
            weights[cell] += samples.weight[i]
        }
        for (i in 0 until size) {
            frame.fix[i] = (frame.fix[i] * 0.97f + 0.4f * sum[i] / (weights[i] + 15f)).coerceIn(-0.12f, 0.12f)
        }
    }

    /** 同じ場所を見ていそうなコマを、近い順と間をあけた順で選ぶ。 */
    private fun findNeighbors(frame: ScanFrame): List<ScanFrame> {
        val ordered = frames.filter { it !== frame && facing(it, frame) > 0.5f }.sortedBy { distance(it, frame) }
        val chosen = ArrayList<ScanFrame>()
        chosen.addAll(ordered.take(4))
        val rest = ordered.drop(4)
        for (i in 0 until minOf(4, rest.size)) chosen.add(rest[i * rest.size / 4 % rest.size])
        return chosen.distinct()
    }

    private fun facing(a: ScanFrame, b: ScanFrame): Float {
        return a.pose[8] * b.pose[8] + a.pose[9] * b.pose[9] + a.pose[10] * b.pose[10]
    }

    private fun distance(a: ScanFrame, b: ScanFrame): Float {
        val x = a.pose[12] - b.pose[12]
        val y = a.pose[13] - b.pose[13]
        val z = a.pose[14] - b.pose[14]
        return sqrt(x * x + y * y + z * z) + (1 - facing(a, b)) * place.farthest * 0.5f
    }

    private fun addNeighborSamples(frame: ScanFrame, neighbors: List<ScanFrame>, samples: Samples) {
        val first = samples.count
        for (other in neighbors) {
            if (!other.usable) continue
            for (y in 6 until ScanFrame.HEIGHT step 12) {
                for (x in 6 until ScanFrame.WIDTH step 12) {
                    val z = other.depthAt(x, y)
                    if (z <= 0f || z > place.farthest * 1.3f) continue
                    val cx = (x + 0.5f - other.centerX) / other.focalX * z
                    val cy = -(y + 0.5f - other.centerY) / other.focalY * z
                    val m = other.pose
                    val wx = m[0] * cx + m[4] * cy - m[8] * z + m[12]
                    val wy = m[1] * cx + m[5] * cy - m[9] * z + m[13]
                    val wz = m[2] * cx + m[6] * cy - m[10] * z + m[14]
                    val f = frame.pose
                    val dx = wx - f[12]
                    val dy = wy - f[13]
                    val dz = wz - f[14]
                    val seen = -(f[8] * dx + f[9] * dy + f[10] * dz)
                    if (seen < 0.15f) continue
                    val u = floor((f[0] * dx + f[1] * dy + f[2] * dz) / seen * frame.focalX + frame.centerX).toInt()
                    val v = floor(-(f[4] * dx + f[5] * dy + f[6] * dz) / seen * frame.focalY + frame.centerY).toInt()
                    if (u < 0 || v < 0 || u >= ScanFrame.WIDTH || v >= ScanFrame.HEIGHT) continue
                    val mine = frame.depthAt(u, v)
                    // 大きく違うときは、手前の物に隠れた別の場所とみなす
                    if (mine <= 0f || abs(mine / seen - 1f) > 0.15f) continue
                    val p = v * ScanFrame.WIDTH + u
                    samples.add(frame.nearAt(p), 1f / seen, 1f, p)
                }
            }
        }
        // ARCoreの見本2に対し、となりのコマの合計を3の割合にする
        var own = 0f
        for (i in 0 until first) own += samples.weight[i]
        val added = samples.count - first
        if (added > 0) {
            for (i in first until samples.count) samples.weight[i] = own * 1.5f / added
        }
    }

    // ---- 2. 空間のマスへの合成 ----

    /** 8x8x8 マスのかたまり。面の近くだけに作る。 */
    private class Block(val x: Int, val y: Int, val z: Int) {
        val distance = FloatArray(512)
        val weight = FloatArray(512)
        val seen = ByteArray(512)
        val color = ByteArray(1536)
        val colorWeight = FloatArray(512)
        var point: IntArray? = null
    }

    private val blocks = ConcurrentHashMap<Long, Block>()

    private fun key(x: Int, y: Int, z: Int): Long {
        val half = 1 shl 20
        return ((x + half).toLong() shl 42) or ((y + half).toLong() shl 21) or (z + half).toLong()
    }

    private fun integrate(frame: ScanFrame) {
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        val depth = FloatArray(w * h)
        parallel(h) { y -> for (x in 0 until w) depth[y * w + x] = frame.depthAt(x, y) }
        val clean = removeEdges(depth)

        // 面の前後にマスを用意する
        val size = voxel * 8
        val m = frame.pose
        val touched = ConcurrentHashMap<Long, Block>()
        parallel(h / 4) { row ->
            val y = row * 4 + 2
            var last = 0L
            for (x in 2 until w step 4) {
                val z = clean[y * w + x]
                if (z <= 0f) continue
                val rx = (x + 0.5f - frame.centerX) / frame.focalX
                val ry = -(y + 0.5f - frame.centerY) / frame.focalY
                for (s in -2..2) {
                    val d = z + band * s * 0.5f
                    val bx = floor((m[0] * rx * d + m[4] * ry * d - m[8] * d + m[12]) / size).toInt()
                    val by = floor((m[1] * rx * d + m[5] * ry * d - m[9] * d + m[13]) / size).toInt()
                    val bz = floor((m[2] * rx * d + m[6] * ry * d - m[10] * d + m[14]) / size).toInt()
                    val k = key(bx, by, bz)
                    if (k == last) continue
                    last = k
                    if (!touched.containsKey(k) && (blocks.size < MAX_BLOCKS || blocks.containsKey(k))) {
                        touched[k] = blocks.computeIfAbsent(k) { Block(bx, by, bz) }
                    }
                }
            }
        }
        val list = touched.values.toTypedArray()
        parallel(list.size) { updateBlock(list[it], frame, clean) }
    }

    /** 物の縁は奥行きが中途半端になりやすいので使わない。遠すぎる所も除く。 */
    private fun removeEdges(depth: FloatArray): FloatArray {
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        val out = FloatArray(w * h)
        parallel(h) { y ->
            if (y >= 4 && y < h - 4) {
                for (x in 4 until w - 4) {
                    val i = y * w + x
                    val z = depth[i]
                    if (z < 0.15f || z > place.farthest) continue
                    // 平らな面では両隣の平均とほぼ同じになる(1/距離 で比べる)
                    val c = 1f / z
                    val bendX = abs(2 * c - inverse(depth[i - 4]) - inverse(depth[i + 4])) / c
                    val bendY = abs(2 * c - inverse(depth[i - 4 * w]) - inverse(depth[i + 4 * w])) / c
                    if (bendX < 0.07f && bendY < 0.07f) out[i] = z
                }
            }
        }
        return out
    }

    private fun inverse(z: Float): Float = if (z > 0f) 1f / z else 0f

    private fun updateBlock(block: Block, frame: ScanFrame, depth: FloatArray) {
        val m = frame.pose
        val sharp = frame.sharpness / middleSharpness
        for (i in 0 until 512) {
            val dx = (block.x * 8 + (i and 7)) * voxel - m[12]
            val dy = (block.y * 8 + (i shr 3 and 7)) * voxel - m[13]
            val dz = (block.z * 8 + (i shr 6)) * voxel - m[14]
            val z = -(m[8] * dx + m[9] * dy + m[10] * dz)
            if (z < 0.1f) continue
            val u = floor((m[0] * dx + m[1] * dy + m[2] * dz) / z * frame.focalX + frame.centerX).toInt()
            val v = floor(-(m[4] * dx + m[5] * dy + m[6] * dz) / z * frame.focalY + frame.centerY).toInt()
            if (u < 0 || v < 0 || u >= ScanFrame.WIDTH || v >= ScanFrame.HEIGHT) continue
            val p = v * ScanFrame.WIDTH + u
            val surface = depth[p]
            if (surface <= 0f) continue
            val front = surface - z
            if (front < -band) continue
            val value = minOf(1f, front / band)
            // 近くから見た結果ほど信用する。面の裏側は控えめにする
            var w = 1f / (0.1f + surface * surface)
            if (front < 0) w *= 1f + front / band * 0.8f
            val total = block.weight[i] + w
            val t = w / total
            block.distance[i] += (value - block.distance[i]) * t
            block.weight[i] = total
            if (block.seen[i] < 100) block.seen[i]++
            if (abs(front) < band * 0.75f) {
                // 色は平均するとぼやけるので、近くて鮮明なコマの色をほぼそのまま使う
                val quality = minOf(4f, sharp / (0.3f + surface))
                val power = quality * quality * quality * quality
                val strong = power * power + 1e-9f
                val colorTotal = block.colorWeight[i] + strong
                val mix = strong / colorTotal
                block.colorWeight[i] = colorTotal
                for (c in 0..2) {
                    val old = block.color[i * 3 + c].toInt() and 255
                    val new = frame.color[p * 3 + c].toInt() and 255
                    block.color[i * 3 + c] = (old + (new - old) * mix + 0.5f).toInt().toByte()
                }
            }
        }
    }

    // ---- 3. 面づくり ----

    /** かたまりと、その右・上・奥の1マス分をまとめて取り出す。見ていないマスは NaN。 */
    private fun gather(block: Block, minimum: Int): FloatArray {
        val out = FloatArray(729)
        val around = arrayOfNulls<Block>(8)
        for (n in 0..7) {
            around[n] = blocks[key(block.x + (n and 1), block.y + (n shr 1 and 1), block.z + (n shr 2))]
        }
        for (z in 0..8) for (y in 0..8) for (x in 0..8) {
            val source = around[(x shr 3) or (y shr 3 shl 1) or (z shr 3 shl 2)]
            val i = (x and 7) or (y and 7 shl 3) or (z and 7 shl 6)
            out[z * 81 + y * 9 + x] =
                if (source == null || source.seen[i] < minimum) Float.NaN else source.distance[i]
        }
        return out
    }

    private fun buildMesh(good: List<ScanFrame>): ScanMesh {
        // 1コマにしか映っていない所は、ずれが混ざりやすいので使わない
        val minimum = if (good.size >= 6) 2 else 1
        val positions = FloatList()
        val colors = ByteList()
        val list = blocks.values.toTypedArray()

        // 面が通るマスごとに点を1つ置く
        for (block in list) {
            val near = gather(block, minimum)
            for (i in 0 until 512) {
                val x = i and 7
                val y = i shr 3 and 7
                val z = i shr 6
                if (!placePoint(near, x, y, z)) continue
                var points = block.point
                if (points == null) {
                    points = IntArray(512) { -1 }
                    block.point = points
                }
                points[i] = positions.size / 3
                positions.add((block.x * 8 + x + found[0]) * voxel)
                positions.add((block.y * 8 + y + found[1]) * voxel)
                positions.add((block.z * 8 + z + found[2]) * voxel)
                for (c in 0..2) colors.add(block.color[i * 3 + c])
            }
        }

        // 面を横切る辺のまわりの4点を、四角形としてつなぐ
        val triangles = IntList()
        for (block in list) {
            val near = gather(block, minimum)
            for (i in 0 until 512) {
                val x = i and 7
                val y = i shr 3 and 7
                val z = i shr 6
                val here = near[z * 81 + y * 9 + x]
                if (here.isNaN()) continue
                for (axis in 0..2) {
                    val next = near[(z + (axis shr 1)) * 81 + (y + (axis and 1)) * 9 + x + (if (axis == 0) 1 else 0)]
                    if (next.isNaN() || (here < 0) == (next < 0)) continue
                    val gx = block.x * 8 + x
                    val gy = block.y * 8 + y
                    val gz = block.z * 8 + z
                    val corner = IntArray(4)
                    var complete = true
                    for (n in 0..3) {
                        // 辺に垂直な2方向(u, v)に、(-1,-1) (0,-1) (0,0) (-1,0) の順で回る
                        val u = if (n == 1 || n == 2) 0 else -1
                        val v = if (n >= 2) 0 else -1
                        corner[n] = when (axis) {
                            0 -> pointAt(gx, gy + u, gz + v)
                            1 -> pointAt(gx + v, gy, gz + u)
                            else -> pointAt(gx + u, gy + v, gz)
                        }
                        if (corner[n] < 0) complete = false
                    }
                    if (!complete) continue
                    if (here < 0) {
                        triangles.add(corner[0]); triangles.add(corner[1]); triangles.add(corner[2])
                        triangles.add(corner[0]); triangles.add(corner[2]); triangles.add(corner[3])
                    } else {
                        triangles.add(corner[0]); triangles.add(corner[2]); triangles.add(corner[1])
                        triangles.add(corner[0]); triangles.add(corner[3]); triangles.add(corner[2])
                    }
                }
            }
        }
        blocks.clear()

        val viewFrom = FloatArray(3)
        for (frame in good) for (c in 0..2) viewFrom[c] += frame.pose[12 + c] / good.size
        return tidy(positions.toArray(), colors.toArray(), triangles.toArray(), viewFrom)
    }

    private val found = FloatArray(3)

    /** マスの12本の辺のうち、面が横切る点の平均を found に入れる。 */
    private fun placePoint(near: FloatArray, x: Int, y: Int, z: Int): Boolean {
        val base = z * 81 + y * 9 + x
        var negative = 0
        for (n in 0..7) {
            val value = near[base + (n and 1) + (n shr 1 and 1) * 9 + (n shr 2) * 81]
            if (value.isNaN()) return false
            if (value < 0) negative++
        }
        if (negative == 0 || negative == 8) return false
        var count = 0
        found.fill(0f)
        for (n in 0..7) {
            for (axis in 0..2) {
                if (n shr axis and 1 == 1) continue
                val a = near[base + (n and 1) + (n shr 1 and 1) * 9 + (n shr 2) * 81]
                val m = n or (1 shl axis)
                val b = near[base + (m and 1) + (m shr 1 and 1) * 9 + (m shr 2) * 81]
                if ((a < 0) == (b < 0)) continue
                val t = a / (a - b)
                for (c in 0..2) found[c] += (n shr c and 1) + (if (c == axis) t else 0f)
                count++
            }
        }
        for (c in 0..2) found[c] /= count.toFloat()
        return true
    }

    private fun pointAt(x: Int, y: Int, z: Int): Int {
        val block = blocks[key(x shr 3, y shr 3, z shr 3)] ?: return -1
        val points = block.point ?: return -1
        return points[(x and 7) or (y and 7 shl 3) or (z and 7 shl 6)]
    }

    /** 小さな切れ端を取り除き、少しなめらかにして、面の向きを求める。 */
    private fun tidy(positions: FloatArray, colors: ByteArray, triangles: IntArray, viewFrom: FloatArray): ScanMesh {
        val count = positions.size / 3
        val parent = IntArray(count) { it }
        fun root(start: Int): Int {
            var i = start
            while (parent[i] != i) {
                parent[i] = parent[parent[i]]
                i = parent[i]
            }
            return i
        }
        for (i in triangles.indices step 3) {
            val a = root(triangles[i])
            parent[root(triangles[i + 1])] = a
            parent[root(triangles[i + 2])] = a
        }
        val sizes = IntArray(count)
        for (i in 0 until count) sizes[root(i)]++

        val renamed = IntArray(count) { -1 }
        var kept = 0
        for (i in 0 until count) {
            if (sizes[root(i)] >= 100) {
                renamed[i] = kept
                kept++
            }
        }
        if (kept == 0) throw IllegalStateException("面を作れませんでした。もう少し近くで、ゆっくり撮ってください")
        var p = FloatArray(kept * 3)
        val c = ByteArray(kept * 3)
        for (i in 0 until count) {
            if (renamed[i] < 0) continue
            for (k in 0..2) {
                p[renamed[i] * 3 + k] = positions[i * 3 + k]
                c[renamed[i] * 3 + k] = colors[i * 3 + k]
            }
        }
        val t = IntList()
        for (i in triangles.indices step 3) {
            if (renamed[triangles[i]] < 0) continue
            for (k in 0..2) t.add(renamed[triangles[i + k]])
        }
        val index = t.toArray()

        for (round in 0 until 2) p = smooth(p, index)

        val normals = FloatArray(kept * 3)
        for (i in index.indices step 3) {
            val a = index[i] * 3
            val b = index[i + 1] * 3
            val d = index[i + 2] * 3
            val ux = p[b] - p[a]
            val uy = p[b + 1] - p[a + 1]
            val uz = p[b + 2] - p[a + 2]
            val vx = p[d] - p[a]
            val vy = p[d + 1] - p[a + 1]
            val vz = p[d + 2] - p[a + 2]
            val nx = uy * vz - uz * vy
            val ny = uz * vx - ux * vz
            val nz = ux * vy - uy * vx
            for (corner in intArrayOf(a, b, d)) {
                normals[corner] += nx
                normals[corner + 1] += ny
                normals[corner + 2] += nz
            }
        }
        for (i in normals.indices step 3) {
            val length = sqrt(
                normals[i] * normals[i] + normals[i + 1] * normals[i + 1] + normals[i + 2] * normals[i + 2]
            )
            if (length > 0f) for (k in 0..2) normals[i + k] /= length
        }
        return ScanMesh(p, normals, c, index, place.lineSpacing, viewFrom)
    }

    private fun smooth(p: FloatArray, index: IntArray): FloatArray {
        val sum = FloatArray(p.size)
        val count = IntArray(p.size / 3)
        for (i in index.indices step 3) {
            for (k in 0..2) {
                val a = index[i + k]
                val b = index[i + (k + 1) % 3]
                for (c in 0..2) {
                    sum[a * 3 + c] += p[b * 3 + c]
                    sum[b * 3 + c] += p[a * 3 + c]
                }
                count[a]++
                count[b]++
            }
        }
        val out = p.copyOf()
        for (i in count.indices) {
            if (count[i] == 0) continue
            for (c in 0..2) out[i * 3 + c] += (sum[i * 3 + c] / count[i] - p[i * 3 + c]) * 0.5f
        }
        return out
    }

    private fun parallel(count: Int, action: (Int) -> Unit) {
        IntStream.range(0, count).parallel().forEach { action(it) }
    }

    companion object {
        /** メモリを使いすぎないための上限(1つ約8KB) */
        private const val MAX_BLOCKS = 30000
    }
}

/** 長さが決まっていない数の並び。 */
private class FloatList {
    private var data = FloatArray(4096)
    var size = 0
        private set

    fun add(value: Float) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun toArray(): FloatArray = data.copyOf(size)
}

private class IntList {
    private var data = IntArray(4096)
    private var size = 0

    fun add(value: Int) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun toArray(): IntArray = data.copyOf(size)
}

private class ByteList {
    private var data = ByteArray(4096)
    private var size = 0

    fun add(value: Byte) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun toArray(): ByteArray = data.copyOf(size)
}
