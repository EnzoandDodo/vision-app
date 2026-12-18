package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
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
    val preMs: Long, val inferMs: Long, val postMs: Long,
)

/**
 * YOLO11n 物件偵測。
 * 優先用 GPU（float16 模型），不行就用 CPU 4 執行緒（int8 模型）。
 * 不是 thread-safe：只能在同一條執行緒上呼叫 detect() 和 close()。
 */
class Detector(context: Context) : Closeable {

    companion object {
        private const val TAG = "Detector"
        const val SIZE = 320                        // 模型輸入 320x320
        private const val BOXES = 2100              // 40² + 20² + 10²
        private const val CH = 4 + 80               // cx,cy,w,h + 80 類分數
        private const val SCORE_THRESHOLD = 0.35f
        private const val IOU_THRESHOLD = 0.5f
        private const val MAX_DETECTIONS = 50
    }

    val backend: String
    private val interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null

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

    init {
        var interp: Interpreter? = null
        var name = ""
        try {
            val compat = CompatibilityList()
            if (compat.isDelegateSupportedOnThisDevice) {
                val delegate = GpuDelegate(compat.bestOptionsForThisDevice)
                try {
                    interp = Interpreter(
                        loadModel(context, "yolo11n_float16.tflite"),
                        Interpreter.Options().addDelegate(delegate),
                    )
                    gpuDelegate = delegate
                    name = "GPU (FP16)"
                } catch (e: Throwable) {
                    delegate.close()
                    throw e
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "GPU 無法使用，改用 CPU", e)
            interp = null
        }
        if (interp == null) {
            interp = Interpreter(
                loadModel(context, "yolo11n_int8.tflite"),
                Interpreter.Options().setNumThreads(4),   // XNNPACK 預設開啟
            )
            name = "CPU×4 (INT8)"
        }
        interpreter = interp
        backend = name
        Log.i(TAG, "backend = $backend")
    }

    private fun loadModel(context: Context, asset: String): MappedByteBuffer {
        context.assets.openFd(asset).use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                return stream.channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength,
                )
            }
        }
    }

    /**
     * @param frame 相機原始畫面（還沒轉正）
     * @param rotationDegrees 要順時針轉幾度才會是正的
     */
    fun detect(frame: Bitmap, rotationDegrees: Int): DetectResult {
        val t0 = SystemClock.elapsedRealtime()

        // ---- 1. 前處理：轉正 + 等比例縮放到 320，四周補黑邊（letterbox）----
        val rotated = rotationDegrees % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val scale = SIZE.toFloat() / max(upW, upH)
        val padX = (SIZE - upW * scale) / 2f
        val padY = (SIZE - upH * scale) / 2f

        matrix.reset()
        matrix.postTranslate(-frame.width / 2f, -frame.height / 2f)
        matrix.postRotate(rotationDegrees.toFloat())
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
        val t1 = SystemClock.elapsedRealtime()

        // ---- 2. 推論 ----
        inputBuf.rewind()
        outputBuf.rewind()
        interpreter.run(inputBuf, outputBuf)
        val t2 = SystemClock.elapsedRealtime()

        // ---- 3. 後處理：輸出 [84, 2100]，每欄是一個候選框 ----
        outputBuf.rewind()
        outputBuf.asFloatBuffer().get(outputArr)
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
        val t3 = SystemClock.elapsedRealtime()

        return DetectResult(result, upW, upH, t1 - t0, t2 - t1, t3 - t2)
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
    }
}
