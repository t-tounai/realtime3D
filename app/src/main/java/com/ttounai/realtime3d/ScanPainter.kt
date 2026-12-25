package com.ttounai.realtime3d

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** できた面を1コマずつ見比べ、写真と食い違う面を消して、色を付ける。 */
class ScanPainter(private val frames: List<ScanFrame>, private val place: ScanPlace) {
    companion object {
        /** 明るさをなめらかにする範囲(画素) */
        private const val SOFT = 24
        /** AIの奥行きと面のずれが、この割合までなら同じ面とみなす */
        private const val SAME = 0.04f
    }

    // 点がコマのどこに見えるか
    private class View {
        var x = 0f
        var y = 0f
        var z = 0f
    }

    private fun look(frame: ScanFrame, p: FloatArray, i: Int, view: View): Boolean {
        val m = frame.pose
        val dx = p[i * 3] - m[12]
        val dy = p[i * 3 + 1] - m[13]
        val dz = p[i * 3 + 2] - m[14]
        view.z = -(m[8] * dx + m[9] * dy + m[10] * dz)
        if (view.z < 0.1f) return false
        view.x = (m[0] * dx + m[1] * dy + m[2] * dz) / view.z * frame.focalX + frame.centerX
        view.y = -(m[4] * dx + m[5] * dy + m[6] * dz) / view.z * frame.focalY + frame.centerY
        return view.x >= 4 && view.y >= 4 && view.x < ScanFrame.WIDTH - 4 && view.y < ScanFrame.HEIGHT - 4
    }

    /** 「ここには何もなく、奥が見えている」と言うコマのほうが多い面を除く。 */
    fun removeWrong(positions: FloatArray, triangles: IntArray): IntArray {
        val count = positions.size / 3
        val wrong = BooleanArray(count)
        parallel(count) { i ->
            val view = View()
            var same = 0
            var through = 0
            for (frame in frames) {
                if (!look(frame, positions, i, view)) continue
                val depth = frame.depthAt(view.x.toInt(), view.y.toInt())
                if (depth <= 0f) continue
                val gap = depth / view.z - 1
                if (abs(gap) < SAME) same++ else if (gap > SAME * 2) through++
            }
            wrong[i] = through > same
        }
        val keep = (0 until triangles.size / 3).filter { t ->
            !wrong[triangles[t * 3]] && !wrong[triangles[t * 3 + 1]] && !wrong[triangles[t * 3 + 2]]
        }
        return IntArray(keep.size * 3) { triangles[keep[it / 3] * 3 + it % 3] }
    }

    /**
     * 細かい模様は、一番よく写った1コマから取る。混ぜると文字がぼやけるため。
     * 大まかな明るさは、何コマも混ぜて継ぎ目を目立たなくする。
     */
    fun paint(mesh: ScanMesh) {
        val gains = matchBrightness(mesh)
        val count = mesh.pointCount
        val soft = FloatArray(count * 3)
        val softWeight = FloatArray(count)
        val fine = FloatArray(count * 3)
        val fineWeight = FloatArray(count)
        // メモリを減らすため、1コマずつ処理する
        for ((f, frame) in frames.withIndex()) {
            val blurred = blur(frame.color)
            parallelRanges(count) { from, to ->
                val view = View()
                for (i in from until to) {
                    val weight = quality(mesh, frame, i, view)
                    if (weight <= 0f) continue
                    val best = weight > fineWeight[i]
                    for (c in 0..2) {
                        val smooth = between(view.x, view.y) { p -> blurred[p * 3 + c].toInt() and 255 } * gains[f * 3 + c]
                        soft[i * 3 + c] += weight * weight * smooth
                        if (best) {
                            val value = between(view.x, view.y) { p -> frame.color[p * 3 + c].toInt() and 255 } * gains[f * 3 + c]
                            fine[i * 3 + c] = value - smooth
                        }
                    }
                    softWeight[i] += weight * weight
                    if (best) fineWeight[i] = weight
                }
            }
        }
        // どのコマからもはっきり見えない点は、まわりの色で埋める
        val out = FloatArray(count * 3)
        val done = BooleanArray(count) { softWeight[it] > 0 }
        for (i in 0 until count) if (done[i]) {
            for (c in 0..2) out[i * 3 + c] = soft[i * 3 + c] / softWeight[i] + fine[i * 3 + c]
        }
        fillRest(mesh.triangles, out, done)
        for (i in out.indices) mesh.colors[i] = out[i].coerceIn(0f, 255f).toInt().toByte()
    }

    /** その点がどれだけよく写っているか。見えないときは 0 */
    private fun quality(mesh: ScanMesh, frame: ScanFrame, i: Int, view: View): Float {
        if (!look(frame, mesh.positions, i, view)) return 0f
        // 手前の物に隠れていないか。縁のにじみも避けるため、まわりも見る
        for (n in 0..4) {
            val x = view.x.toInt() + (if (n == 1) -3 else if (n == 2) 3 else 0)
            val y = view.y.toInt() + (if (n == 3) -3 else if (n == 4) 3 else 0)
            val depth = frame.depthAt(x, y)
            if (depth <= 0f || depth < view.z * (1 - SAME * 1.5f)) return 0f
            if (n == 0 && depth > view.z * (1 + SAME * 2)) return 0f
        }
        val m = frame.pose
        val dx = m[12] - mesh.positions[i * 3]
        val dy = m[13] - mesh.positions[i * 3 + 1]
        val dz = m[14] - mesh.positions[i * 3 + 2]
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        val facing = (dx * mesh.normals[i * 3] + dy * mesh.normals[i * 3 + 1] + dz * mesh.normals[i * 3 + 2]) / length
        if (facing < 0.1f) return 0f
        // 画面の端で急に切り替わらないよう、少しずつ弱める
        val edge = minOf(minOf(view.x, ScanFrame.WIDTH - view.x), minOf(view.y, ScanFrame.HEIGHT - view.y))
        return facing * frame.sharpness / (0.05f * place.farthest + view.z) * minOf(1f, edge / 40f)
    }

