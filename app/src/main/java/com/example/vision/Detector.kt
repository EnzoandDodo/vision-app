package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/** 一個偵測結果。座標是 0..1，相對於「轉正後」的相機畫面。 */
data class Detection(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val score: Float, val cls: Int,
)

data class DetectResult(
    val detections: List<Detection>,
    val frameWidth: Int,   // 轉正後的畫面寬
    val frameHeight: Int,  // 轉正後的畫面高
    val preMs: Float, val inferMs: Float, val postMs: Float,
    /** 320 輸入圖的縮放與補邊（自訂物品模型共用同一張輸入圖） */
    val letterbox: Letterbox,
)

/** 320x320 輸入圖 → 轉正畫面 0..1 的換算 */
data class Letterbox(val scale: Float, val padX: Float, val padY: Float, val upW: Int, val upH: Int) {
    /** 輸入圖上的像素座標 → 轉正畫面 0..1 */
    fun x(px: Float) = ((px - padX) / scale / upW).coerceIn(0f, 1f)
    fun y(py: Float) = ((py - padY) / scale / upH).coerceIn(0f, 1f)
}

/**
 * YOLO11n 物件偵測，用指定的硬體設定（Backend）執行。
 * 建立失敗（例如 GPU 不支援）會丟出例外。
 * 不是 thread-safe：只能在同一條執行緒上呼叫 detect() 和 close()。
 */
class Detector(context: Context, val backend: Backend) : Closeable {

    companion object {
        private const val TAG = "Detector"
        const val SIZE = 320                        // 模型輸入 320x320
        private const val BOXES = 2100              // 40² + 20² + 10²
        private const val CH = 4 + 80               // cx,cy,w,h + 80 類分數
        private const val SCORE_THRESHOLD = 0.35f
        private const val IOU_THRESHOLD = 0.5f
        private const val MAX_DETECTIONS = 50
    }

    private val interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null
    private var nnapiDelegate: NnApiDelegate? = null

    // 每幀重複使用，避免配置記憶體造成卡頓
    private val inputBitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(inputBitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val pixels = IntArray(SIZE * SIZE)
    private val inputArr = FloatArray(SIZE * SIZE * 3)
    private val inputBuf: ByteBuffer =
        ByteBuffer.allocateDirect(4 * SIZE * SIZE * 3).order(ByteOrder.nativeOrder())
    private val outputBuf: ByteBuffer =
        ByteBuffer.allocateDirect(4 * CH * BOXES).order(ByteOrder.nativeOrder())
    private val outputArr = FloatArray(CH * BOXES)

    /**
     * OpenGL 版模型的輸出是 [1,2100,1,84]：每個候選框一列，前 4 個是到框邊的距離（格子為單位），
     * 要加上格點位置換算成和其他模型一樣的 [84,2100]（cx,cy,w,h 0..1 + 分數）。
     */
    private var anchorMajor = false
    private val rawArr by lazy { FloatArray(CH * BOXES) }
    private val anchorX by lazy { FloatArray(BOXES) }
    private val anchorY by lazy { FloatArray(BOXES) }
    private val anchorStride by lazy { FloatArray(BOXES) }

    /** 最近一次 detect() 的 320 輸入圖（RGB 0..1，NHWC）。只能在同一條執行緒上、下一次 detect() 前使用。 */
    val input: ByteBuffer get() = inputBuf.also { it.rewind() }

    init {
        val model = loadModelAsset(context, backend.model)
        val gpuBackend = backend.gpu
        if (gpuBackend != null) {
            if (!CompatibilityList().isDelegateSupportedOnThisDevice) {
                throw UnsupportedOperationException("這支手機的 GPU 不支援")
            }
            val options = GpuDelegateFactory.Options()
                .setForceBackend(gpuBackend)
                .setPrecisionLossAllowed(true)       // FP16 運算
                .setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
                // 把編譯好的 GPU 程式存起來，第二次開啟 App 會快很多
                .setSerializationParams(context.codeCacheDir.absolutePath, "yolo11n_320_${backend.name}_v2")
            val delegate = GpuDelegate(options)
            try {
                interpreter = Interpreter(model, Interpreter.Options().addDelegate(delegate))
            } catch (e: Throwable) {
                delegate.close()
                throw e
            }
            gpuDelegate = delegate
        } else if (backend.nnapi) {
            val delegate = NnApiDelegate(
                NnApiDelegate.Options()
                    .setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED)
                    .setAllowFp16(true)
                    .setUseNnapiCpu(false)   // 不要用 NNAPI 自己的 CPU 版本（通常比 XNNPACK 慢）
                    .setCacheDir(context.codeCacheDir.absolutePath)
                    .setModelToken("yolo11n_320_${backend.name}_v2")
            )
            try {
                // NNAPI 不支援的運算由 CPU（XNNPACK）接手
                interpreter = Interpreter(model, Interpreter.Options().addDelegate(delegate).setNumThreads(backend.threads))
            } catch (e: Throwable) {
                delegate.close()
                throw e
            }
            nnapiDelegate = delegate
        } else {
            interpreter = Interpreter(
                model,
                Interpreter.Options().setNumThreads(backend.threads),  // XNNPACK 預設開啟
            )
        }
        val outShape = interpreter.getOutputTensor(0).shape()
        anchorMajor = outShape.contentEquals(intArrayOf(1, BOXES, 1, CH))
        if (anchorMajor) {
            var i = 0
            for (stride in intArrayOf(8, 16, 32)) {
                val g = SIZE / stride
                for (y in 0 until g) for (x in 0 until g) {
                    anchorX[i] = x + 0.5f; anchorY[i] = y + 0.5f; anchorStride[i] = stride.toFloat(); i++
                }
            }
        } else {
            require(outShape.contentEquals(intArrayOf(1, CH, BOXES))) { "模型輸出格式不對：${outShape.contentToString()}" }
        }
        Log.i(TAG, "backend = ${backend.label}")
    }

