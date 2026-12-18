package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 寵物個體辨識：分辨「是哪一隻貓／狗」。
 *
 * 做法和人臉一樣：先登記每隻寵物（8 個角度），之後把畫面中的貓狗框裁下來算特徵，
 * 和名單比對。特徵模型：Google MediaPipe Image Embedder（mobilenet_v3_small，Apache-2.0）。
 *
 * 驗證（Open Images 496 隻貓狗）：門檻 0.6 時，同一隻（不同裁切、亮度、翻轉）認得出 99.8%，
 * 不同隻誤認 0.07%。實際姿勢變化更大，認得出的比例會比較低；長得很像的寵物（例如兩隻黑貓）可能分不出來。
 *
 * 寵物名單存成「類別|名字」，例如 "15|咪咪"（15 = 貓、16 = 狗），只和同物種比對。
 */
class PetPipeline(context: Context, private val db: FaceDatabase) : Closeable {

    companion object {
        const val THRESHOLD = 0.60f
        private const val MARGIN = 0.05f            // 最像和第二像要差這麼多，否則當作不確定
        private const val SIZE = 224
        private const val DIM = 1024
        private const val RECHECK_MS = 2000L
        private const val MAX_PER_FRAME = 1
        private const val ENROLL_SAMPLES = 8
        private const val ENROLL_INTERVAL_MS = 300L
        private const val ENROLL_TIMEOUT_MS = 25_000L
        private const val ENROLL_MIN_PX = 80f
        val SPECIES = setOf(Labels.CAT, Labels.DOG)

        fun key(cls: Int, name: String) = "$cls|$name"
        fun species(key: String) = key.substringBefore('|').toIntOrNull()
        fun petName(key: String) = key.substringAfter('|')
    }

    private val interpreter = Interpreter(
        loadModelAsset(context, "pet_embedder.tflite"),
        Interpreter.Options().setNumThreads(2),
    )
    private val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val pixels = IntArray(SIZE * SIZE)
    private val inputArr = FloatArray(SIZE * SIZE * 3)
    private val inputBuf = ByteBuffer.allocateDirect(4 * SIZE * SIZE * 3).order(ByteOrder.nativeOrder())
    private val output = Array(1) { FloatArray(DIM) }

    private class State(var name: String? = null, var similarity: Float = 0f, var lastCheck: Long = 0L)
    private val states = HashMap<Int, State>()

    // ---- 登記 ----
    var onEnrollStatus: ((String, Boolean) -> Unit)? = null
    @Volatile private var enrollRequest: Pair<Int, String>? = null
    @Volatile private var cancelRequest = false
    private var enrolling: Pair<Int, String>? = null
    private val samples = ArrayList<FloatArray>()
    private var enrollStart = 0L
    private var lastSample = 0L

    fun startEnroll(cls: Int, name: String) { cancelRequest = false; enrollRequest = cls to name }
    fun cancelEnroll() { cancelRequest = true }
    val isEnrolling: Boolean get() = enrolling != null || enrollRequest != null