    /** 自動露出などで変わる明るさと色味を、コマどうしでそろえる。 */
    private fun matchBrightness(mesh: ScanMesh): FloatArray {
        val logs = FloatArray(frames.size * 3)
        val step = maxOf(1, mesh.pointCount / 6000)
        val picked = IntArray(mesh.pointCount / step) { it * step }
        val values = Array(frames.size) { FloatArray(picked.size * 3) { Float.NaN } }
        val view = View()
        for ((f, frame) in frames.withIndex()) {
            val blurred = blur(frame.color)
            for ((k, i) in picked.withIndex()) {
                if (quality(mesh, frame, i, view) <= 0f) continue
                val p = view.y.toInt() * ScanFrame.WIDTH + view.x.toInt()
                // 暗すぎる所と白く飛んだ所は、比べても当てにならない
                val bright = (0..2).maxOf { blurred[p * 3 + it].toInt() and 255 }
                if (bright < 25 || bright > 245) continue
                for (c in 0..2) values[f][k * 3 + c] = ln((blurred[p * 3 + c].toInt() and 255) + 4f)
            }
        }
        for (round in 0 until 15) {
            val mean = FloatArray(picked.size * 3)
            for (k in mean.indices) {
                var sum = 0f
                var count = 0
                for (f in frames.indices) if (!values[f][k].isNaN()) {
                    sum += values[f][k] + logs[f * 3 + k % 3]
                    count++
                }
                mean[k] = if (count >= 2) sum / count else Float.NaN
            }
            for (f in frames.indices) for (c in 0..2) {
                val gaps = (c until mean.size step 3)
                    .filter { !mean[it].isNaN() && !values[f][it].isNaN() }.map { mean[it] - values[f][it] }.sorted()
                // 重なりが少ないコマは、大きく変えない
                logs[f * 3 + c] = if (gaps.isEmpty()) 0f else gaps[gaps.size / 2] * gaps.size / (gaps.size + 30f)
            }
        }
        return FloatArray(logs.size) { exp(logs[it].coerceIn(-0.7f, 0.7f)) }
    }

    /** 正方形の範囲の平均。横と縦に分けて計算する。 */
    private fun blur(color: ByteArray): ByteArray {
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        val middle = ByteArray(color.size)
        val out = ByteArray(color.size)
        slide(color, middle, w, h, 3, w * 3)
        slide(middle, out, h, w, w * 3, 3)
        return out
    }

    private fun slide(from: ByteArray, to: ByteArray, length: Int, lines: Int, step: Int, lineStep: Int) {
        parallel(lines) { line ->
            for (c in 0..2) {
                val start = line * lineStep + c
                var sum = 0
                var count = 0
                for (k in 0 until minOf(SOFT, length)) {
                    sum += from[start + k * step].toInt() and 255
                    count++
                }
                for (k in 0 until length) {
                    if (k + SOFT < length) {
                        sum += from[start + (k + SOFT) * step].toInt() and 255
                        count++
                    }
                    if (k - SOFT - 1 >= 0) {
                        sum -= from[start + (k - SOFT - 1) * step].toInt() and 255
                        count--
                    }
                    to[start + k * step] = (sum / count).toByte()
                }
            }
        }
    }

    private inline fun between(x: Float, y: Float, value: (Int) -> Int): Float {
        val ix = (x - 0.5f).toInt()
        val iy = (y - 0.5f).toInt()
        val tx = x - 0.5f - ix
        val ty = y - 0.5f - iy
        val p = iy * ScanFrame.WIDTH + ix
        val top = value(p) * (1 - tx) + value(p + 1) * tx
        val bottom = value(p + ScanFrame.WIDTH) * (1 - tx) + value(p + ScanFrame.WIDTH + 1) * tx
        return top * (1 - ty) + bottom * ty
    }

    private fun fillRest(triangles: IntArray, out: FloatArray, done: BooleanArray) {
        for (round in 0 until 30) {
            val sum = FloatArray(out.size)
            val count = IntArray(done.size)
            for (i in triangles.indices) {
                val a = triangles[i]
                val b = triangles[if (i % 3 == 2) i - 2 else i + 1]
                for ((to, from) in arrayOf(a to b, b to a)) {
                    if (done[to] || !done[from]) continue
                    for (c in 0..2) sum[to * 3 + c] += out[from * 3 + c]
                    count[to]++
                }
            }
            var changed = false
            for (i in done.indices) if (count[i] > 0) {
                for (c in 0..2) out[i * 3 + c] = sum[i * 3 + c] / count[i]
                done[i] = true
                changed = true
            }
            if (!changed) return
        }
    }

    private fun parallel(count: Int, action: (Int) -> Unit) {
        IntStream.range(0, count).parallel().forEach { action(it) }
    }

    private fun parallelRanges(count: Int, action: (Int, Int) -> Unit) {
        val size = 4096
        parallel((count + size - 1) / size) { action(it * size, minOf(count, it * size + size)) }
    }
}
