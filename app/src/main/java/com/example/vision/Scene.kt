package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import org.json.JSONArray
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * 場景特徵（MobileCLIP-S0 影像模型，assets/scene_clip.tflite）：整個畫面 → 512 維特徵（已正規化）。
 * 用 CPU 跑（約 1 秒一次，在背景執行緒），前處理和訓練時一樣：短邊縮到 256、取中間 256×256、0..1。
 */
class SceneClip(context: Context) : Closeable {
    companion object {
        const val MODEL = "scene_clip.tflite"
        const val SIZE = 256
        const val DIM = 512

        /** 相機原始畫面 → 轉正後，取框（0..1）外接的正方形，縮成 256×256 */
        fun cropBox(frame: Bitmap, rotationDegrees: Int, l: Float, t: Float, r: Float, b: Float, out: Bitmap?): Bitmap {
            val bmp = out ?: Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
            val rotated = rotationDegrees % 180 != 0
            val upW = if (rotated) frame.height else frame.width
            val upH = if (rotated) frame.width else frame.height
            val cx = (l + r) / 2 * upW; val cy = (t + b) / 2 * upH
            val side = maxOf((r - l) * upW, (b - t) * upH, 8f)
            val m = Matrix().apply {
                setUpright(frame.width, frame.height, rotationDegrees)
                postTranslate(-(cx - side / 2), -(cy - side / 2))
                postScale(SIZE / side, SIZE / side)
            }
            Canvas(bmp).apply { drawColor(android.graphics.Color.BLACK) }.drawBitmap(frame, m, Paint(Paint.FILTER_BITMAP_FLAG))
            return bmp
        }

        /** 相機原始畫面 → 轉正、短邊 256、取中間的 256×256 */
        fun crop(frame: Bitmap, rotationDegrees: Int, out: Bitmap?): Bitmap {
            val bmp = out ?: Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
            val rotated = rotationDegrees % 180 != 0
            val upW = if (rotated) frame.height else frame.width
            val upH = if (rotated) frame.width else frame.height
            val s = SIZE.toFloat() / minOf(upW, upH)
            val m = Matrix().apply {
                setUpright(frame.width, frame.height, rotationDegrees)
                postScale(s, s)
                postTranslate(-(upW * s - SIZE) / 2f, -(upH * s - SIZE) / 2f)
            }
            Canvas(bmp).drawBitmap(frame, m, Paint(Paint.FILTER_BITMAP_FLAG))
            return bmp
        }
    }

    private val interpreter = Interpreter(loadModelAsset(context, MODEL), Interpreter.Options().setNumThreads(2))
    private val input = ByteBuffer.allocateDirect(4 * SIZE * SIZE * 3).order(ByteOrder.nativeOrder())
    private val output = Array(1) { FloatArray(DIM) }
    private val pixels = IntArray(SIZE * SIZE)

    /** 已經是 256×256（crop() 的結果） */
    fun embed(square: Bitmap): FloatArray {
        square.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        input.rewind()
        for (p in pixels) {
            input.putFloat(((p shr 16) and 0xFF) / 255f)
            input.putFloat(((p shr 8) and 0xFF) / 255f)
            input.putFloat((p and 0xFF) / 255f)
        }
        input.rewind()
        interpreter.run(input, output)
        return normalize(output[0].copyOf())
    }

    override fun close() = interpreter.close()
}

fun normalize(v: FloatArray): FloatArray {
    var s = 0f
    for (x in v) s += x * x
    val n = sqrt(s).takeIf { it > 0f } ?: 1f
    for (i in v.indices) v[i] /= n
    return v
}

fun dot(a: FloatArray, b: FloatArray, bOffset: Int = 0): Float {
    var s = 0f
    for (i in a.indices) s += a[i] * b[bOffset + i]
    return s
}

/** 場景文字特徵（assets/scene_vocab.json + .bin，雲端事先算好）：房間種類、危險狀況、一般畫面 */
class SceneVocab(context: Context) {
    val kinds: List<String>
    val keys: List<String>
    val names: List<String>
    private val vecs: FloatArray
    private val logitScale: Float