    /**
     * @return 追蹤 ID → 顯示名字（只有認得的寵物才有）
     */
    fun process(
        frame: Bitmap, rotationDegrees: Int, objects: List<TrackedObject>, upW: Int, upH: Int,
    ): Map<Int, String> {
        val now = SystemClock.elapsedRealtime()
        enrollRequest?.let {
            enrollRequest = null; enrolling = it; samples.clear(); enrollStart = now; lastSample = 0L
        }
        if (cancelRequest) {
            cancelRequest = false
            if (enrolling != null) { enrolling = null; onEnrollStatus?.invoke("已取消登記", true) }
        }

        val pets = objects.filter { it.cls in SPECIES }
        enrolling?.let { (cls, name) ->
            enroll(cls, name, frame, rotationDegrees, pets, upW, upH, now)
            return emptyMap()
        }

        states.keys.retainAll(pets.map { it.id }.toSet())
        if (pets.isEmpty() || db.count() == 0) return emptyMap()

        var budget = MAX_PER_FRAME
        val due = pets.filter { now - (states[it.id]?.lastCheck ?: 0L) >= RECHECK_MS }
            .sortedBy { states[it.id]?.lastCheck ?: 0L }
        for (o in due) {
            if (budget-- <= 0) break
            val emb = embed(frame, rotationDegrees, o, upW, upH)
            val m = db.match(emb, filter = { species(it) == o.cls }, margin = MARGIN)
            states.getOrPut(o.id) { State() }.apply {
                name = m?.name?.let(::petName)
                similarity = m?.similarity ?: 0f
                lastCheck = now
            }
        }
        val out = HashMap<Int, String>()
        for (o in pets) states[o.id]?.name?.let { out[o.id] = "$it ${(states[o.id]!!.similarity * 100).toInt()}%" }
        return out
    }

    private fun enroll(
        cls: Int, name: String, frame: Bitmap, rot: Int, pets: List<TrackedObject>,
        upW: Int, upH: Int, now: Long,
    ) {
        val status = onEnrollStatus
        val label = "登記${Labels.NAMES[cls]}「$name」"
        if (now - enrollStart > ENROLL_TIMEOUT_MS) {
            enrolling = null
            status?.invoke("登記逾時，請再試一次", true)
            return
        }
        val same = pets.filter { it.cls == cls }
        val n = samples.size
        when {
            same.isEmpty() -> status?.invoke("$label：找不到${Labels.NAMES[cls]}（$n/$ENROLL_SAMPLES）", false)
            same.size > 1 -> status?.invoke("$label：畫面中只能有一隻${Labels.NAMES[cls]}", false)
            (same[0].right - same[0].left) * upW < ENROLL_MIN_PX ||
                (same[0].bottom - same[0].top) * upH < ENROLL_MIN_PX ->
                status?.invoke("$label：請靠近一點", false)
            now - lastSample >= ENROLL_INTERVAL_MS -> {
                samples.add(embed(frame, rot, same[0], upW, upH))
                lastSample = now
                if (samples.size >= ENROLL_SAMPLES) {
                    db.add(key(cls, name), samples)
                    enrolling = null
                    states.clear()
                    status?.invoke("已登記${Labels.NAMES[cls]}「$name」", true)
                } else {
                    status?.invoke("$label：請拍不同角度（${samples.size}/$ENROLL_SAMPLES）", false)
                }
            }
        }
    }

    /** 把框（外擴 10%，補成正方形）從原始畫面裁成 224x224，算特徵。 */
    private fun embed(frame: Bitmap, rot: Int, o: TrackedObject, upW: Int, upH: Int): FloatArray {
        val cx = (o.left + o.right) / 2f * upW
        val cy = (o.top + o.bottom) / 2f * upH
        val side = max((o.right - o.left) * upW, (o.bottom - o.top) * upH) * 1.1f
        matrix.setUpright(frame.width, frame.height, rot)
        matrix.postTranslate(-(cx - side / 2f), -(cy - side / 2f))
        matrix.postScale(SIZE / side, SIZE / side)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(frame, matrix, paint)
        bitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        var j = 0
        for (p in pixels) {                    // RGB，0..1
            inputArr[j++] = ((p shr 16) and 0xFF) / 255f
            inputArr[j++] = ((p shr 8) and 0xFF) / 255f
            inputArr[j++] = (p and 0xFF) / 255f
        }
        inputBuf.rewind()
        inputBuf.asFloatBuffer().put(inputArr)
        inputBuf.rewind()
        interpreter.run(inputBuf, output)
        val v = output[0].copyOf()
        var n = 0f
        for (x in v) n += x * x
        n = sqrt(n)
        if (n > 0f) for (i in v.indices) v[i] /= n
        return v
    }

    override fun close() = interpreter.close()
}