    /** 把模型輸出讀進 outputArr（統一成 [84,2100]，座標 0..1） */
    private fun readOutput() {
        outputBuf.rewind()
        if (!anchorMajor) {
            outputBuf.asFloatBuffer().get(outputArr)
            return
        }
        outputBuf.asFloatBuffer().get(rawArr)
        for (i in 0 until BOXES) {
            val r = i * CH
            val l = rawArr[r]; val t = rawArr[r + 1]; val rt = rawArr[r + 2]; val b = rawArr[r + 3]
            val k = anchorStride[i] / SIZE
            outputArr[i] = (anchorX[i] + (rt - l) / 2f) * k
            outputArr[BOXES + i] = (anchorY[i] + (b - t) / 2f) * k
            outputArr[2 * BOXES + i] = (l + rt) * k
            outputArr[3 * BOXES + i] = (t + b) * k
            for (c in 4 until CH) outputArr[c * BOXES + i] = rawArr[r + c]
        }
    }

    /** 只量推論本身，回傳中位數（毫秒）。用來比較不同硬體設定。 */
    fun benchmark(warmup: Int = 5, runs: Int = 20): Float {
        repeat(warmup) { runOnce() }
        val times = FloatArray(runs) {
            val t = System.nanoTime()
            runOnce()
            (System.nanoTime() - t) / 1e6f
        }
        times.sort()
        return times[runs / 2]
    }

    /** 最近一次 detect() 的框座標輸出（4×2100，0..1），用來比對不同硬體算得對不對 */
    fun boxOutput(): FloatArray = outputArr.copyOfRange(0, 4 * BOXES)

    private fun runOnce() {
        inputBuf.rewind()
        outputBuf.rewind()
        interpreter.run(inputBuf, outputBuf)
    }

    /**
     * @param frame 相機原始畫面（還沒轉正）
     * @param rotationDegrees 要順時針轉幾度才會是正的
     */
    fun detect(frame: Bitmap, rotationDegrees: Int): DetectResult {
        val t0 = System.nanoTime()

        // ---- 1. 前處理：轉正 + 等比例縮放到 320，四周補黑邊（letterbox）----
        val rotated = rotationDegrees % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val scale = SIZE.toFloat() / max(upW, upH)
        val padX = (SIZE - upW * scale) / 2f
        val padY = (SIZE - upH * scale) / 2f

        matrix.setUpright(frame.width, frame.height, rotationDegrees)
        matrix.postTranslate(-upW / 2f, -upH / 2f)
        matrix.postScale(scale, scale)
        matrix.postTranslate(SIZE / 2f, SIZE / 2f)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(frame, matrix, paint)

        inputBitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        var j = 0
        for (p in pixels) {
            inputArr[j++] = ((p shr 16) and 0xFF) / 255f
            inputArr[j++] = ((p shr 8) and 0xFF) / 255f
            inputArr[j++] = (p and 0xFF) / 255f
        }
        inputBuf.rewind()
        inputBuf.asFloatBuffer().put(inputArr)
        val t1 = System.nanoTime()

        // ---- 2. 推論 ----
        runOnce()
        val t2 = System.nanoTime()

        // ---- 3. 後處理：輸出 [84, 2100]，每欄是一個候選框 ----
        readOutput()
        val candidates = ArrayList<Detection>()
        for (i in 0 until BOXES) {
            var best = 0f
            var bestCls = -1
            for (c in 0 until 80) {
                val s = outputArr[(4 + c) * BOXES + i]
                if (s > best) { best = s; bestCls = c }
            }
            if (best < SCORE_THRESHOLD) continue
            // 模型輸出的座標是 0..1（相對 320 輸入），換回轉正畫面的 0..1
            val cx = outputArr[i] * SIZE
            val cy = outputArr[BOXES + i] * SIZE
            val w = outputArr[2 * BOXES + i] * SIZE
            val h = outputArr[3 * BOXES + i] * SIZE
            candidates.add(
                Detection(
                    left = ((cx - w / 2 - padX) / scale / upW).coerceIn(0f, 1f),
                    top = ((cy - h / 2 - padY) / scale / upH).coerceIn(0f, 1f),
                    right = ((cx + w / 2 - padX) / scale / upW).coerceIn(0f, 1f),
                    bottom = ((cy + h / 2 - padY) / scale / upH).coerceIn(0f, 1f),
                    score = best, cls = bestCls,
                )
            )
        }
        val result = nms(candidates)
        val t3 = System.nanoTime()

        return DetectResult(result, upW, upH, (t1 - t0) / 1e6f, (t2 - t1) / 1e6f, (t3 - t2) / 1e6f,
            Letterbox(scale, padX, padY, upW, upH))
    }

    /** 同類別的框，重疊太多只留分數最高的。 */
    private fun nms(dets: MutableList<Detection>): List<Detection> {
        dets.sortByDescending { it.score }
        val keep = ArrayList<Detection>()
        for (d in dets) {
            if (keep.size >= MAX_DETECTIONS) break
            if (keep.none { it.cls == d.cls && iou(it, d) > IOU_THRESHOLD }) keep.add(d)
        }
        return keep
    }

    private fun iou(a: Detection, b: Detection): Float {
        val iw = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val ih = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = iw * ih
        val union = (a.right - a.left) * (a.bottom - a.top) +
            (b.right - b.left) * (b.bottom - b.top) - inter
        return if (union <= 0f) 0f else inter / union
    }

    override fun close() {
        interpreter.close()
        gpuDelegate?.close()
        gpuDelegate = null
        nnapiDelegate?.close()
        nnapiDelegate = null
    }
}
