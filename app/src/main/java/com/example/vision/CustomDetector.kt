package com.example.vision

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * 自訂物品偵測（YOLOE-11s，開放詞彙）。
 *
 * - 共用 YOLO11n 已經做好的 320 輸入圖，不用再前處理
 * - 偵測哪些東西由第二個輸入（每種物品的文字特徵）決定，最多 16 種，可以隨時換
 * - 比 YOLO11n 慢約 3 倍，所以 VisionEngine 每隔幾幀才跑一次
 *
 * 防當機：第一次用 GPU 前先記號；如果 GPU 驅動讓 App 閃退，下次改用 CPU（App 更新後會重新試 GPU）。
 */
class CustomDetector(context: Context, gpu: GpuDelegateFactory.Options.GpuBackend?) : Closeable {

    companion object {
        private const val TAG = "CustomDetector"
        const val MODEL = "custom_yoloe_320.tflite"
        private const val SIZE = 320
        private const val BOXES = 2100
        private const val K = CustomVocab.MAX_SELECTED
        private const val CH = 4 + K
        const val SCORE_THRESHOLD = 0.30f
        private const val IOU_THRESHOLD = 0.5f
        private const val PREFS = "custom_model"
        private const val KEY_PENDING = "gpu_pending"
        private const val KEY_BAD = "gpu_bad"
        private const val KEY_VERSION = "app_version"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null
    private var verified = false
    val usesGpu: Boolean

    private val imageIndex: Int
    private val classIndex: Int
    private val classArr = FloatArray(K * CustomVocab.DIM)
    private val classBuf: ByteBuffer =
        ByteBuffer.allocateDirect(4 * K * CustomVocab.DIM).order(ByteOrder.nativeOrder())
    private val outputBuf: ByteBuffer = ByteBuffer.allocateDirect(4 * CH * BOXES).order(ByteOrder.nativeOrder())
    private val outputArr = FloatArray(CH * BOXES)

    /** 目前偵測的物品：輸入第 i 格 → 詞彙表索引 */
    private var slots: List<Int> = emptyList()

    init {
        val model = loadModelAsset(context, MODEL)
        // App 更新（模型可能換了）→ 之前「GPU 不能用」的記錄作廢，重新試一次
        if (prefs.getLong(KEY_VERSION, -1L) != BuildConfig.VERSION_CODE.toLong()) {
            prefs.edit().clear().putLong(KEY_VERSION, BuildConfig.VERSION_CODE.toLong()).commit()
        }
        // 上次用 GPU 時閃退 → 之後只用 CPU
        if (prefs.getBoolean(KEY_PENDING, false)) {
            prefs.edit().putBoolean(KEY_BAD, true).putBoolean(KEY_PENDING, false).commit()
        }
        var interp: Interpreter? = null
        if (gpu != null && !prefs.getBoolean(KEY_BAD, false)) {
            prefs.edit().putBoolean(KEY_PENDING, true).commit()
            val delegate = GpuDelegate(
                GpuDelegateFactory.Options()
                    .setForceBackend(gpu)
                    .setPrecisionLossAllowed(true)
                    .setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
                    .setSerializationParams(context.codeCacheDir.absolutePath, "yoloe_320_${gpu.name}_v2")
            )
            try {
                interp = Interpreter(model, Interpreter.Options().addDelegate(delegate))
                gpuDelegate = delegate
            } catch (e: Throwable) {
                Log.w(TAG, "GPU 無法使用，改用 CPU", e)
                delegate.close()
                prefs.edit().putBoolean(KEY_BAD, true).putBoolean(KEY_PENDING, false).commit()
            }
        }
        interpreter = interp ?: Interpreter(model, Interpreter.Options().setNumThreads(4))
        usesGpu = gpuDelegate != null
        var img = -1; var cls = -1
        for (i in 0 until interpreter.inputTensorCount) {
            if (interpreter.getInputTensor(i).shape().size == 4) img = i else cls = i
        }
        require(img >= 0 && cls >= 0) { "自訂物品模型的輸入不對" }
        imageIndex = img; classIndex = cls
    }

    /** 換要偵測的物品（詞彙表索引，最多 16 種） */
    fun setItems(items: List<Int>) {
        val list = items.take(K)
        if (list == slots) return
        classArr.fill(0f)   // 沒用到的格子填 0：分數固定很低，而且不會被讀取
        list.forEachIndexed { i, idx -> CustomVocab.copyVector(idx, classArr, i * CustomVocab.DIM) }
        classBuf.rewind()
        classBuf.asFloatBuffer().put(classArr)
        slots = list
    }

    val itemCount: Int get() = slots.size

    /** @param input Detector.input（同一幀的 320 輸入圖） */
    fun detect(input: ByteBuffer, box: Letterbox): List<Detection> {
        if (slots.isEmpty()) return emptyList()
        input.rewind(); classBuf.rewind(); outputBuf.rewind()
        val inputs = arrayOfNulls<Any>(2)
        inputs[imageIndex] = input
        inputs[classIndex] = classBuf
        interpreter.runForMultipleInputsOutputs(inputs, mapOf(0 to outputBuf))
        if (!verified) {   // 第一次成功跑完才清掉防當機記號
            verified = true
            prefs.edit().putBoolean(KEY_PENDING, false).apply()
        }
        outputBuf.rewind()
        outputBuf.asFloatBuffer().get(outputArr)

        val n = slots.size
        val cands = ArrayList<Detection>()
        for (i in 0 until BOXES) {
            var best = 0f; var bestSlot = -1
            for (c in 0 until n) {
                val s = outputArr[(4 + c) * BOXES + i]
                if (s > best) { best = s; bestSlot = c }
            }
            if (best < SCORE_THRESHOLD) continue
            // 這個模型輸出的是 320 輸入圖上的像素座標
            val cx = outputArr[i]; val cy = outputArr[BOXES + i]
            val w = outputArr[2 * BOXES + i]; val h = outputArr[3 * BOXES + i]
            cands.add(Detection(box.x(cx - w / 2), box.y(cy - h / 2), box.x(cx + w / 2), box.y(cy + h / 2),
                best, CustomVocab.BASE + slots[bestSlot]))
        }
        cands.sortByDescending { it.score }
        val keep = ArrayList<Detection>()
        for (d in cands) {
            if (keep.size >= 20) break
            if (keep.none { it.cls == d.cls && iou(it, d) > IOU_THRESHOLD }) keep.add(d)
        }
        return keep
    }

    private fun iou(a: Detection, b: Detection): Float {
        val iw = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val ih = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = iw * ih
        val union = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - inter
        return if (union <= 0f) 0f else inter / union
    }

    override fun close() {
        interpreter.close()
        gpuDelegate?.close()
        gpuDelegate = null
    }
}
