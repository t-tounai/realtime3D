package com.ttounai.realtime3d

import android.media.Image
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.acos
import kotlin.math.sqrt

/** ARCoreの映像と位置から、合成に使うコマを選んで残す。 */
class ArRecorder(
    private val engine: DepthEngine,
    private val worker: Executor,
    private val onError: (Throwable) -> Unit
) {
    companion object {
        const val MAX_FRAMES = 120
        /** 形がきれいに出る目安。これより少ないと画面で知らせる */
        const val ENOUGH_FRAMES = 20
        private const val MOVE = 0.04f
        private const val TURN_DEGREES = 4f
        /** 露光中に像が動いた量(画素)。これを超えるコマは、止まるまで待つ */
        private const val BLUR_LIMIT = 2.5f
        /** 待っている間に離れすぎたとき、ここまでは許す */
        private const val BLUR_LIMIT_LATE = 6f
    }

    @Volatile var recording = false
    /** 記録したコマ。worker スレッドだけが触る */
    val frames = ArrayList<ScanFrame>()
    @Volatile var frameCount = 0
        private set

    private val reader = FrameReader()
    private val busy = AtomicBoolean(false)
    private var lastPose: FloatArray? = null
    private var previousPose: FloatArray? = null
    private var previousTime = 0L
    private var usualDepth = 0.7f

    /** 動きが速く、鮮明なコマを待っている間は true */
    @Volatile var tooFast = false
        private set

    /** 生データの書き出し先。worker スレッドだけが触る */
    private var record: ScanRecord? = null

    /** file: 生データの保存先、header: 記録全体の情報(JSONの項目) */
    fun start(file: File, header: String) {
        lastPose = null
        previousPose = null
        tooFast = false
        frameCount = 0
        worker.execute {
            cancelRecord()
            frames.clear()
            try {
                record = ScanRecord(file, header)
            } catch (e: Exception) {
                onError(e)
            }
        }
        recording = true
    }

    /** worker スレッドから呼ぶ。生データを書き終える。 */
    fun finishRecord() {
        val current = record
        record = null
        if (current != null) current.finish()
    }

    /** worker スレッドから呼ぶ。生データを捨てる。 */
    fun cancelRecord() {
        val current = record
        record = null
        if (current != null) current.cancel()
    }

    /** 描画スレッドから毎コマ呼ばれる。rotation: 映像を正しい向きにする回転角 */
    fun offer(frame: Frame, rotation: Int) {
        if (!recording || frameCount >= MAX_FRAMES) return
        val camera = frame.camera
        if (camera.trackingState != TrackingState.TRACKING) return
        val pose = FloatArray(16)
        camera.pose.toMatrix(pose, 0)
        val blur = measureBlur(frame, pose)
        val last = lastPose
        if (last != null && !movedEnough(last, pose, 1f)) {
            tooFast = false
            return
        }
        // 必要な量だけ動いたら、ぶれの少ない瞬間を待って残す
        val late = last != null && movedEnough(last, pose, 2f)
        if (blur > (if (late) BLUR_LIMIT_LATE else BLUR_LIMIT)) {
            tooFast = true
            return
        }
        if (!busy.compareAndSet(false, true)) return

        var image: Image? = null
        try {
            // ARCoreの奥行きは予備なので、まだ出ていなければ「不明」のまま残す
            val reference = readReference(frame) ?: FloatArray(ScanFrame.REF_WIDTH * ScanFrame.REF_HEIGHT)
            image = frame.acquireCameraImage()
            reader.read(image, rotation)
            val intrinsics = camera.imageIntrinsics
            val size = intrinsics.imageDimensions
            val sx = ScanFrame.WIDTH / size[0].toFloat()
            val sy = ScanFrame.HEIGHT / size[1].toFloat()
            val focal = intrinsics.focalLength
            val center = intrinsics.principalPoint
            lastPose = pose
            tooFast = false
            usualDepth = middleOf(reference)
            val time = frame.timestamp
            worker.execute {
                try {
                    val depth = engine.run(reader.rgb, reader.portrait)
                    if (recording) {
                        val made = ScanFrame(
                            focal[0] * sx, focal[1] * sy, center[0] * sx, center[1] * sy, pose,
                            toSensorDepth(depth, rotation),
                            reader.sensorColor(ScanFrame.WIDTH, ScanFrame.HEIGHT),
                            reference, reader.sharpness(),
                            reader.sensorGray(ScanFrame.GRAY_WIDTH, ScanFrame.GRAY_HEIGHT)
                        )
                        frames.add(made)
                        frameCount = frames.size
                        saveRecord(made, "\"rotation\":$rotation,\"time\":$time,\"blur\":$blur")
                    }
                } catch (e: Throwable) {
                    onError(e)
                } finally {
                    busy.set(false)
                }
            }
        } catch (e: NotYetAvailableException) {
            busy.set(false)
        } catch (e: Throwable) {
            busy.set(false)
            onError(e)
        } finally {
            if (image != null) image.close()
        }
    }

    /** 生データを書けなくても(空き容量不足など)、記録と合成は続ける。 */
    private fun saveRecord(frame: ScanFrame, extra: String) {
        val current = record ?: return
        try {
            current.add(frame, reader.jpeg(), extra)
        } catch (e: Exception) {
            cancelRecord()
            onError(e)
        }
    }

    /** 直前のコマからの動きと露光時間から、像が何画素ぶれるかを見積もる。 */
    private fun measureBlur(frame: Frame, pose: FloatArray): Float {
        val before = previousPose
        val seconds = (frame.timestamp - previousTime) / 1e9f
        previousPose = pose
        previousTime = frame.timestamp
        if (before == null || seconds <= 0f || seconds > 0.3f) return 0f
        val exposure = try {
            frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) / 1e9f
        } catch (e: Exception) {
            1f / 50f
        }
        val focal = frame.camera.imageIntrinsics.focalLength[0]
        // 画面中央と上下左右の5点が、どれだけ動いて見えるか
        var sum = 0f
        for (n in 0..4) {
            val x = (if (n == 1) -0.35f else if (n == 2) 0.35f else 0f) * usualDepth
            val y = (if (n == 3) -0.25f else if (n == 4) 0.25f else 0f) * usualDepth
            val z = -usualDepth
            val dx = before[0] * x + before[4] * y + before[8] * z + before[12] - pose[12]
            val dy = before[1] * x + before[5] * y + before[9] * z + before[13] - pose[13]
            val dz = before[2] * x + before[6] * y + before[10] * z + before[14] - pose[14]
            val ahead = -(pose[8] * dx + pose[9] * dy + pose[10] * dz)
            if (ahead < 0.05f) return 100f
            val u = (pose[0] * dx + pose[1] * dy + pose[2] * dz) / ahead - x / usualDepth
            val v = (pose[4] * dx + pose[5] * dy + pose[6] * dz) / ahead - y / usualDepth
            sum += sqrt(u * u + v * v)
        }
        return sum / 5 * focal / seconds * minOf(exposure, seconds)
    }

    private fun middleOf(reference: FloatArray): Float {
        val valid = reference.filter { it > 0f }.sorted()
        return if (valid.isEmpty()) usualDepth else valid[valid.size / 2].coerceIn(0.2f, 5f)
    }

    /** times: 基準の何倍動いたら「動いた」とみなすか */
    private fun movedEnough(a: FloatArray, b: FloatArray, times: Float): Boolean {
        val x = a[12] - b[12]
        val y = a[13] - b[13]
        val z = a[14] - b[14]
        if (sqrt(x * x + y * y + z * z) > MOVE * times) return true
        // 回転の大きさは、回転行列どうしの積の対角の和から求まる
        var trace = 0f
        for (i in intArrayOf(0, 1, 2, 4, 5, 6, 8, 9, 10)) trace += a[i] * b[i]
        val angle = Math.toDegrees(acos(((trace - 1) / 2).coerceIn(-1f, 1f).toDouble()))
        return angle > TURN_DEGREES * times
    }

    /** ARCoreの奥行き(mm)を、カメラ画像の向きの粗い格子に並べ直す。 */
    private fun readReference(frame: Frame): FloatArray? {
        val image = try {
            frame.acquireDepthImage16Bits()
        } catch (e: NotYetAvailableException) {
            return null
        }
        try {
            val w = ScanFrame.REF_WIDTH
            val h = ScanFrame.REF_HEIGHT
            val size = frame.camera.imageIntrinsics.imageDimensions
            val from = FloatArray(w * h * 2)
            for (y in 0 until h) for (x in 0 until w) {
                from[(y * w + x) * 2] = (x + 0.5f) / w * size[0]
                from[(y * w + x) * 2 + 1] = (y + 0.5f) / h * size[1]
            }
            // 奥行き画像は、カメラ画像と切り取り範囲が違うことがある
            val to = FloatArray(from.size)
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_PIXELS, from, Coordinates2d.TEXTURE_NORMALIZED, to
            )
            val plane = image.planes[0]
            val buffer = plane.buffer.order(java.nio.ByteOrder.nativeOrder())
            val out = FloatArray(w * h)
            var valid = 0
            for (i in out.indices) {
                val u = to[i * 2]
                val v = to[i * 2 + 1]
                if (u < 0f || v < 0f || u >= 1f || v >= 1f) continue
                val x = (u * image.width).toInt()
                val y = (v * image.height).toInt()
                val mm = buffer.getShort(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFFFF
                if (mm > 0) {
                    out[i] = mm / 1000f
                    valid++
                }
            }
            return if (valid > 0) out else null
        } finally {
            image.close()
        }
    }

    /** AIの奥行き(正しい向き)を、カメラ画像(回転前)の向きに戻す。間の値はなめらかにつなぐ。 */
    private fun toSensorDepth(depth: DepthResult, rotation: Int): FloatArray {
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val sv = (y + 0.5f) / h
            for (x in 0 until w) {
                val su = (x + 0.5f) / w
                val u: Float
                val v: Float
                when (rotation) {
                    90 -> { u = 1f - sv; v = su }
                    180 -> { u = 1f - su; v = 1f - sv }
                    270 -> { u = sv; v = 1f - su }
                    else -> { u = su; v = sv }
                }
                val px = (u * depth.width - 0.5f).coerceIn(0f, depth.width - 1.001f)
                val py = (v * depth.height - 0.5f).coerceIn(0f, depth.height - 1.001f)
                val ix = px.toInt()
                val iy = py.toInt()
                val tx = px - ix
                val ty = py - iy
                val i = iy * depth.width + ix
                val top = depth.values[i] * (1 - tx) + depth.values[i + 1] * tx
                val bottom = depth.values[i + depth.width] * (1 - tx) + depth.values[i + depth.width + 1] * tx
                out[y * w + x] = top * (1 - ty) + bottom * ty
            }
        }
        return out
    }
}
