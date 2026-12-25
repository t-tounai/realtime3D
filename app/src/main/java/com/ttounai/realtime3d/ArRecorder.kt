package com.ttounai.realtime3d

import android.media.Image
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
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
        const val MAX_FRAMES = 100
        private const val MOVE = 0.10f
        private const val TURN_DEGREES = 10f
    }

    @Volatile var recording = false
    /** 記録したコマ。worker スレッドだけが触る */
    val frames = ArrayList<ScanFrame>()
    @Volatile var frameCount = 0
        private set

    private val reader = FrameReader()
    private val busy = AtomicBoolean(false)
    private var lastPose: FloatArray? = null

    fun start() {
        lastPose = null
        frameCount = 0
        worker.execute { frames.clear() }
        recording = true
    }

    /** 描画スレッドから毎コマ呼ばれる。rotation: 映像を正しい向きにする回転角 */
    fun offer(frame: Frame, rotation: Int) {
        if (!recording || frameCount >= MAX_FRAMES) return
        val camera = frame.camera
        if (camera.trackingState != TrackingState.TRACKING) return
        val pose = FloatArray(16)
        camera.pose.toMatrix(pose, 0)
        val last = lastPose
        if (last != null && !movedEnough(last, pose)) return
        if (!busy.compareAndSet(false, true)) return

        var image: Image? = null
        try {
            val reference = readReference(frame)
            // ARCoreの奥行きがまだ出ていないコマは残さない
            if (reference == null) {
                busy.set(false)
                return
            }
            image = frame.acquireCameraImage()
            reader.read(image, rotation)
            val intrinsics = camera.imageIntrinsics
            val size = intrinsics.imageDimensions
            val sx = ScanFrame.WIDTH / size[0].toFloat()
            val sy = ScanFrame.HEIGHT / size[1].toFloat()
            val focal = intrinsics.focalLength
            val center = intrinsics.principalPoint
            lastPose = pose
            worker.execute {
                try {
                    val depth = engine.run(reader.rgb, reader.portrait)
                    if (recording) {
                        frames.add(
                            ScanFrame(
                                focal[0] * sx, focal[1] * sy, center[0] * sx, center[1] * sy, pose,
                                toSensorDepth(depth, rotation), toSensorColor(reader.rgb, rotation), reference
                            )
                        )
                        frameCount = frames.size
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

    private fun movedEnough(a: FloatArray, b: FloatArray): Boolean {
        val x = a[12] - b[12]
        val y = a[13] - b[13]
        val z = a[14] - b[14]
        if (sqrt(x * x + y * y + z * z) > MOVE) return true
        // 回転の大きさは、回転行列どうしの積の対角の和から求まる
        var trace = 0f
        for (i in intArrayOf(0, 1, 2, 4, 5, 6, 8, 9, 10)) trace += a[i] * b[i]
        val angle = Math.toDegrees(acos(((trace - 1) / 2).coerceIn(-1f, 1f).toDouble()))
        return angle > TURN_DEGREES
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
            return if (valid >= 250) out else null
        } finally {
            image.close()
        }
    }

    /** カメラ画像上の位置(0〜1)が、正しい向きに直した画像のどこにあたるか。 */
    private inline fun uprightIndex(x: Int, y: Int, width: Int, height: Int, rotation: Int): Int {
        val su = (x + 0.5f) / ScanFrame.WIDTH
        val sv = (y + 0.5f) / ScanFrame.HEIGHT
        val u: Float
        val v: Float
        when (rotation) {
            90 -> { u = 1f - sv; v = su }
            180 -> { u = 1f - su; v = 1f - sv }
            270 -> { u = sv; v = 1f - su }
            else -> { u = su; v = sv }
        }
        val px = (u * width).toInt().coerceIn(0, width - 1)
        val py = (v * height).toInt().coerceIn(0, height - 1)
        return py * width + px
    }

    private fun toSensorDepth(depth: DepthResult, rotation: Int): FloatArray {
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        return FloatArray(w * h) { i ->
            depth.values[uprightIndex(i % w, i / w, depth.width, depth.height, rotation)]
        }
    }

    private fun toSensorColor(rgb: ByteArray, rotation: Int): ByteArray {
        val w = ScanFrame.WIDTH
        val h = ScanFrame.HEIGHT
        val out = ByteArray(w * h * 3)
        for (i in 0 until w * h) {
            val p = uprightIndex(i % w, i / w, DepthEngine.SIZE, DepthEngine.SIZE, rotation)
            for (c in 0..2) out[i * 3 + c] = rgb[p * 3 + c]
        }
        return out
    }
}
