package com.ttounai.realtime3d

import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Test

/** 計算で作った机の上を周りから撮ったことにして、合成のずれを確かめる。 */
class ScanFusionTest {
    private val random = Random(1)

    /** 机(高さ0の板)と、箱、球、壁 */
    private fun distance(x: Float, y: Float, z: Float): Float {
        val desk = y
        val box = boxDistance(x + 0.18f, y - 0.09f, z - 0.02f, 0.10f, 0.09f, 0.06f)
        val tall = boxDistance(x - 0.05f, y - 0.14f, z + 0.18f, 0.05f, 0.14f, 0.05f)
        val bx = x - 0.2f
        val by = y - 0.08f
        val bz = z - 0.08f
        val ball = sqrt(bx * bx + by * by + bz * bz) - 0.08f
        return minOf(minOf(desk, box), minOf(tall, ball))
    }

    private fun boxDistance(x: Float, y: Float, z: Float, a: Float, b: Float, c: Float): Float {
        val dx = abs(x) - a
        val dy = abs(y) - b
        val dz = abs(z) - c
        val ox = maxOf(dx, 0f)
        val oy = maxOf(dy, 0f)
        val oz = maxOf(dz, 0f)
        return sqrt(ox * ox + oy * oy + oz * oz) + minOf(maxOf(dx, maxOf(dy, dz)), 0f)
    }

    /** 場所で決まる、大小の混ざった模様の明るさ */
    private fun texture(x: Float, y: Float, z: Float): Float {
        var sum = 0f
        for ((size, power) in listOf(0.05f to 0.4f, 0.02f to 0.35f, 0.008f to 0.25f)) {
            val a = Math.floor((x / size).toDouble()).toInt()
            val b = Math.floor((y / size).toDouble() + 0.5).toInt()
            val c = Math.floor((z / size).toDouble()).toInt()
            var h = a * 374761393 + b * 668265263 + c * 1274126177
            h = (h xor (h ushr 13)) * 1103515245
            sum += power * ((h xor (h ushr 16)) and 255) / 255f
        }
        return sum
    }

    /** 視線の方向へ、面に当たるまで進む。 */
    private fun hit(x: Float, y: Float, z: Float, dx: Float, dy: Float, dz: Float): Float {
        val norm = sqrt(dx * dx + dy * dy + dz * dz)
        var t = 0f
        for (step in 0 until 120) {
            val d = distance(x + dx * t, y + dy * t, z + dz * t)
            if (d < 0.0005f || t > 8f) break
            t += d / norm
        }
        return minOf(t, 8f)
    }

