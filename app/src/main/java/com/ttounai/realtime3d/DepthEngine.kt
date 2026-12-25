package com.ttounai.realtime3d

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.system.Os
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** AIが出した奥行き。値が大きいほど近い(実寸の距離ではない)。 */
class DepthResult(val values: FloatArray, val width: Int, val height: Int)

/** カメラ画像1枚から奥行きを推定する。すべて端末内で動き、通信はしない。 */
class DepthEngine private constructor(private val context: Context) {
    companion object {
        private var instance: DepthEngine? = null

        /** AIの準備には時間がかかるので、2つの画面で同じものを使い回す。 */
        @Synchronized
        fun shared(context: Context): DepthEngine {
            val current = instance ?: DepthEngine(context.applicationContext)
            instance = current
            return current
        }

        /** カメラ画像を渡すときの一辺の画素数。NPU版モデルの入力サイズと同じ。 */
        const val SIZE = 518
        /** NPU版がこれより遅ければ、NPUで動いていないとみなす。 */
        private const val TOO_SLOW_MS = 600L
        private const val NPU_NAME = "QNNExecutionProvider"
        /** NPU用ライブラリの登録は、アプリの起動ごとに1回だけ行う。 */
        private var npuRegistered = false
    }

    private val env = OrtEnvironment.getEnvironment()
    private val prefs = context.getSharedPreferences("engine", Context.MODE_PRIVATE)
    private var session: OrtSession? = null
    private var input: FloatBuffer = newBuffer(3 * SIZE * SIZE)

    var usingNpu = false
        private set
    /** NPUを使えなかった理由。問題がなければ空。 */
    var note = ""
        private set

    /** コピー用の詳しい記録。NPUを使えたときは空。 */
    var report = ""
        private set
    /** 版ごとに別の印にして、更新後はもう一度NPUを試す。 */
    private val tryingKey = "npuTrying" + appVersion()

    /** まだ準備していないときだけ準備する。 */
    @Synchronized
    fun openIfNeeded() {
        if (session == null) openAuto()
    }

    /** まずNPU版を試し、だめなら軽量版に切り替える。 */
    private fun openAuto() {
        // 前回、NPUの準備中にアプリが落ちていたら、繰り返さないように軽量版で始める
        if (prefs.getBoolean(tryingKey, false)) {
            openLite()
            note = "前回NPUの準備が途中で終わったため軽量版"
            report = makeReport(note)
            return
        }
        openNpu()
    }

    @Synchronized
    fun openNpu() {
        close()
        note = ""
        report = ""
        prefs.edit().putBoolean(tryingKey, true).commit()
        try {
            session = createNpuSession()
            usingNpu = true
            // 1回目は準備を含むので、2回目の時間で判定する
            val gray = ByteArray(3 * SIZE * SIZE) { 110 }
            run(gray, true)
            val start = System.nanoTime()
            run(gray, true)
            val ms = (System.nanoTime() - start) / 1_000_000
            if (ms > TOO_SLOW_MS) {
                throw IllegalStateException("NPUで動いていない(${ms}ms)")
            }
        } catch (e: Throwable) {
            val reason = e.message ?: e.javaClass.simpleName
            android.util.Log.w("realtime3D", "NPU版を使えない", e)
            for (file in context.filesDir.listFiles()!!) {
                if (file.name.endsWith("_ctx.onnx")) file.delete()
            }
            openLite()
            note = "NPU不可: " + reason.take(70)
            report = makeReport(reason)
        }
        prefs.edit().putBoolean(tryingKey, false).commit()
    }

    @Synchronized
    fun openLite() {
        close()
        note = ""
        report = ""
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(4)
        session = env.createSession(assetFile("depth_lite.onnx").path, options)
        usingNpu = false
    }

    private fun close() {
        val old = session
        session = null
        if (old != null) old.close()
    }

    /**
     * rgb: 正立させた SIZE x SIZE の画像(縦横比は無視して詰めたもの)
     * portrait: 元の画像が縦長かどうか
     */
    @Synchronized
    fun run(rgb: ByteArray, portrait: Boolean): DepthResult {
        val current = session ?: throw IllegalStateException("AIが未準備")
        val width: Int
        val height: Int
        if (usingNpu) {
            width = SIZE
            height = SIZE
            fillNpuInput(rgb)
        } else {
            width = if (portrait) 196 else 252
            height = if (portrait) 252 else 196
            fillLiteInput(rgb, width, height)
        }
        input.rewind()
        input.limit(3 * width * height)
        val shape = longArrayOf(1, 3, height.toLong(), width.toLong())
        val tensor = OnnxTensor.createTensor(env, input, shape)
        try {
            val output = current.run(mapOf(current.inputNames.first() to tensor))
            try {
                val values = FloatArray(width * height)
                (output.get(0) as OnnxTensor).floatBuffer.get(values)
                return DepthResult(values, width, height)
            } finally {
                output.close()
            }
        } finally {
            tensor.close()
            input.clear()
        }
    }