    init {
        val j = JSONObject(context.assets.open("scene_vocab.json").bufferedReader().use { it.readText() })
        fun strs(k: String) = j.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) } }
        kinds = strs("kinds"); keys = strs("keys"); names = strs("names")
        logitScale = j.optDouble("logitScale", 100.0).toFloat()
        val bytes = context.assets.open("scene_vocab.bin").use { it.readBytes() }
        require(bytes.size == kinds.size * SceneClip.DIM * 4) { "scene_vocab.bin 大小不符" }
        vecs = FloatArray(kinds.size * SceneClip.DIM)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vecs)
    }

    /** 每個描述的機率（場景的描述一起 softmax；先生／小姐的描述不算在內，機率是 0） */
    fun probs(e: FloatArray): FloatArray {
        val s = FloatArray(kinds.size) { if (kinds[it] == "gender") Float.NEGATIVE_INFINITY else dot(e, vecs, it * SceneClip.DIM) * logitScale }
        val m = s.max()
        var sum = 0f
        for (i in s.indices) { s[i] = exp(s[i] - m); sum += s[i] }
        for (i in s.indices) s[i] /= sum
        return s
    }

    /** 先生／小姐：只在 gender 的描述之間比（每組幾個描述合起來），夠確定才回傳名稱，不確定回傳 null */
    fun gender(e: FloatArray, min: Float = 0.85f): String? {
        val byKey = LinkedHashMap<String, Double>()
        val name = HashMap<String, String>()
        val idx = kinds.indices.filter { kinds[it] == "gender" }
        if (idx.isEmpty()) return null
        val s = idx.map { (dot(e, vecs, it * SceneClip.DIM) * logitScale).toDouble() }
        val m = s.max()
        for ((j, i) in idx.withIndex()) { byKey[keys[i]] = (byKey[keys[i]] ?: 0.0) + exp(s[j] - m); name[keys[i]] = names[i] }
        val sum = byKey.values.sum()
        val best = byKey.maxByOrNull { it.value } ?: return null
        return if (best.value / sum >= min) name[best.key] else null
    }

    /** 危險狀況 key → 機率（同一個 key 的幾個描述加總） */
    fun hazards(p: FloatArray): Map<String, Float> {
        val out = HashMap<String, Float>()
        for (i in p.indices) if (kinds[i] == "hazard") out[keys[i]] = (out[keys[i]] ?: 0f) + p[i]
        return out
    }

    fun hazardName(key: String): String = names[keys.indexOf(key)]

    /** 不用教就會的房間：只在房間描述之間比，回傳（名稱, 機率） */
    fun room(e: FloatArray): Pair<String, Float>? {
        val idx = kinds.indices.filter { kinds[it] == "room" }
        if (idx.isEmpty()) return null
        val s = idx.map { dot(e, vecs, it * SceneClip.DIM) * logitScale }
        val m = s.max()
        val ex = s.map { exp(it - m) }
        val sum = ex.sum()
        val best = s.indices.maxBy { s[it] }
        return names[idx[best]] to (ex[best] / sum)
    }
}

/**
 * 教過的房間和檢查點（只存影像特徵，不存照片），存在 App 私有資料夾的 home_places.json。
 *
 * 房間：「這裡是客廳」→ 轉一圈收集約 20 個畫面的特徵。
 * 檢查點：例如「大門」有「關著」「開著」兩種狀態，各看幾秒收集特徵；之後看到時判斷是哪個狀態。
 */
class HomePlaces(context: Context) {
    companion object {
        const val MAX_SAMPLES = 40
        /** 提醒方式 */
        const val REMIND_NONE = 0
        const val REMIND_NIGHT = 1        // 晚上（設定的時間之後）看到就提醒
        const val REMIND_UNATTENDED = 2   // 一段時間沒看到人還是這個狀態就提醒（例如爐火）
    }

    class Samples(val name: String, val vecs: MutableList<FloatArray> = ArrayList()) {
        /** 和前幾個最像的樣本的平均相似度 */
        fun score(e: FloatArray, top: Int = 3): Float {
            if (vecs.isEmpty()) return -1f
            val s = vecs.map { dot(e, it) }.sortedDescending()
            return s.take(top).average().toFloat()
        }
    }

    class Checkpoint(
        val name: String,
        var room: String,
        val states: MutableList<Samples> = ArrayList(),
        var remindState: String? = null,
        var remindMode: Int = REMIND_NIGHT,
        var lastState: String? = null,
        var lastSeen: Long = 0L,
    )

    private val file = File(context.filesDir, "home_places.json")
    val rooms = ArrayList<Samples>()
    val checkpoints = ArrayList<Checkpoint>()

