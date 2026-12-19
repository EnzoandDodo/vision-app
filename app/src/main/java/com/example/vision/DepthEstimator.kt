package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * 單鏡頭估距離（Depth Anything V2 室內公尺版，assets/depth.tflite）。
 *
 * - 畫面轉正後直接縮成 308×308 送進模型，輸出 77×77 的距離圖（公尺）
 * - 約每秒算一次，在自己的背景執行緒用 CPU 跑（這個模型的層手機 GPU 不支援）
 * - 物體的距離：框中間偏下的區域取較近的 30%（框裡常含背景）
 * - 準確度：在公開資料（NYU Depth V2）上平均誤差約 13%；鏡頭視角不同（超廣角）時會更不準
 */
class DepthEstimator(context: Context) {
    companion object {
        private const val TAG = "DepthEstimator"
        const val MODEL = "depth.tflite"
        private const val SIZE = 308
        const val GRID = 77
        const val EVERY_MS = 1000L
    }

    private val appContext = context.applicationContext
    private var interpreter: Interpreter? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "depth").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val input = ByteBuffer.allocateDirect(4 * SIZE * SIZE * 3).order(ByteOrder.nativeOrder())
    private val output = Array(1) { Array(GRID) { FloatArray(GRID) } }
    private val pixels = IntArray(SIZE * SIZE)
    private var small: Bitmap? = null
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    @Volatile private var busy = false
    private var lastRun = 0L

    /** 最新的距離圖（77×77，列優先）和時間 */
    @Volatile var map: FloatArray? = null; private set
    @Volatile var mapAt = 0L; private set
    @Volatile var lastMs = 0f; private set
    @Volatile var error: String? = null; private set

    fun offer(frame: Bitmap, rotation: Int) {
        if (error != null) return
        val now = SystemClock.elapsedRealtime()
        if (busy || now - lastRun < EVERY_MS) return
        lastRun = now
        busy = true
        val rotated = rotation % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val bmp = small ?: Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).also { small = it }
        matrix.setUpright(frame.width, frame.height, rotation)
        matrix.postScale(SIZE.toFloat() / upW, SIZE.toFloat() / upH)   // 不保持比例（模型就是這樣校正的）
        Canvas(bmp).drawBitmap(frame, matrix, paint)
        bmp.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        val px = pixels.copyOf()
        executor.execute {
            try {
                val it = interpreter ?: Interpreter(loadModelAsset(appContext, MODEL), Interpreter.Options().setNumThreads(4))
                    .also { i -> interpreter = i }
                input.rewind()
                for (p in px) {
                    input.putFloat(((p shr 16) and 0xFF) / 255f)
                    input.putFloat(((p shr 8) and 0xFF) / 255f)
                    input.putFloat((p and 0xFF) / 255f)
                }
                input.rewind()
                val t0 = System.nanoTime()
                it.run(input, output)
                lastMs = (System.nanoTime() - t0) / 1e6f
                val m = FloatArray(GRID * GRID)
                for (y in 0 until GRID) System.arraycopy(output[0][y], 0, m, y * GRID, GRID)
                map = m
                mapAt = SystemClock.elapsedRealtime()
            } catch (t: Throwable) {
                Log.e(TAG, "距離估計失敗", t)
                error = t.message ?: t.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    /** 框（轉正畫面 0..1）的距離（公尺）；沒有距離圖或太舊回傳 null */
    fun distance(left: Float, top: Float, right: Float, bottom: Float): Float? {
        val m = map ?: return null
        if (SystemClock.elapsedRealtime() - mapAt > 3000) return null
        val w = right - left; val h = bottom - top
        val x0 = ((left + w * 0.25f) * GRID).toInt().coerceIn(0, GRID - 1)
        val x1 = ((right - w * 0.25f) * GRID).toInt().coerceIn(x0, GRID - 1)
        val y0 = ((top + h * 0.4f) * GRID).toInt().coerceIn(0, GRID - 1)
        val y1 = ((bottom - h * 0.05f) * GRID).toInt().coerceIn(y0, GRID - 1)
        val v = ArrayList<Float>((x1 - x0 + 1) * (y1 - y0 + 1))
        for (y in y0..y1) for (x in x0..x1) v += m[y * GRID + x]
        v.sort()
        return v[(v.size * 0.3f).toInt().coerceIn(0, v.size - 1)]
    }

    fun close() {
        executor.execute { interpreter?.close(); interpreter = null }
        executor.shutdown()
    }
}
