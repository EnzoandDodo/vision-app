package com.example.vision

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 說話字幕（語音轉文字），全部在手機上：
 *  - Silero VAD 判斷有沒有人在說話（每 32 毫秒一次）
 *  - 說話中每秒用 SenseVoice 辨識一次目前這句（灰字、會更新），停頓 0.6 秒算一句結束
 *  - SenseVoice 輸出簡體字 → 轉成臺灣正體（OpenCC 對照表）
 * 文字只交給畫面顯示：不存檔、不寫進錄影記錄、不推播、不上傳。畫面沒開著時不辨識。
 * 模型約 240 MB，不放在 APK 裡：第一次打開字幕時下載（檢查 SHA-256），存在 App 私有資料夾。
 */
class Captioner(
    context: Context,
    /** 要顯示的字幕（null = 清掉），在背景執行緒呼叫 */
    private val onText: (String?) -> Unit,
    /** 畫面有沒有開著（沒開就不辨識，省電） */
    private val visible: () -> Boolean,
    /** 說完一句（定稿）時呼叫：鸚鵡模式用；第二個參數是聽聲音認出的家人（認不出 null） */
    private val onFinal: (String, String?) -> Unit = { _, _ -> },
    /** 聲紋：這句話（16 kHz 樣本）是哪個家人說的，在字幕執行緒呼叫 */
    private val who: (FloatArray) -> String? = { null },
) {
    companion object {
        private const val TAG = "Captioner"
        private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/"
        /** 名稱、網址、SHA-256、大小 */
        val FILES = listOf(
            Triple("sense_voice.int8.onnx", BASE + "model.int8.onnx", "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51") to 239_233_841L,
            Triple("tokens.txt", BASE + "tokens.txt", "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc") to 315_894L,
        )
        val DOWNLOAD_MB get() = FILES.sumOf { it.second } / 1_000_000

        private const val RATE = 16000
        private const val WIN = 512
        private const val START = 0.5f          // 說話機率超過就開始一句
        private const val KEEP = 0.35f          // 低於這個算停頓
        private const val END_SILENCE = RATE * 6 / 10     // 停頓 0.6 秒算一句結束
        private const val PRE_ROLL = RATE / 2             // 開始前多留 0.5 秒，第一個字不會被切掉
        private const val MAX_SENTENCE = RATE * 15        // 一句最長 15 秒
        private const val PARTIAL_EVERY_MS = 1000L
        private const val SHOW_MS = 8000L                 // 說完的句子顯示 8 秒

        fun dir(context: Context) = File(context.filesDir, "asr")
        fun modelReady(context: Context) = FILES.all { (f, size) -> File(dir(context), f.first).length() == size }
        fun deleteModel(context: Context) { dir(context).deleteRecursively() }

        /** 下載模型（背景執行緒）。progress：0..100；回傳錯誤訊息，成功回傳 null */
        fun download(context: Context, cancel: () -> Boolean, progress: (Int) -> Unit): String? =
            ModelFiles.download(dir(context), FILES, cancel, progress)
    }

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "caption").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val queued = AtomicInteger(0)
    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null
    private val s2tw by lazy { S2TW(appContext) }

    @Volatile var error: String? = null; private set
    @Volatile var lastMs = 0f; private set

    // 斷句狀態（只在 caption 執行緒使用）
    private var pending = FloatArray(0)
    private val preRoll = ArrayDeque<FloatArray>()
    private var speech: FloatArrayBuilder? = null
    private var silence = 0
    private var lastPartial = 0L
    private val finals = ArrayDeque<Pair<Long, String>>()
    private var shown: String? = null

    /**
     * 聲音執行緒每 0.5 秒呼叫一次（16 kHz）。
     * @param muted 手機自己正在念（語音播報、鸚鵡）：這段聲音不辨識
     */
    fun feed(samples: FloatArray, muted: Boolean = false) {
        if (error != null) return
        if (!visible()) { if (shown != null || speech != null) executor.execute { reset() }; return }
        if (queued.get() > 20) { executor.execute { reset() }; return }   // 積了 10 秒以上：手機太慢，重新開始
        queued.incrementAndGet()
        executor.execute {
            try { if (muted) mute() else process(samples) } catch (t: Throwable) {
                Log.e(TAG, "字幕失敗", t)
                error = t.message ?: t.javaClass.simpleName
                onText(null)
            } finally { queued.decrementAndGet() }
        }
    }

    private fun ensure() {
        if (vad == null) {
            vad = Vad(appContext.assets, VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(model = "asr_vad.onnx", windowSize = WIN),
                sampleRate = RATE, numThreads = 1,
            ))
        }
        if (recognizer == null) {
            val d = dir(appContext)
            recognizer = OfflineRecognizer(null, OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(model = File(d, FILES[0].first.first).path, useInverseTextNormalization = true),
                    tokens = File(d, FILES[1].first.first).path,
                    numThreads = 2,
                ),
            ))
        }
    }

    /** 自己在念的時候：丟掉正在收的那句（裡面混了自己的聲音），只讓舊字幕照常消失 */
    private fun mute() {
        speech = null; pending = FloatArray(0); preRoll.clear(); silence = 0
        show(null, SystemClock.elapsedRealtime(), onlyExpire = true)
    }

    private fun process(chunk: FloatArray) {
        ensure()
        val v = vad!!
        val all = pending + chunk
        var off = 0
        val now = SystemClock.elapsedRealtime()
        while (off + WIN <= all.size) {
            val w = all.copyOfRange(off, off + WIN)
            off += WIN
            val p = v.compute(w)
            val sp = speech
            if (sp == null) {
                preRoll.addLast(w)
                while (preRoll.size * WIN > PRE_ROLL) preRoll.removeFirst()
                if (p >= START) {
                    speech = FloatArrayBuilder().also { b -> preRoll.forEach { b.add(it) } }
                    preRoll.clear(); silence = 0; lastPartial = now
                }
            } else {
                sp.add(w)
                silence = if (p < KEEP) silence + WIN else 0
                if (silence >= END_SILENCE || sp.size >= MAX_SENTENCE) {
                    val audio = sp.toArray()
                    val text = decode(audio)
                    speech = null
                    if (text.isNotEmpty()) {
                        val w = try { who(audio) } catch (t: Throwable) { Log.e(TAG, "who", t); null }
                        finals.addLast(now to (w?.let { "$it：$text" } ?: text))
                        onFinal(text, w)
                    }
                    while (finals.size > 2) finals.removeFirst()
                    show(null, now)
                }
            }
        }
        pending = all.copyOfRange(off, all.size)
        val sp = speech
        // 說話中的這句：聲音沒有積著等處理時才更新（慢的手機少更新幾次，但不丟聲音）
        if (sp != null && queued.get() <= 1 && now - lastPartial >= maxOf(PARTIAL_EVERY_MS, (lastMs * 2).toLong()) && sp.size >= RATE / 2) {
            lastPartial = now
            show(decode(sp.toArray()), now)
        } else show(null, now, onlyExpire = true)
    }

    /** 顯示：最近說完的句子（8 秒內）＋說話中的這句 */
    private fun show(partial: String?, now: Long, onlyExpire: Boolean = false) {
        val before = finals.size
        while (finals.isNotEmpty() && now - finals.first().first > SHOW_MS) finals.removeFirst()
        if (onlyExpire && before == finals.size) return
        val lines = finals.map { it.second } + listOfNotNull(partial?.takeIf { it.isNotEmpty() }?.let { "$it…" })
        val text = lines.joinToString("\n").ifEmpty { null }
        if (text != shown) { shown = text; onText(text) }
    }

    private fun decode(samples: FloatArray): String {
        val r = recognizer!!
        val t0 = SystemClock.elapsedRealtime()
        val s = r.createStream()
        try {
            s.acceptWaveform(samples, RATE)
            r.decode(s)
            lastMs = (SystemClock.elapsedRealtime() - t0).toFloat()
            return s2tw.convert(r.getResult(s).text.trim())
        } finally { s.release() }
    }

    private fun reset() {
        speech = null; pending = FloatArray(0); preRoll.clear(); finals.clear()
        vad?.reset()
        if (shown != null) { shown = null; onText(null) }
    }

    fun close() {
        executor.execute {
            reset()
            vad?.release(); vad = null
            recognizer?.release(); recognizer = null
        }
        executor.shutdown()
    }

    private class FloatArrayBuilder {
        private var buf = FloatArray(RATE * 4)
        var size = 0; private set
        fun add(a: FloatArray) {
            if (size + a.size > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + a.size))
            System.arraycopy(a, 0, buf, size, a.size); size += a.size
        }
        fun toArray() = buf.copyOf(size)
    }
}

/** 簡體 → 臺灣正體（OpenCC 對照表，assets/asr_s2tw.json）：最長詞優先，先簡→繁、再換成臺灣用詞 */
class S2TW(context: Context) {
    private val tables: List<Pair<Map<String, String>, Int>>

    init {
        val j = JSONObject(context.assets.open("asr_s2tw.json").bufferedReader().use { it.readText() })
        fun map(k: String) = j.getJSONObject(k).let { o -> HashMap<String, String>(o.length() * 2).apply { for (key in o.keys()) put(key, o.getString(key)) } }
        tables = listOf(map("st") to j.getInt("stMax"), map("tw") to j.getInt("twMax"))
    }

    fun convert(input: String): String {
        var text = input
        for ((table, max) in tables) {
            val sb = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                var n = minOf(max, text.length - i)
                var hit: String? = null
                while (n > 0) { hit = table[text.substring(i, i + n)]; if (hit != null) break; n-- }
                if (hit != null) { sb.append(hit); i += n } else { sb.append(text[i]); i++ }
            }
            text = sb.toString()
        }
        return text
    }
}