    init { load() }

    @Synchronized private fun load() {
        if (!file.exists()) return
        try {
            val j = JSONObject(file.readText())
            fun samples(o: JSONObject) = Samples(o.getString("name"), o.getJSONArray("vecs").let { a ->
                MutableList(a.length()) { i -> a.getJSONArray(i).let { v -> FloatArray(v.length()) { v.getDouble(it).toFloat() } } }
            })
            j.optJSONArray("rooms")?.let { a -> for (i in 0 until a.length()) rooms += samples(a.getJSONObject(i)) }
            j.optJSONArray("checkpoints")?.let { a ->
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val st = o.getJSONArray("states")
                    checkpoints += Checkpoint(
                        o.getString("name"), o.optString("room", ""),
                        MutableList(st.length()) { samples(st.getJSONObject(it)) },
                        o.optString("remindState").takeIf { it.isNotEmpty() }, o.optInt("remindMode", REMIND_NIGHT),
                        o.optString("lastState").takeIf { it.isNotEmpty() }, o.optLong("lastSeen", 0L),
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("HomePlaces", "讀取失敗", e)
        }
    }

    @Synchronized fun save() {
        fun samples(s: Samples) = JSONObject().put("name", s.name).put("vecs", JSONArray().apply {
            for (v in s.vecs) put(JSONArray().apply { for (x in v) put(Math.round(x * 1e4) / 1e4) })
        })
        val j = JSONObject()
            .put("rooms", JSONArray().apply { rooms.forEach { put(samples(it)) } })
            .put("checkpoints", JSONArray().apply {
                checkpoints.forEach { c ->
                    put(JSONObject().put("name", c.name).put("room", c.room)
                        .put("states", JSONArray().apply { c.states.forEach { put(samples(it)) } })
                        .put("remindState", c.remindState ?: "").put("remindMode", c.remindMode)
                        .put("lastState", c.lastState ?: "").put("lastSeen", c.lastSeen))
                }
            })
        val tmp = File(file.path + ".tmp")
        tmp.writeText(j.toString())
        tmp.renameTo(file)
    }

    @Synchronized fun room(name: String) = rooms.firstOrNull { it.name == name }
    @Synchronized fun checkpoint(name: String) = checkpoints.firstOrNull { it.name == name }

    @Synchronized fun removeRoom(name: String) { rooms.removeAll { it.name == name }; save() }
    @Synchronized fun removeCheckpoint(name: String) { checkpoints.removeAll { it.name == name }; save() }

    /** 加入一個樣本（教的時候）。太多時丟掉最舊的。 */
    @Synchronized fun add(target: Samples, e: FloatArray) {
        target.vecs += e
        while (target.vecs.size > MAX_SAMPLES) target.vecs.removeAt(0)
    }

    @Synchronized fun roomFor(name: String): Samples = room(name) ?: Samples(name).also { rooms += it }

    @Synchronized fun stateFor(cp: Checkpoint, state: String): Samples =
        cp.states.firstOrNull { it.name == state } ?: Samples(state).also { cp.states += it }

    @Synchronized fun checkpointFor(name: String, room: String): Checkpoint =
        checkpoint(name) ?: Checkpoint(name, room).also { checkpoints += it }

    /** 教過的房間中最像的（名稱, 分數, 和第二名的差距） */
    @Synchronized fun bestRoom(e: FloatArray): Triple<String, Float, Float>? {
        if (rooms.isEmpty()) return null
        val s = rooms.map { it.name to it.score(e) }.sortedByDescending { it.second }
        return Triple(s[0].first, s[0].second, s[0].second - (s.getOrNull(1)?.second ?: 0f))
    }

    /** 看到的檢查點與狀態：（檢查點, 狀態, 分數），沒看到回傳 null */
    @Synchronized fun matchCheckpoint(e: FloatArray, minScore: Float): Triple<Checkpoint, String, Float>? {
        var best: Triple<Checkpoint, String, Float>? = null
        for (c in checkpoints) {
            if (c.states.size < 2) continue
            val s = c.states.map { it.name to it.score(e) }.sortedByDescending { it.second }
            if (s[0].second < minScore || s[0].second - s[1].second < 0.005f) continue
            if (best == null || s[0].second > best.third) best = Triple(c, s[0].first, s[0].second)
        }
        return best
    }
}
