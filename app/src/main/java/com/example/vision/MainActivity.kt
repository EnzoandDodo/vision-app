package com.example.vision

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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

    // 所有 AI 工作都在這條執行緒上，不卡畫面
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var selector: BackendSelector
    private lateinit var powerMonitor: PowerMonitor
    private var detector: Detector? = null
    private var frameBitmap: Bitmap? = null

    // 按鈕要求（UI 執行緒寫、分析執行緒讀）
    @Volatile private var requestBenchmark = false
    @Volatile private var requestBackend: Backend? = null

    // 每秒統計一次平均值，數字比較穩定
    private var windowStart = 0L
    private var frames = 0
    private var sumPre = 0f
    private var sumInfer = 0f
    private var sumPost = 0f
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
        stats.text = "載入模型中…"

        selector = BackendSelector(this)
        powerMonitor = PowerMonitor(this)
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

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else requestPermission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()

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

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                )
            } catch (e: Exception) {
                Log.e("MainActivity", "相機啟動失敗", e)
                stats.text = "相機啟動失敗：${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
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
        sumPre = 0f; sumInfer = 0f; sumPost = 0f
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
            val r = det.detect(bitmap, image.imageInfo.rotationDegrees)

            val now = SystemClock.elapsedRealtime()
            if (windowStart == 0L) windowStart = now
            frames++
            sumPre += r.preMs; sumInfer += r.inferMs; sumPost += r.postMs
            if (now - windowStart >= 1000) {
                val fps = frames * 1000f / (now - windowStart)
                statsText = "%s\nFPS %.1f\n前處理 %.1f ms\n推論   %.1f ms\n後處理 %.1f ms\n%s".format(
                    det.backend.label, fps,
                    sumPre / frames, sumInfer / frames, sumPost / frames,
                    powerMonitor.read(),
                )
                resetStats()
                windowStart = now
            }

            val text = if (statsText.isEmpty()) det.backend.label else statsText
            runOnUiThread {
                overlay.setResults(r.detections, r.frameWidth, r.frameHeight)
                stats.text = text
            }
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
        }
        analysisExecutor.shutdown()
    }
}
