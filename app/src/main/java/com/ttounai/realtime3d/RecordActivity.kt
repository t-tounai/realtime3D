package com.ttounai.realtime3d

import android.app.AlertDialog
import android.content.ContentValues
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 動きながら記録し、停止後に1つの3Dへ合成して見せる画面。 */
class RecordActivity : ComponentActivity() {
    companion object {
        /** このファイルを開いて表示するだけのとき */
        const val EXTRA_FILE = "file"
        private const val KEEP_FILES = 10
        /** 生データは1つ20MB前後あるので、少なめに残す */
        private const val KEEP_RECORDS = 3
    }

    private enum class State { PREPARING, READY, RECORDING, MERGING, VIEWING, FAILED }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var engine: DepthEngine
    private lateinit var renderer: ScanRenderer
    private lateinit var recorder: ArRecorder
    private lateinit var glView: GLSurfaceView
    private lateinit var info: TextView
    private lateinit var panel: LinearLayout
    private lateinit var captureRow: View
    private lateinit var placeRow: View
    private lateinit var viewRow: View
    private lateinit var againRow: View
    private lateinit var exportRow: View
    private lateinit var exportButton: Button
    private lateinit var recordButton: Button
    private lateinit var savedButton: Button

    private var session: Session? = null
    private var state = State.PREPARING
    private var askedInstall = false
    private var engineOk = false
    private var place = ScanPlace.DESK
    private var recordStart = 0L
    /** 今見ている結果の生データ。なければ null */
    private var recordFile: File? = null
    private var exporting = false
    private var resumed = false
    private var sensorDegrees = 90
    @Volatile private var trackingText = ""
    @Volatile private var trackingOk = false
    private var lastErrorText = ""

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) = followRotation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        engine = DepthEngine.shared(this)
        recorder = ArRecorder(engine, worker) { reportError(it) }
        renderer = ScanRenderer({ onArFrame(it) }, { reportError(it) })
        buildScreen()
        hideSystemBars()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
        followRotation()

        val path = intent.getStringExtra(EXTRA_FILE)
        if (path != null) {
            openFile(File(path))
        } else {
            worker.execute {
                try {
                    engine.openIfNeeded()
                    main.post {
                        engineOk = true
                        updateScreen()
                    }
                } catch (e: Throwable) {
                    reportError(e)
                }
            }
        }
        updateScreen()
        main.post(ticker)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        glView.onResume()
        if (state != State.VIEWING && state != State.MERGING) startAr(0)
    }

    override fun onPause() {
        resumed = false
        // 途中で画面を離れたら、位置がずれるので記録はやめる
        if (state == State.RECORDING) {
            recorder.recording = false
            worker.execute { recorder.cancelRecord() }
            recordFile = null
            state = State.READY
            lastErrorText = "画面を離れたため、記録を中止しました。"
            updateScreen()
        }
        glView.onPause()
        stopAr()
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        recorder.recording = false
        worker.execute { recorder.cancelRecord() }
        renderer.setSession(null)
        val old = session
        session = null
        if (old != null) old.close()
        worker.shutdown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        followRotation()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // ---- ARCore ----

    /** 前の画面のカメラが閉じ終わるまで開けないことがあるので、少し待って繰り返す。 */
    private fun startAr(attempt: Int) {
        if (!resumed || isFinishing) return
        try {
            if (session == null) {
                val result = ArCoreApk.getInstance().requestInstall(this, !askedInstall)
                if (result == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    askedInstall = true
                    return
                }
                session = createSession()
            }
            val current = session!!
            current.resume()
            renderer.setSession(current)
            glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            if (state == State.PREPARING || state == State.FAILED) state = State.READY
            updateScreen()
        } catch (e: CameraNotAvailableException) {
            if (attempt < 15) {
                main.postDelayed({ startAr(attempt + 1) }, 300)
            } else {
                fail("カメラを開けませんでした。ほかのカメラアプリを閉じて、もう一度開いてください。")
            }
        } catch (e: Throwable) {
            android.util.Log.e("realtime3D", "ARCoreを始められない", e)
            fail("ARCoreを始められませんでした。\n" + e.javaClass.simpleName + " " + (e.message ?: ""))
        }
    }

    private fun createSession(): Session {
        val created = Session(this)
        if (!created.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
            created.close()
            throw IllegalStateException("この端末はARCoreの奥行きに対応していない")
        }
        val config = Config(created)
        config.depthMode = Config.DepthMode.AUTOMATIC
        config.focusMode = Config.FocusMode.AUTO
        config.planeFindingMode = Config.PlaneFindingMode.DISABLED
        config.lightEstimationMode = Config.LightEstimationMode.DISABLED
        config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        created.configure(config)
        val manager = getSystemService(CameraManager::class.java)
        val degrees = manager.getCameraCharacteristics(created.cameraConfig.cameraId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION)
        if (degrees != null) sensorDegrees = degrees
        return created
    }

    private fun stopAr() {
        renderer.setSession(null)
        val current = session
        if (current != null) current.pause()
    }

    /** 描画スレッドから毎コマ呼ばれる。 */
    private fun onArFrame(frame: Frame) {
        val camera = frame.camera
        trackingOk = camera.trackingState == TrackingState.TRACKING
        trackingText = if (trackingOk) "" else when (camera.trackingFailureReason) {
            TrackingFailureReason.INSUFFICIENT_LIGHT -> "暗すぎます。明るくしてください。"
            TrackingFailureReason.EXCESSIVE_MOTION -> "動きが速すぎます。ゆっくり動かしてください。"
            TrackingFailureReason.INSUFFICIENT_FEATURES -> "目印が少ない場所です。模様や物が映るようにしてください。"
            else -> "位置を確認中です。左右にゆっくり動かしてください。"
        }
        val rotation = (sensorDegrees - renderer.displayRotation * 90 + 360) % 360
        recorder.offer(frame, rotation)
    }

    private fun followRotation() {
        val current = display
        if (current != null) renderer.displayRotation = current.rotation
        glView.requestRender()
    }

    // ---- 記録と合成 ----

    private fun startRecording() {
        lastErrorText = ""
        recordStart = System.currentTimeMillis()
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.JAPAN).format(Date()) + "_" + place.name
        val file = File(scanFolder(), name + ".zip")
        recordFile = file
        val version = packageManager.getPackageInfo(packageName, 0).longVersionCode
        recorder.start(
            file,
            "\"format\":1,\"build\":$version,\"device\":\"${android.os.Build.MODEL}\"," +
                "\"place\":\"${place.name}\",\"npu\":${engine.usingNpu}"
        )
        state = State.RECORDING
        updateScreen()
    }

    private fun stopRecording() {
        if (recorder.frameCount < 5) {
            recorder.recording = false
            worker.execute { recorder.cancelRecord() }
            recordFile = null
            state = State.READY
            lastErrorText = "記録が${recorder.frameCount}コマしかないため、合成しませんでした。ゆっくり大きく動かしてください。"
            updateScreen()
            return
        }
        state = State.MERGING
        val chosen = place
        updateScreen()
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        stopAr()
        worker.execute {
            // 処理待ちのコマが終わってから、ここへ来る
            recorder.recording = false
            val frames = ArrayList(recorder.frames)
            recorder.frames.clear()
            // 合成に失敗しても原因を調べられるように、生データを先に書き終える
            try {
                recorder.finishRecord()
            } catch (e: Exception) {
                reportError(e)
            }
            removeOldFiles()
            try {
                val start = System.nanoTime()
                val fusion = ScanFusion(frames, chosen) { text -> main.post { info.text = text } }
                val mesh = fusion.run()
                val seconds = (System.nanoTime() - start) / 1e9
                val used = frames.count { it.usable }
                android.util.Log.i("realtime3D", "合成 $used/${frames.size}コマ ${mesh.pointCount}点 ${seconds}秒")
                val file = File(scanFolder(), recordFile!!.name.removeSuffix(".zip") + ".r3d")
                mesh.save(file)
                removeOldFiles()
                var text = "%s  %d/%dコマを使用\n%,d点  合成 %.1f秒\n%s".format(
                    chosen.label, used, frames.size, mesh.pointCount, seconds, fusion.summary
                )
                if (fusion.backupCount > 0) text += "\n目印不足 ${fusion.backupCount}コマ"
                if (used < ArRecorder.ENOUGH_FRAMES) text += "\nコマが少なめです。長めに撮ると形が良くなります。"
                main.post { showMesh(mesh, text) }
            } catch (e: Throwable) {
                android.util.Log.e("realtime3D", "合成できない", e)
                main.post {
                    state = State.READY
                    lastErrorText = "合成できませんでした。\n" + (e.message ?: e.javaClass.simpleName)
                    startAr(0)
                    updateScreen()
                }
            }
        }
    }

    private fun showMesh(mesh: ScanMesh, text: String) {
        state = State.VIEWING
        stopAr()
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        renderer.setMesh(mesh)
        updateScreen()
        info.text = text
        glView.requestRender()
    }

    private fun recordAgain() {
        renderer.setMesh(null)
        lastErrorText = ""
        state = State.PREPARING
        if (!engineOk) {
            worker.execute {
                try {
                    engine.openIfNeeded()
                    main.post {
                        engineOk = true
                        updateScreen()
                    }
                } catch (e: Throwable) {
                    reportError(e)
                }
            }
        }
        updateScreen()
        startAr(0)
    }

    // ---- 保存した結果(端末内だけ) ----

    private fun scanFolder(): File {
        val folder = File(filesDir, "scans")
        folder.mkdirs()
        return folder
    }

    private fun savedFiles(): List<File> {
        return scanFolder().listFiles()!!.filter { it.name.endsWith(".r3d") }.sortedByDescending { it.name }
    }

    private fun removeOldFiles() {
        for (file in savedFiles().drop(KEEP_FILES)) file.delete()
        val records = scanFolder().listFiles()!!.filter { it.name.endsWith(".zip") }.sortedByDescending { it.name }
        for (file in records.drop(KEEP_RECORDS)) file.delete()
    }

    private fun titleOf(file: File): String {
        val name = file.name.removeSuffix(".r3d")
        val label = ScanPlace.entries.firstOrNull { name.endsWith(it.name) }?.label ?: ""
        if (name.length < 13) return name
        return "%s/%s %s:%s  %s".format(
            name.substring(4, 6), name.substring(6, 8), name.substring(9, 11), name.substring(11, 13), label
        )
    }

    private fun chooseSaved() {
        val files = savedFiles()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("保存した3D")
            .setItems(files.map { titleOf(it) }.toTypedArray()) { _, index -> openFile(files[index]) }
            .setNegativeButton("閉じる", null)
            .show()
    }

    /** 生データを、ほかのアプリから選べる「ダウンロード」へ書き出す。外部には送らない。 */
    private fun exportRecord() {
        val file = recordFile ?: return
        if (exporting || !file.exists()) return
        exporting = true
        exportButton.text = "書き出しています"
        worker.execute {
            var target: Uri? = null
            val text = try {
                val values = ContentValues()
                val name = "realtime3D_" + file.name
                values.put(MediaStore.Downloads.DISPLAY_NAME, name)
                values.put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                values.put(MediaStore.Downloads.IS_PENDING, 1)
                target = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                contentResolver.openOutputStream(target!!)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(target, values, null, null)
                "「ダウンロード」に保存しました\n%s (%.1fMB)".format(name, file.length() / 1e6)
            } catch (e: Exception) {
                android.util.Log.e("realtime3D", "書き出せない", e)
                if (target != null) contentResolver.delete(target, null, null)
                "書き出せませんでした: " + e.message
            }
            main.post {
                exporting = false
                updateScreen()
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openFile(file: File) {
        recordFile = File(file.path.removeSuffix(".r3d") + ".zip")
        state = State.MERGING
        updateScreen()
        info.text = "開いています"
        worker.execute {
            try {
                val mesh = ScanMesh.load(file)
                main.post { showMesh(mesh, "%s\n%,d点".format(titleOf(file), mesh.pointCount)) }
            } catch (e: Throwable) {
                main.post {
                    state = State.READY
                    lastErrorText = "開けませんでした。\n" + e.message
                    if (resumed) startAr(0)
                    updateScreen()
                }
            }
        }
    }

    // ---- 画面 ----

    /** 記録中の秒数や案内を、少しずつ書き換える。 */
    private val ticker = object : Runnable {
        override fun run() {
            if (state == State.RECORDING && recorder.frameCount >= ArRecorder.MAX_FRAMES) stopRecording()
            if (state == State.PREPARING || state == State.READY || state == State.RECORDING) {
                info.text = captureText()
                recordButton.isEnabled = canRecord()
                recordButton.alpha = if (canRecord()) 1f else 0.45f
            }
            main.postDelayed(this, 200)
        }
    }

    private fun canRecord(): Boolean {
        return state == State.RECORDING || (state == State.READY && engineOk && trackingOk)
    }

    private fun captureText(): String {
        if (state == State.RECORDING) {
            val seconds = (System.currentTimeMillis() - recordStart) / 1000
            val text = "● 記録中 ${seconds}秒  ${recorder.frameCount}/${ArRecorder.MAX_FRAMES}コマ"
            if (!trackingOk) return text + "\n" + trackingText
            if (seconds >= 5 && recorder.frameCount < ArRecorder.ENOUGH_FRAMES && !recorder.tooFast) {
                return text + "\nもう少し撮ってください（目安${ArRecorder.ENOUGH_FRAMES}コマ以上）。\n横へ回り込むと増えます。"
            }
            if (recorder.tooFast) return text + "\n少し速いです。ゆっくり動かしてください。"
            if (recorder.frameCount == 0 && seconds >= 3) return text + "\n横にゆっくり動かしてください。"
            return text
        }
        var text = when {
            !engineOk -> "AIを準備中です。"
            !trackingOk -> if (trackingText.isEmpty()) "カメラを準備中です。" else trackingText
            else -> when (place) {
                ScanPlace.DESK -> "準備できました。\n50cmほど離し、机の周りをゆっくり回ってください。"
                ScanPlace.ROOM -> "準備できました。\n1〜3m離し、歩きながら少しずつ向きを変えてください。"
                ScanPlace.CORRIDOR -> "準備できました。\n壁と床が一緒に映る向きで、ゆっくり進んでください。"
            }
        }
        if (engineOk && !engine.usingNpu) text += "\n(軽量版AIのため、ゆっくり動かしてください)"
        if (lastErrorText.isNotEmpty()) text = lastErrorText + "\n\n" + text
        return text
    }

    private fun updateScreen() {
        val capturing = state == State.PREPARING || state == State.READY || state == State.RECORDING
        captureRow.visibility = if (capturing) View.VISIBLE else View.GONE
        placeRow.visibility = if (state == State.PREPARING || state == State.READY) View.VISIBLE else View.GONE
        viewRow.visibility = if (state == State.VIEWING) View.VISIBLE else View.GONE
        againRow.visibility = if (state == State.VIEWING || state == State.FAILED) View.VISIBLE else View.GONE
        val current = recordFile
        val exportable = current != null && current.exists() && (state == State.VIEWING || state == State.READY)
        exportRow.visibility = if (exportable) View.VISIBLE else View.GONE
        if (exportable && !exporting) {
            exportButton.text = "記録データを書き出す (%.0fMB)".format(current!!.length() / 1e6)
        }
        recordButton.text = if (state == State.RECORDING) "■ 停止して合成" else "● 記録開始"
        recordButton.background = roundedShape(if (state == State.RECORDING) 0xFFB3261E.toInt() else 0xFF1769AA.toInt())
        savedButton.visibility =
            if (state != State.RECORDING && savedFiles().isNotEmpty()) View.VISIBLE else View.GONE
        if (capturing) info.text = captureText()
    }

    private fun fail(text: String) {
        state = State.FAILED
        updateScreen()
        info.text = text
    }

    private fun reportError(e: Throwable) {
        android.util.Log.e("realtime3D", "記録画面のエラー", e)
        main.post {
            lastErrorText = "エラー: " + (e.message ?: e.javaClass.simpleName).take(160)
        }
    }

    private fun buildScreen() {
        glView = GLSurfaceView(this)
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(8, 8, 8, 0, 24, 0)
        glView.preserveEGLContextOnPause = true
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        setupTouch()

        info = TextView(this)
        info.setTextColor(Color.WHITE)
        info.textSize = 15f
        info.background = roundedShape(0xCC0A1018.toInt())
        info.setPadding(dp(10), dp(6), dp(10), dp(6))

        placeRow = buttonRow(*ScanPlace.entries.map { placeButton(it) }.toTypedArray())
        recordButton = panelButton("● 記録開始")
        recordButton.setOnClickListener {
            if (state == State.RECORDING) {
                stopRecording()
            } else if (canRecord()) {
                startRecording()
            }
        }
        savedButton = panelButton("保存した3D")
        savedButton.setOnClickListener { chooseSaved() }
        captureRow = buttonRow(recordButton, savedButton)

        val styleButton = panelButton("表示: 面＋線")
        styleButton.setOnClickListener {
            renderer.linesOnly = !renderer.linesOnly
            styleButton.text = if (renderer.linesOnly) "表示: 線だけ" else "表示: 面＋線"
            glView.requestRender()
        }
        val colorButton = panelButton("色: 映像")
        colorButton.setOnClickListener {
            renderer.cameraColor = !renderer.cameraColor
            colorButton.text = if (renderer.cameraColor) "色: 映像" else "色: 距離"
            glView.requestRender()
        }
        val resetButton = panelButton("視点を戻す")
        resetButton.setOnClickListener {
            renderer.resetView()
            glView.requestRender()
        }
        viewRow = buttonRow(styleButton, colorButton, resetButton)
        val againButton = panelButton("もう一度記録")
        againButton.setOnClickListener { recordAgain() }
        val listButton = panelButton("保存した3D")
        listButton.setOnClickListener { chooseSaved() }
        val closeButton = panelButton("戻る")
        closeButton.setOnClickListener { finish() }
        againRow = buttonRow(againButton, listButton, closeButton)

        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(0xB30A1018.toInt())
        panel.addView(placeRow)
        panel.addView(captureRow)
        panel.addView(viewRow)
        panel.addView(againRow)
        exportButton = panelButton("記録データを書き出す")
        exportButton.setOnClickListener { exportRecord() }
        exportRow = buttonRow(exportButton)
        panel.addView(exportRow)
        panel.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
            view.setPadding(dp(6) + bars.left, dp(6), dp(6) + bars.right, dp(10) + bars.bottom)
            insets
        }
        panel.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            renderer.bottomSpace = bottom - top
            glView.requestRender()
        }

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(glView)
        val infoPlace = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START)
        infoPlace.setMargins(dp(10), dp(10), dp(10), 0)
        root.addView(info, infoPlace)
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        showPlace()
    }

    private val placeButtons = HashMap<ScanPlace, Button>()

    private fun placeButton(value: ScanPlace): Button {
        val view = panelButton(value.label)
        view.setOnClickListener {
            place = value
            showPlace()
        }
        placeButtons[value] = view
        return view
    }

    private fun showPlace() {
        for ((value, view) in placeButtons) {
            view.background = roundedShape(if (value == place) 0xFF2E7D6B.toInt() else 0xFF1E3246.toInt())
        }
    }

    /** 1本指で回す、2本指で拡大と移動 */
    private fun setupTouch() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                renderer.zoom = (renderer.zoom * detector.scaleFactor).coerceIn(0.4f, 12f)
                return true
            }
        })
        var lastX = 0f
        var lastY = 0f
        var fingers = 0
        glView.setOnTouchListener { _, event ->
            if (state == State.VIEWING) {
                scale.onTouchEvent(event)
                var x = 0f
                var y = 0f
                for (i in 0 until event.pointerCount) {
                    x += event.getX(i) / event.pointerCount
                    y += event.getY(i) / event.pointerCount
                }
                if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == fingers) {
                    if (fingers == 1) {
                        val speed = 0.012f / resources.displayMetrics.density
                        renderer.yaw += (x - lastX) * speed
                        renderer.pitch = (renderer.pitch + (y - lastY) * speed).coerceIn(-1.5f, 1.5f)
                    } else {
                        renderer.shiftX += (x - lastX) / glView.height
                        renderer.shiftY -= (y - lastY) / glView.height
                    }
                    glView.requestRender()
                }
                lastX = x
                lastY = y
                // 指を離した瞬間は中心が飛ぶので、次の動きから数え直す
                fingers = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) 0 else event.pointerCount
            }
            true
        }
    }
}
