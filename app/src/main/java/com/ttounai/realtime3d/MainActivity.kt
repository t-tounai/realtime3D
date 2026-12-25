package com.ttounai.realtime3d

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var engine: DepthEngine
    private lateinit var renderer: WireRenderer
    private lateinit var glView: GLSurfaceView
    private lateinit var info: TextView
    private lateinit var panel: View
    private val stabilizer = DepthStabilizer()
    private val reader = FrameReader()

    // 画面の操作で変わり、処理側が読む設定
    @Volatile private var paused = false
    @Volatile private var depthRange = 6f
    @Volatile private var spacing = 4
    /** 切り替えたいAI。null なら変更なし、true ならNPU版 */
    @Volatile private var wantNpu: Boolean? = null
    @Volatile private var finished = false

    private var engineReady = false
    private var engineFailed = false
    private var lastFrameTime = 0L
    private var fps = 0f
    private var analysis: ImageAnalysis? = null
    private lateinit var engineButton: Button

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCamera()
        } else {
            info.text = "カメラが許可されていません。\n端末の設定 → アプリ → realtime3D → 権限 で許可してください。"
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) = followRotation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = DepthEngine(applicationContext)
        renderer = WireRenderer(resources.displayMetrics.density)
        window.setDecorFitsSystemWindows(false)
        buildScreen()
        hideSystemBars()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)

        info.text = "AIを準備中です。\n初回は1〜2分かかることがあります。"
        worker.execute { openEngine(null) }

        // 開発時の動作確認用: この写真が置いてあれば、カメラの代わりに使う
        val testPhoto = File(filesDir, "test.jpg")
        if (testPhoto.exists()) {
            worker.execute { runPhoto(testPhoto) }
        } else if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        finished = true
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        worker.execute { engine.close() }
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

    // ---- 処理(すべて worker スレッドで順番に動く) ----

    /** npu: null なら自動、true ならNPU版、false なら軽量版 */
    private fun openEngine(npu: Boolean?) {
        engineReady = false
        try {
            if (npu == null) {
                engine.openAuto()
            } else if (npu) {
                engine.openNpu()
            } else {
                engine.openLite()
            }
            engineReady = true
            engineFailed = false
        } catch (e: Throwable) {
            engineFailed = true
            android.util.Log.e("realtime3D", "AIを準備できない", e)
            showInfo("AIを準備できませんでした。\n" + e.message)
        }
        val npuNow = engine.usingNpu
        runOnUiThread { engineButton.text = if (npuNow) "AI: 高精度" else "AI: 軽量" }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val resolution = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
                val useCase = ImageAnalysis.Builder()
                    .setResolutionSelector(resolution)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                useCase.setAnalyzer(worker) { image ->
                    try {
                        if (!paused && !finished) {
                            reader.read(image)
                            processFrame()
                        }
                    } catch (e: Throwable) {
                        android.util.Log.e("realtime3D", "処理エラー", e)
                        showInfo("処理エラー: " + e.message)
                    } finally {
                        image.close()
                    }
                }
                analysis = useCase
                followRotation()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, useCase)
            } catch (e: Exception) {
                android.util.Log.e("realtime3D", "カメラを開けない", e)
                info.text = "カメラを開けませんでした。\n" + e.message
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun runPhoto(file: File) {
        reader.read(BitmapFactory.decodeFile(file.path))
        try {
            if (!paused) processFrame()
        } catch (e: Throwable) {
            android.util.Log.e("realtime3D", "処理エラー", e)
        }
        if (!finished) worker.execute { runPhoto(file) }
    }

    /** 1コマ分: AIで奥行き推定 → 安定化 → 3Dに組み立て */
    private fun processFrame() {
        val change = wantNpu
        if (change != null) {
            wantNpu = null
            showInfo("AIを切り替え中です。")
            openEngine(change)
        }
        if (!engineReady) {
            if (!engineFailed) showInfo("AIを準備中です。")
            return
        }
        val start = System.nanoTime()
        val depth = engine.run(reader.rgb, reader.portrait)
        val aiMs = (System.nanoTime() - start) / 1_000_000
        stabilizer.update(depth, reader.portrait)
        renderer.setPicture(reader.rgb)
        rebuildMesh()

        val now = System.nanoTime()
        if (lastFrameTime != 0L) {
            val current = 1e9f / (now - lastFrameTime)
            fps = if (fps == 0f) current else fps + (current - fps) * 0.1f
        }
        lastFrameTime = now
        val name = if (engine.usingNpu) "高精度(NPU)" else "軽量(CPU)"
        var text = "%.1f fps  AI %d ms\n%s".format(fps, aiMs, name)
        if (engine.note.isNotEmpty()) text += "\n" + engine.note
        if (engine.report.isNotEmpty()) text += "\n▶ タップで全文をコピー"
        showInfo(text)
    }

    private fun rebuildMesh() {
        if (stabilizer.width == 0) return
        renderer.setMesh(stabilizer.map, stabilizer.width, stabilizer.height, depthRange, spacing)
        glView.requestRender()
    }

    private fun showInfo(text: String) {
        runOnUiThread { info.text = text }
    }

    private fun followRotation() {
        val useCase = analysis
        val current = display
        if (useCase != null && current != null) useCase.targetRotation = current.rotation
    }

    // ---- 画面 ----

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
        info.textSize = 14f
        info.background = rounded(0xCC0A1018.toInt())
        info.setPadding(dp(10), dp(6), dp(10), dp(6))
        info.maxWidth = dp(230)
        info.setOnClickListener { copyReport() }

        panel = buildPanel()
        // 戻るボタンなどが出たときに重ならないよう、その分の余白を空ける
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
        infoPlace.setMargins(dp(10), dp(10), 0, 0)
        root.addView(info, infoPlace)
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    /** NPUを使えなかった理由の全文を、クリップボードへ入れる。 */
    private fun copyReport() {
        val report = engine.report
        if (report.isEmpty()) return
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("realtime3D", report))
        Toast.makeText(this, "エラー全文をコピーしました", Toast.LENGTH_SHORT).show()
    }

    private fun buildPanel(): View {
        val styleNames = arrayOf("面＋線", "線だけ", "輪郭だけ")
        val spacings = intArrayOf(2, 4, 8)
        val spacingNames = arrayOf("細かい", "普通", "粗い")
        var spacingIndex = 1

        val styleButton = button("表示: " + styleNames[0])
        styleButton.setOnClickListener {
            renderer.style = (renderer.style + 1) % 3
            styleButton.text = "表示: " + styleNames[renderer.style]
            glView.requestRender()
        }
        val colorButton = button("色: 距離")
        colorButton.setOnClickListener {
            renderer.cameraColor = !renderer.cameraColor
            colorButton.text = if (renderer.cameraColor) "色: 映像" else "色: 距離"
            glView.requestRender()
        }
        val spacingButton = button("線: " + spacingNames[1])
        spacingButton.setOnClickListener {
            spacingIndex = (spacingIndex + 1) % 3
            spacing = spacings[spacingIndex]
            spacingButton.text = "線: " + spacingNames[spacingIndex]
            worker.execute { rebuildMesh() }
        }
        val viewButton = button("視点: 斜め")
        viewButton.setOnClickListener {
            // 押すたびに、斜めと正面を切り替える(指で回した分も戻る)
            val toFront = viewButton.text == "視点: 斜め"
            renderer.yaw = if (toFront) 0f else WireRenderer.OBLIQUE_YAW
            renderer.pitch = if (toFront) 0f else WireRenderer.OBLIQUE_PITCH
            renderer.zoom = if (toFront) 1f else WireRenderer.OBLIQUE_ZOOM
            viewButton.text = if (toFront) "視点: 正面" else "視点: 斜め"
            glView.requestRender()
        }
        val pauseButton = button("一時停止")
        pauseButton.setOnClickListener {
            paused = !paused
            pauseButton.text = if (paused) "再開" else "一時停止"
        }
        engineButton = button("AI: 準備中")
        engineButton.setOnClickListener {
            if (engineButton.text != "AI: 準備中") {
                wantNpu = engineButton.text == "AI: 軽量"
                engineButton.text = "AI: 準備中"
                if (paused) pauseButton.performClick()
            }
        }

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setBackgroundColor(0xB30A1018.toInt())
        box.setPadding(dp(6), dp(6), dp(6), dp(10))
        box.addView(row(styleButton, colorButton, spacingButton))
        box.addView(row(viewButton, pauseButton, engineButton))
        box.addView(slider("安定", 70) { value -> stabilizer.strength = value / 100f })
        box.addView(slider("奥行き", 31) { value ->
            depthRange = 2f + 13f * value / 100f
            worker.execute { rebuildMesh() }
        })
        return box
    }

    private fun button(label: String): Button {
        val view = Button(this)
        view.text = label
        view.isAllCaps = false
        view.textSize = 14f
        view.setTextColor(Color.WHITE)
        view.background = rounded(0xFF1E3246.toInt())
        view.minHeight = dp(46)
        view.setPadding(dp(4), 0, dp(4), 0)
        view.stateListAnimator = null
        return view
    }

    private fun row(vararg views: View): View {
        val line = LinearLayout(this)
        for (view in views) {
            val place = LinearLayout.LayoutParams(0, dp(46), 1f)
            place.setMargins(dp(3), dp(3), dp(3), dp(3))
            line.addView(view, place)
        }
        return line
    }

    private fun slider(label: String, start: Int, changed: (Int) -> Unit): View {
        val name = TextView(this)
        name.text = label
        name.textSize = 14f
        name.setTextColor(Color.WHITE)
        val bar = SeekBar(this)
        bar.max = 100
        bar.progress = start
        bar.contentDescription = label
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, value: Int, fromUser: Boolean) = changed(value)
            override fun onStartTrackingTouch(view: SeekBar) {}
            override fun onStopTrackingTouch(view: SeekBar) {}
        })
        val line = LinearLayout(this)
        line.gravity = Gravity.CENTER_VERTICAL
        line.setPadding(dp(8), 0, dp(4), 0)
        line.addView(name, LinearLayout.LayoutParams(dp(56), -2))
        line.addView(bar, LinearLayout.LayoutParams(0, dp(38), 1f))
        return line
    }

    /** 1本指で回す、2本指で拡大、軽くたたくと操作ボタンの表示・非表示 */
    private fun setupTouch() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                renderer.zoom = (renderer.zoom * detector.scaleFactor).coerceIn(0.4f, 5f)
                glView.requestRender()
                return true
            }
        })
        var lastX = 0f
        var lastY = 0f
        var moved = 0f
        var multi = false
        glView.setOnTouchListener { _, event ->
            scale.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    moved = 0f
                    multi = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> multi = true
                MotionEvent.ACTION_MOVE -> if (!multi) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    moved += abs(dx) + abs(dy)
                    if (moved > dp(10)) {
                        val speed = 0.006f / resources.displayMetrics.density * 2f
                        renderer.yaw = (renderer.yaw + dx * speed).coerceIn(-1.4f, 1.4f)
                        renderer.pitch = (renderer.pitch + dy * speed).coerceIn(-1.4f, 1.4f)
                        glView.requestRender()
                    }
                }
                MotionEvent.ACTION_UP -> if (!multi && moved <= dp(10)) {
                    val hide = panel.visibility == View.VISIBLE
                    panel.visibility = if (hide) View.GONE else View.VISIBLE
                    renderer.bottomSpace = if (hide) 0 else panel.height
                    glView.requestRender()
                }
            }
            true
        }
    }

    private fun hideSystemBars() {
        val controller = window.insetsController
        if (controller != null) {
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsets.Type.systemBars())
        }
    }

    private fun rounded(color: Int): GradientDrawable {
        val shape = GradientDrawable()
        shape.setColor(color)
        shape.cornerRadius = dp(8).toFloat()
        return shape
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