    private fun makeFrame(angle: Float, height: Float): ScanFrame {
        val ex = 0.75f * sin(angle)
        val ez = 0.75f * cos(angle)
        // 机の中央の少し上を向く
        val length = sqrt(ex * ex + (height - 0.05f) * (height - 0.05f) + ez * ez)
        val bx = ex / length
        val by = (height - 0.05f) / length
        val bz = ez / length
        val side = sqrt(bx * bx + bz * bz)
        val rx = bz / side
        val rz = -bx / side
        val ux = by * rz
        val uy = bz * rx - bx * rz
        val uz = -by * rx
        val pose = floatArrayOf(rx, 0f, rz, 0f, ux, uy, uz, 0f, bx, by, bz, 0f, ex, height, ez, 1f)
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        val focal = w * 0.78f
        val truth = FloatArray(w * h)
        val color = ByteArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val cx = (x + 0.5f - w / 2f) / focal
            val cy = -(y + 0.5f - h / 2f) / focal
            val dx = rx * cx + ux * cy - bx
            val dy = uy * cy - by
            val dz = rz * cx + uz * cy - bz
            val t = hit(ex, height, ez, dx, dy, dz)
            truth[y * w + x] = t
            val px = ex + dx * t
            val py = height + dy * t
            val pz = ez + dz * t
            val check = (Math.floor(px * 10.0).toInt() + Math.floor(pz * 10.0).toInt()) and 1
            val rgb = if (py < 0.003f) {
                if (check == 0) intArrayOf(150, 115, 80) else intArrayOf(190, 155, 115)
            } else if (px < -0.05f) {
                intArrayOf(60, 110, 200)
            } else if (px < 0.11f) {
                intArrayOf(220, 200, 60)
            } else {
                intArrayOf(210, 70, 60)
            }
            for (c in 0..2) color[(y * w + x) * 3 + c] = rgb[c].toByte()
        }
        val gw = ScanFrame.GRAY_WIDTH
        val gh = ScanFrame.GRAY_HEIGHT
        val gray = ByteArray(gw * gh) { i ->
            val cx = (i % gw + 0.5f - gw / 2f) / (focal * gw / w)
            val cy = -(i / gw + 0.5f - gh / 2f) / (focal * gw / w)
            val dx = rx * cx + ux * cy - bx
            val dy = uy * cy - by
            val dz = rz * cx + uz * cy - bz
            val t = hit(ex, height, ez, dx, dy, dz)
            val light = 30 + 190 * texture(ex + dx * t, height + dy * t, ez + dz * t) + 3 * random.nextGaussian()
            light.toInt().coerceIn(0, 255).toByte()
        }
        // AIの奥行き: コマごとに基準が違い、画面の場所で少しゆがむ
        val scale = 0.6f + 0.8f * random.nextFloat()
        val offset = 0.4f * random.nextFloat()
        val phase = random.nextFloat() * 6f
        val near = FloatArray(w * h) { i ->
            val bend = 1f + 0.03f * sin(phase + (i % w) * 0.01f) * cos((i / w) * 0.01f)
            (bend / truth[i] - offset) / scale + 0.004f * random.nextGaussian().toFloat()
        }
        // ARCoreの奥行き: 実機の記録と同じように、つやのある机の半分ほどが遠くに化ける
        val drift = 1f + 0.015f * random.nextGaussian().toFloat()
        val reference = FloatArray(ScanFrame.REF_WIDTH * ScanFrame.REF_HEIGHT) { i ->
            val x = i % ScanFrame.REF_WIDTH * 4 + 2
            val y = i / ScanFrame.REF_WIDTH * 4 + 2
            val z = truth[y * w + x] * drift * (1f + 0.02f * random.nextGaussian().toFloat())
            if ((x + y / 2 + (angle * 90).toInt()) % 300 > 150) z * 1.7f else if (z > 6f) 0f else z
        }
        // 位置のずれ 約8mm、向きのずれ 約0.5度
        for (c in 12..14) pose[c] += 0.008f * random.nextGaussian().toFloat()
        val wrong = FloatArray(3) { 0.009f * random.nextGaussian().toFloat() }
        for (k in 0..8 step 4) {
            val px = pose[k]
            val py = pose[k + 1]
            val pz = pose[k + 2]
            pose[k] = px + wrong[1] * pz - wrong[2] * py
            pose[k + 1] = py + wrong[2] * px - wrong[0] * pz
            pose[k + 2] = pz + wrong[0] * py - wrong[1] * px
        }
        return ScanFrame(focal, focal, w / 2f, h / 2f, pose, near, color, reference, 0.5f, gray)
    }

    /** 生データを書いて読み戻し、合成に必要な値が残っているか確かめる。 */
    @Test
    fun recordKeepsDepthAndPose() {
        val frame = makeFrame(0.3f, 0.5f)
        File("build/scan").mkdirs()
        val file = File("build/scan/record.zip")
        val record = ScanRecord(file, "\"format\":1")
        val jpeg = ByteArray(1000) { it.toByte() }
        record.add(frame, jpeg, "\"rotation\":90")
        record.add(frame, jpeg, "\"rotation\":90")
        record.finish()
        val zip = java.util.zip.ZipFile(file)
        assertTrue(zip.getInputStream(zip.getEntry("001.jpg")).readBytes().contentEquals(jpeg))
        val near = zip.getInputStream(zip.getEntry("001.near")).readBytes()
        println("1コマの奥行き ${zip.getEntry("001.near").compressedSize / 1024}KB")
        var worst = 0f
        for (y in 0 until ScanFrame.HEIGHT) {
            var value = 0
            for (x in 0 until ScanFrame.WIDTH) {
                val i = y * ScanFrame.WIDTH + x
                value += (near[i * 2].toInt() and 255) or (near[i * 2 + 1].toInt() shl 8)
                worst = maxOf(worst, abs(frame.nearLow + value * frame.nearStep * 8 - frame.nearAt(i)))
            }
        }
        assertTrue(worst < frame.nearStep * 9)
        val meta = zip.getInputStream(zip.getEntry("meta.json")).readBytes().decodeToString()
        assertTrue(meta.contains("\"name\":\"001\"") && meta.contains(frame.pose[12].toString()))
        zip.close()
        file.delete()
    }

    /** ぶれた画像ほど、鮮明さの値が小さくなるか。 */
    @Test
    fun blurLowersSharpness() {
        val w = 160
        val h = 120
        val rgba = ByteArray(w * h * 4) { random.nextInt(256).toByte() }
        val blurred = ByteArray(rgba.size) { i ->
            var sum = 0
            for (n in -2..2) sum += rgba[(i + n * 4).coerceIn(i % 4, rgba.size - 4 + i % 4)].toInt() and 255
            (sum / 5).toByte()
        }
        val before = ScanFrame.measureSharpness(rgba, w, h)
        val after = ScanFrame.measureSharpness(blurred, w, h)
        println("鮮明さ $before → $after")
        assertTrue(after < before * 0.7f)
    }

    @Test
    fun deskIsRebuiltWithoutDoubleSurfaces() {
        rebuild(makeFrames(50))
    }

    /** 乗り物の中のように、途中までARCoreの位置と向きが大きく狂っていても、写真から直せるか。 */
    @Test
    fun deskIsRebuiltWhenArCoreJumps() {
        val frames = makeFrames(40)
        for (i in 0 until 12) {
            frames[i].pose[12] += 11f - i * 0.5f
            frames[i].pose[13] += 0.05f * i
            // 上下の軸のまわりに約6度
            for (k in 0..8 step 4) {
                val x = frames[i].pose[k]
                val z = frames[i].pose[k + 2]
                frames[i].pose[k] = x * cos(0.1f) + z * sin(0.1f)
                frames[i].pose[k + 2] = z * cos(0.1f) - x * sin(0.1f)
            }
        }
        rebuild(frames)
        assertTrue(frames.count { it.usable } >= 36)
    }

    private fun makeFrames(count: Int) = List(count) { i -> makeFrame(i * 0.125f, 0.45f + 0.15f * sin(i * 0.4f)) }

    private fun rebuild(frames: List<ScanFrame>) {
        val start = System.nanoTime()
        val fusion = ScanFusion(frames, ScanPlace.DESK) { text ->
            if (!text.startsWith("合成")) println("%5.1f秒 %s".format((System.nanoTime() - start) / 1e9, text))
        }
        val mesh = fusion.run()
        println(fusion.summary + " 代用=" + fusion.backupCount)
        val seconds = (System.nanoTime() - start) / 1e9
        val errors = FloatArray(mesh.pointCount) { i ->
            abs(distance(mesh.positions[i * 3], mesh.positions[i * 3 + 1], mesh.positions[i * 3 + 2]))
        }
        errors.sort()
        val middle = errors[errors.size / 2]
        val worst = errors[errors.size * 95 / 100]
        println("usable=${frames.count { it.usable }} points=${mesh.pointCount} triangles=${mesh.triangles.size / 3}")
        println("ずれ 中央値=${middle * 1000}mm 95%=${worst * 1000}mm 時間=${seconds}s")

        // 面の表が外側を向いているか
        var outward = 0
        for (i in 0 until mesh.pointCount) {
            val e = 0.004f
            val x = mesh.positions[i * 3]
            val y = mesh.positions[i * 3 + 1]
            val z = mesh.positions[i * 3 + 2]
            val ahead = distance(x + mesh.normals[i * 3] * e, y + mesh.normals[i * 3 + 1] * e, z + mesh.normals[i * 3 + 2] * e)
            if (ahead > distance(x, y, z)) outward++
        }
        println("外向きの割合=${outward.toFloat() / mesh.pointCount}")

        val folder = File("build/scan")
        folder.mkdirs()
        val file = File(folder, "desk.r3d")
        mesh.save(file)
        val again = ScanMesh.load(file)
        assertTrue(again.positions.contentEquals(mesh.positions) && again.triangles.contentEquals(mesh.triangles))
        assertTrue(middle < 0.006f)
        assertTrue(worst < 0.02f)
        assertTrue(outward > mesh.pointCount * 0.9)
    }
}
