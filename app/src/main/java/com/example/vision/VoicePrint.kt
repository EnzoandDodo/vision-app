package com.example.vision

import android.content.Context
import android.util.Base64
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * 聲紋：聽聲音認出是哪個家人在說話（全部在這支手機上，聲音和聲紋都不上傳）。
 *
 * - 模型：3D-Speaker CAM++ 中文（Apache-2.0，約 28 MB），一句話 → 192 維聲紋。第一次用時下載（檢查 SHA-256）
 * - 學：登記的家人「單獨」在鏡頭前、被認出時說的話，就加進他的聲紋（每人最多留最近 [MAX_SAMPLES] 句）
 *   已經學過幾句後，和他自己的聲紋差太多（可能是電視或鏡頭外的人）、或比較像別人，就不學
 * - 認：學滿 [MIN_SAMPLES] 句的人才認；最像的人相似度要夠高、也要比第二像的人高一截
 * 和網頁版 web/js/voiceprint.js 相同規則；前處理由 scripts/download_speaker_model.py 和 sherpa-onnx 比對過。
 */
class VoicePrint(context: Context) {
    companion object {
        private const val TAG = "VoicePrint"
        private const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
        val FILES = listOf(Triple("campplus.onnx", URL, "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25") to 28_281_139L)
        val DOWNLOAD_MB get() = FILES.sumOf { it.second } / 1_000_000

        const val MAX_SAMPLES = 20
        const val MIN_SAMPLES = 3
        /** 一句至少 1 秒才算聲紋 */
        const val MIN_SECONDS = 1.0f
        /** 認得出：相似度至少這麼高，而且比第二像的人高 [MARGIN] */
        const val MATCH = 0.5f
        const val MARGIN = 0.1f
        /** 學：已經有聲紋的人，和自己的聲紋至少要這麼像才加進去 */
        const val LEARN_MIN = 0.3f

        fun dir(context: Context) = File(context.filesDir, "speaker")
        fun modelReady(context: Context) = ModelFiles.ready(dir(context), FILES)
        fun deleteModel(context: Context) { dir(context).deleteRecursively() }

        fun cos(a: FloatArray, b: FloatArray): Float {
            var d = 0f; var na = 0f; var nb = 0f
            for (i in a.indices) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
            return if (na == 0f || nb == 0f) 0f else d / sqrt(na * nb)
        }

        fun normalize(a: FloatArray): FloatArray {
            var n = 0f
            for (x in a) n += x * x
            n = sqrt(n)
            return if (n == 0f) a else FloatArray(a.size) { a[it] / n }
        }
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("voiceprints", Context.MODE_PRIVATE)
    private var extractor: SpeakerEmbeddingExtractor? = null
    @Volatile var error: String? = null; private set
    @Volatile private var downloading = false

    // ---------------- 模型 ----------------

    /** 模型還沒下載就在背景下載（約 28 MB，一次） */
    fun ensureModel() {
        if (downloading || modelReady(appContext)) return
        downloading = true
        Thread({
            val e = ModelFiles.download(dir(appContext), FILES, { false }) { }
            if (e != null) { error = "聲紋模型下載失敗：$e"; Log.w(TAG, e) }
            downloading = false
        }, "voiceprint-download").start()
    }

    /** 一句話的聲紋（在字幕的背景執行緒呼叫）；模型沒好或太短回傳 null */
    @Synchronized fun embed(samples: FloatArray, rate: Int = 16000): FloatArray? {
        if (samples.size < rate * MIN_SECONDS || !modelReady(appContext)) return null
        return try {
            val ex = extractor ?: SpeakerEmbeddingExtractor(null, SpeakerEmbeddingExtractorConfig(
                model = File(dir(appContext), "campplus.onnx").absolutePath, numThreads = 1, debug = false, provider = "cpu",
            )).also { extractor = it }
            val s = ex.createStream()
            try {
                s.acceptWaveform(samples, rate)
                s.inputFinished()
                if (!ex.isReady(s)) null else normalize(ex.compute(s))
            } finally { s.release() }
        } catch (t: Throwable) {
            error = "聲紋：${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, "embed", t)
            null
        }
    }

    @Synchronized fun close() { extractor?.release(); extractor = null }

    // ---------------- 每個人的聲紋 ----------------

    private val cache = HashMap<String, List<FloatArray>>()

    @Synchronized fun samples(person: String): List<FloatArray> = cache.getOrPut(person) {
        val s = prefs.getString(person, null) ?: return@getOrPut emptyList()
        s.split(',').filter { it.isNotEmpty() }.mapNotNull {
            try {
                val bb = ByteBuffer.wrap(Base64.decode(it, Base64.NO_WRAP)).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(bb.remaining() / 4) { bb.getFloat() }
            } catch (e: Exception) { null }
        }
    }

    private fun save(person: String, list: List<FloatArray>) {
        cache[person] = list
        if (list.isEmpty()) { prefs.edit().remove(person).apply(); return }
        val s = list.joinToString(",") { a ->
            val bb = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            a.forEach { bb.putFloat(it) }
            Base64.encodeToString(bb.array(), Base64.NO_WRAP)
        }
        prefs.edit().putString(person, s).apply()
    }

    @Synchronized fun people(): List<String> = prefs.all.keys.filter { samples(it).isNotEmpty() }.sorted()
    @Synchronized fun count(person: String) = samples(person).size
    @Synchronized fun clear(person: String) = save(person, emptyList())

    private fun centroid(list: List<FloatArray>): FloatArray {
        val c = FloatArray(list[0].size)
        for (a in list) for (i in c.indices) c[i] += a[i]
        return normalize(c)
    }

    /** 認：這句是誰說的（學滿 MIN_SAMPLES 句的人才認）；認不出回傳 null */
    @Synchronized fun identify(emb: FloatArray): String? {
        val scores = people().mapNotNull { p -> samples(p).takeIf { it.size >= MIN_SAMPLES }?.let { p to cos(emb, centroid(it)) } }
            .sortedByDescending { it.second }
        val best = scores.firstOrNull() ?: return null
        val second = scores.getOrNull(1)?.second ?: -1f
        return if (best.second >= MATCH && best.second - second >= MARGIN) best.first else null
    }

    /** 學：這句是 person 說的（他單獨在鏡頭前）。不像他、或比較像別人就不學；回傳有沒有學 */
    @Synchronized fun learn(person: String, emb: FloatArray): Boolean {
        val list = samples(person)
        if (list.size >= MIN_SAMPLES && cos(emb, centroid(list)) < LEARN_MIN) return false
        val other = identify(emb)
        if (other != null && other != person) return false
        save(person, (list + emb).takeLast(MAX_SAMPLES))
        return true
    }
}
