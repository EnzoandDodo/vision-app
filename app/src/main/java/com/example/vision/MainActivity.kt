package com.example.vision

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.WindowManager
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var stats: TextView
    private lateinit var bench: TextView
    private lateinit var enrollStatus: TextView

    // 所有 AI 工作都在這條執行緒上，不卡畫面
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var selector: BackendSelector
    private lateinit var powerMonitor: PowerMonitor
    private var detector: Detector? = null
    private var frameBitmap: Bitmap? = null

    // 人臉
    private lateinit var faceDb: FaceDatabase
    private var facePipeline: FacePipeline? = null
    private var faceError: String? = null
    @Volatile private var pendingEnroll: String? = null
    @Volatile private var pendingCancel = false

    // 相機
    private var cameraProvider: ProcessCameraProvider? = null
    private var useFrontCamera = false

    // 按鈕要求（UI 執行緒寫、分析執行緒讀）
    @Volatile private var requestBenchmark = false
    @Volatile private var requestBackend: Backend? = null

    // 每秒統計一次平均值，數字比較穩定
    private var windowStart = 0L
    private var frames = 0
    private var sumPre = 0f
    private var sumInfer = 0f
    private var sumPost = 0f
    private var sumFace = 0f
    private var statsText = ""

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else Toast.makeText(this, "需要相機權限才能辨識", Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        stats = findViewById(R.id.stats)
        bench = findViewById(R.id.bench)
        enrollStatus = findViewById(R.id.enrollStatus)
        enrollStatus.setOnClickListener { pendingCancel = true }   // 點一下取消登記
        stats.text = "載入模型中…"

        selector = BackendSelector(this)
        powerMonitor = PowerMonitor(this)
        faceDb = FaceDatabase(this)
        bench.text = selector.lastResults ?: "第一次開啟會自動測速，選出最快的硬體"

        findViewById<Button>(R.id.btnBench).setOnClickListener { requestBenchmark = true }
        findViewById<Button>(R.id.btnSwitch).setOnClickListener {
            val list = selector.usable()
            if (list.isEmpty()) return@setOnClickListener
            val cur = requestBackend ?: detector?.backend
            val next = list[(list.indexOf(cur) + 1) % list.size]
            requestBackend = next
            Toast.makeText(this, "切換到 ${next.label}", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnFaces).setOnClickListener { showFaceList() }
        findViewById<Button>(R.id.btnFlip).setOnClickListener {
            useFrontCamera = !useFrontCamera
            bindCamera()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else requestPermission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        run {

            // 預覽和分析都用 4:3，畫框位置才對得上
            val previewSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            val preview = Preview.Builder()
                .setResolutionSelector(previewSelector)
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }

            // 分析只要 640x480 就夠（反正會縮到 320），越小越快
            val analysisSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    )
                )
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisSelector)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor, ::analyze)

            val camera = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA
            else CameraSelector.DEFAULT_BACK_CAMERA
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, camera, preview, analysis)
                overlay.mirror = useFrontCamera
            } catch (e: Exception) {
                Log.e("MainActivity", "相機啟動失敗", e)
                stats.text = "相機啟動失敗：${e.message}"
            }
        }
    }

    /** 依照按鈕要求或記住的設定，準備好 Detector。只在分析執行緒呼叫。 */
    private fun ensureDetector(): Detector {
        if (requestBenchmark) {
            requestBenchmark = false
            requestBackend = null
            detector?.close()
            detector = null
            return runBenchmark()
        }
        requestBackend?.let { want ->
            requestBackend = null
            if (want != detector?.backend) {
                detector?.close()
                detector = null
                try {
                    return selector.open(want).also {
                        detector = it
                        selector.choose(want)
                    }
                } catch (e: Throwable) {
                    Log.w("MainActivity", "${want.label} 無法使用", e)
                    selector.markBad(want)
                    runOnUiThread {
                        Toast.makeText(this, "${want.label} 無法使用", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        detector?.let { return it }

        val saved = selector.saved()
        if (saved != null) {
            try {
                return selector.open(saved).also { detector = it }
            } catch (e: Throwable) {
                Log.w("MainActivity", "${saved.label} 無法使用，重新測速", e)
                selector.markBad(saved)
            }
        }
        return runBenchmark()
    }

    private fun runBenchmark(): Detector {
        val d = selector.benchmarkAll { msg -> runOnUiThread { stats.text = msg } }
        detector = d
        resetStats()
        runOnUiThread { bench.text = selector.lastResults }
        return d
    }

    private fun resetStats() {
        windowStart = 0L
        frames = 0
        sumPre = 0f; sumInfer = 0f; sumPost = 0f; sumFace = 0f
    }

    private fun analyze(image: ImageProxy) {
        image.use {
            val det = try {
                ensureDetector()
            } catch (e: Throwable) {
                Log.e("MainActivity", "模型載入失敗", e)
                runOnUiThread { stats.text = "模型載入失敗：${e.message}" }
                return
            }

            val bitmap = toBitmap(image)
            val rotation = image.imageInfo.rotationDegrees
            val r = det.detect(bitmap, rotation)

            // 人臉：有偵測到人（或正在登記）才跑
            val faces = ensureFacePipeline()?.let { fp ->
                pendingEnroll?.let { pendingEnroll = null; fp.startEnroll(it) }
                if (pendingCancel) { pendingCancel = false; fp.cancelEnroll() }
                val personPresent = r.detections.any { it.cls == Labels.PERSON }
                fp.process(bitmap, rotation, personPresent)
            } ?: FaceResult(emptyList(), 0f)

            val now = SystemClock.elapsedRealtime()
            if (windowStart == 0L) windowStart = now
            frames++
            sumPre += r.preMs; sumInfer += r.inferMs; sumPost += r.postMs; sumFace += faces.ms
            if (now - windowStart >= 1000) {
                val fps = frames * 1000f / (now - windowStart)
                statsText = ("%s\nFPS %.1f\n前處理 %.1f ms\n推論   %.1f ms\n後處理 %.1f ms\n" +
                    "人臉   %.1f ms（已登記 %d 人）\n%s").format(
                    det.backend.label, fps,
                    sumPre / frames, sumInfer / frames, sumPost / frames,
                    sumFace / frames, faceDb.count(),
                    (faceError?.let { "人臉模型錯誤：$it\n" } ?: "") + powerMonitor.read(),
                )
                resetStats()
                windowStart = now
            }

            val text = if (statsText.isEmpty()) det.backend.label else statsText
            runOnUiThread {
                overlay.setResults(r.detections, faces.faces, r.frameWidth, r.frameHeight)
                stats.text = text
            }
        }
    }

    /** 第一次用到時才載入人臉模型（在分析執行緒上）。載入失敗不影響物體辨識。 */
    private fun ensureFacePipeline(): FacePipeline? {
        facePipeline?.let { return it }
        if (faceError != null) return null
        return try {
            FacePipeline(this, faceDb).also { fp ->
                fp.onEnrollStatus = { msg, done -> runOnUiThread { showEnrollStatus(msg, done) } }
                facePipeline = fp
            }
        } catch (e: Throwable) {
            Log.e("MainActivity", "人臉模型載入失敗", e)
            faceError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    // ---- 人臉名單 / 登記 ----

    private fun showFaceList() {
        val names = faceDb.names()
        val items = if (names.isEmpty()) arrayOf("（尚未登記任何人）") else names.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("人臉名單（${names.size} 人）")
            .setItems(items) { _, which ->
                if (names.isNotEmpty()) confirmDelete(names[which])
            }
            .setPositiveButton("新增") { _, _ -> showEnrollDialog() }
            .setNeutralButton("全部刪除") { _, _ ->
                if (names.isNotEmpty()) confirmDeleteAll()
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun confirmDelete(name: String) {
        AlertDialog.Builder(this)
            .setTitle("刪除「$name」？")
            .setMessage("會永久刪除這個人的臉部特徵。")
            .setPositiveButton("刪除") { _, _ ->
                faceDb.remove(name)
                Toast.makeText(this, "已刪除「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteAll() {
        AlertDialog.Builder(this)
            .setTitle("全部刪除？")
            .setMessage("會永久刪除所有人的臉部特徵。")
            .setPositiveButton("全部刪除") { _, _ ->
                faceDb.clear()
                Toast.makeText(this, "已全部刪除", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEnrollDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val nameInput = EditText(this).apply {
            hint = "名字"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val consent = CheckBox(this).apply {
            text = "此人已同意登記臉部特徵。\n（只存特徵數字、不存照片；加密存在這支手機；可隨時刪除）"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(nameInput)
            addView(consent)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("登記人臉")
            .setMessage("讓要登記的人正對鏡頭，畫面中只能有他一張臉。可用「翻轉鏡頭」自己登記。")
            .setView(box)
            .setPositiveButton("開始登記") { _, _ ->
                val name = nameInput.text.toString().trim()
                pendingEnroll = name
                showEnrollStatus("登記「$name」：準備中…", false)
            }
            .setNegativeButton("取消", null)
            .show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false
        val update = { ok.isEnabled = consent.isChecked && nameInput.text.isNotBlank() }
        consent.setOnCheckedChangeListener { _, _ -> update() }
        nameInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = update()
        })
    }

    private fun showEnrollStatus(msg: String, done: Boolean) {
        if (done) {
            enrollStatus.visibility = View.GONE
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } else {
            enrollStatus.text = "$msg\n（點這裡取消）"
            enrollStatus.visibility = View.VISIBLE
        }
    }

    /** RGBA 畫面轉 Bitmap，重複使用同一個 Bitmap。 */
    private fun toBitmap(image: ImageProxy): Bitmap {
        val plane = image.planes[0]
        if (plane.rowStride != image.width * 4) return image.toBitmap()  // 有補齊時走慢路
        var bmp = frameBitmap
        if (bmp == null || bmp.width != image.width || bmp.height != image.height) {
            bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
            frameBitmap = bmp
        }
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        return bmp
    }

    override fun onDestroy() {
        super.onDestroy()
        // 在分析執行緒上關閉模型，避免和正在跑的推論衝突
        analysisExecutor.execute {
            detector?.close()
            detector = null
            facePipeline?.close()
            facePipeline = null
        }
        analysisExecutor.shutdown()
    }
}