    /** NPU版は 0〜1 の値をそのまま受け取る。 */
    private fun fillNpuInput(rgb: ByteArray) {
        val count = SIZE * SIZE
        for (i in 0 until count) {
            for (c in 0..2) {
                input.put(c * count + i, (rgb[i * 3 + c].toInt() and 255) / 255f)
            }
        }
    }

    /** 軽量版は、縮小したうえで平均と標準偏差をそろえた値を受け取る。 */
    private fun fillLiteInput(rgb: ByteArray, width: Int, height: Int) {
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val count = width * height
        for (y in 0 until height) {
            val y0 = y * SIZE / height
            val y1 = (y + 1) * SIZE / height
            for (x in 0 until width) {
                val x0 = x * SIZE / width
                val x1 = (x + 1) * SIZE / width
                for (c in 0..2) {
                    var sum = 0
                    for (sy in y0 until y1) {
                        for (sx in x0 until x1) {
                            sum += rgb[(sy * SIZE + sx) * 3 + c].toInt() and 255
                        }
                    }
                    val average = sum / (255f * (y1 - y0) * (x1 - x0))
                    input.put(c * count + y * width + x, (average - mean[c]) / std[c])
                }
            }
        }
    }

    private fun createNpuSession(): OrtSession {
        val libraryDir = context.applicationInfo.nativeLibraryDir
        Os.setenv("ADSP_LIBRARY_PATH", libraryDir, true)

        // 初回に端末用へ変換した結果を保存しておき、2回目からの起動を速くする
        val prepared = File(context.filesDir, "depth_npu_" + appVersion() + "_ctx.onnx")
        if (prepared.exists()) {
            try {
                return env.createSession(prepared.path, npuOptions())
            } catch (e: Exception) {
                prepared.delete()
            }
        }
        for (file in context.filesDir.listFiles()!!) {
            if (file.name.endsWith("_ctx.onnx")) file.delete()
        }
        val options = npuOptions()
        options.addConfigEntry("ep.context_enable", "1")
        options.addConfigEntry("ep.context_embed_mode", "1")
        options.addConfigEntry("ep.context_file_path", prepared.path)
        return env.createSession(assetFile("depth_npu.onnx").path, options)
    }

    private fun npuOptions(): OrtSession.SessionOptions {
        val libraryDir = context.applicationInfo.nativeLibraryDir
        if (!npuRegistered) {
            env.registerExecutionProviderLibrary(NPU_NAME, libraryDir + "/libonnxruntime_providers_qnn.so")
            npuRegistered = true
        }
        val devices = env.epDevices.filter { it.epName == NPU_NAME }
        if (devices.isEmpty()) throw IllegalStateException("NPUが見つからない")
        val options = OrtSession.SessionOptions()
        options.addExecutionProvider(
            devices.take(1),
            mapOf(
                "backend_path" to libraryDir + "/libQnnHtp.so",
                "htp_performance_mode" to "sustained_high_performance",
                "htp_graph_finalization_optimization_mode" to "3",
                "offload_graph_io_quantization" to "1"
            )
        )
        return options
    }

    /** アプリに同梱したモデルを、読み込める場所へ取り出す。 */
    private fun assetFile(name: String): File {
        val file = File(context.filesDir, appVersion().toString() + "_" + name)
        if (!file.exists()) {
            for (old in context.filesDir.listFiles()!!) {
                if (old.name.endsWith("_" + name)) old.delete()
            }
            val temporary = File(context.filesDir, "copying.tmp")
            context.assets.open(name).use { source ->
                temporary.outputStream().use { target -> source.copyTo(target) }
            }
            temporary.renameTo(file)
        }
        return file
    }

    /** 失敗の理由、機種、このアプリが出したログをまとめる。 */
    private fun makeReport(reason: String): String {
        var log = ""
        try {
            val process = ProcessBuilder(
                "logcat", "-d", "-v", "time", "-t", "3000", "--pid=" + android.os.Process.myPid()
            ).redirectErrorStream(true).start()
            val lines = process.inputStream.bufferedReader().readLines()
            val words = listOf("onnxruntime", "qnn", "dsp", "realtime3d", "linker")
            log = lines.filter { line -> words.any { line.contains(it, ignoreCase = true) } }
                .takeLast(150)
                .joinToString("\n") { it.take(600) }
        } catch (e: Exception) {
            log = "ログを読めない: " + e.message
        }
        return "realtime3D build " + appVersion() + "\n" +
            android.os.Build.MODEL + " / " + android.os.Build.SOC_MODEL +
            " / Android " + android.os.Build.VERSION.RELEASE + "\n" +
            reason + "\n--- log ---\n" + log
    }

    private fun appVersion(): Long {
        return context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    }

    private fun newBuffer(size: Int): FloatBuffer {
        return ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}
