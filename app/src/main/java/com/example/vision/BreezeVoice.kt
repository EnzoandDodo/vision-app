package com.example.vision

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 台灣腔女聲：聯發科 Breeze2-VITS（從 BreezyVoice 精簡，給手機用），用 sherpa-onnx 在手機上合成，不用網路。
 * 模型約 124 MB，不放在 APK 裡：在「選擇聲音」選它時才從 Hugging Face 下載（固定版本、檢查 SHA-256）。
 * 只認中文字：數字先轉中文（SpeechText），有英文字母的句子由 Speaker 改用手機內建的聲音念。
 */
class BreezeVoice(context: Context) {
    companion object {
        private const val TAG = "BreezeVoice"
        private const val BASE = "https://huggingface.co/MediaTek-Research/Breeze2-VITS-onnx/resolve/4592eb1dc4222707c7a6482d3df4bc263c441041/"
        /** 名稱、網址、SHA-256、大小 */
        val FILES = listOf(
            Triple("breeze2-vits.onnx", BASE + "breeze2-vits.onnx", "13c5d190f911e8ab78db460749b5216663ea0b9497d4d4a2f35800b86fa4d6cf") to 121_082_293L,
            Triple("lexicon.txt", BASE + "lexicon.txt", "fee63cb838fd0fb295292df8e42fcf5470204b4ced1f4fea8a9a01ef6cc1255e") to 2_518_311L,
            Triple("tokens.txt", BASE + "tokens.txt", "34b035b9aeb070df6188b022f29c00e0e142c7ade9f25611ced65db5e9cc8402") to 331L,
        )
        val DOWNLOAD_MB get() = FILES.sumOf { it.second } / 1_000_000

        fun dir(context: Context) = File(context.filesDir, "tts-breeze2")
        fun modelReady(context: Context) = ModelFiles.ready(dir(context), FILES)
        fun deleteModel(context: Context) { dir(context).deleteRecursively() }
        fun download(context: Context, cancel: () -> Boolean, progress: (Int) -> Unit): String? =
            ModelFiles.download(dir(context), FILES, cancel, progress)
    }

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "breeze-tts") }
    private var tts: OfflineTts? = null
    private var track: AudioTrack? = null
    /** 每次打斷（插隊、停止）加一：舊的句子就不念了 */
    private val gen = AtomicInteger(0)
    private val queued = AtomicInteger(0)
    @Volatile private var playing = false
    @Volatile var error: String? = null; private set

    /** 有句子在排隊、正在合成或正在播 */
    fun busy() = playing || queued.get() > 0

    /** @param flush 插隊：打斷正在念的、清掉排隊的 */
    fun speak(text: String, flush: Boolean = false) {
        if (flush) stop()
        val my = gen.get()
        queued.incrementAndGet()
        executor.execute {
            try { if (gen.get() == my) play(text, my) } catch (t: Throwable) {
                Log.e(TAG, "合成失敗", t)
                error = t.message ?: t.javaClass.simpleName
            } finally { queued.decrementAndGet(); playing = false }
        }
    }

    /** 先在背景載入模型、跑一次短句（第一次比較慢），真的要念時才快 */
    fun warmUp() = executor.execute {
        try { if (tts == null) load().generate("你好", 0, 1.0f) } catch (t: Throwable) {
            Log.e(TAG, "載入失敗", t)
            error = t.message ?: t.javaClass.simpleName
        }
    }

    fun stop() {
        gen.incrementAndGet()
        try { track?.pause(); track?.flush() } catch (_: Exception) {}
    }

    private fun load(): OfflineTts {
        tts?.let { return it }
        val d = dir(appContext)
        val t = OfflineTts(null, OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = File(d, "breeze2-vits.onnx").absolutePath,
                    lexicon = File(d, "lexicon.txt").absolutePath,
                    tokens = File(d, "tokens.txt").absolutePath,
                ),
                numThreads = 2,
                debug = false,
                provider = "cpu",
            ),
            maxNumSentences = 1,   // 一句一句合成、合成好就先播，第一句比較快出聲
        ))
        tts = t
        return t
    }

    private fun track(rate: Int): AudioTrack {
        track?.takeIf { it.sampleRate == rate }?.let { return it }
        track?.release()
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(min, rate * 4 / 5))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        return t
    }

    private fun play(text: String, my: Int) {
        val t = load()
        val out = track(t.sampleRate())
        playing = true
        var written = 0L
        out.play()
        val startHead = out.playbackHeadPosition.toLong() and 0xffffffffL
        t.generateWithCallback(SpeechText.normalize(text), 0, 1.0f) { samples ->
            if (gen.get() != my) return@generateWithCallback 0   // 被打斷：停止合成
            louder(samples)
            out.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
            written += samples.size
            1
        }
        // 等播完（busy() 要到真的念完才放開，麥克風才不會聽到自己）
        val until = SystemClock.elapsedRealtime() + written * 1000 / t.sampleRate() + 2000
        while (gen.get() == my && SystemClock.elapsedRealtime() < until) {
            val head = (out.playbackHeadPosition.toLong() and 0xffffffffL) - startHead
            if (head >= written) break
            Thread.sleep(30)
        }
        if (gen.get() == my && queued.get() <= 1) out.pause()
    }

    /** 模型的聲音很小（最大約 0.07）：每句放大到最大 0.8（最多 12 倍），和網頁版相同 */
    private fun louder(s: FloatArray) {
        var peak = 0f
        for (v in s) peak = maxOf(peak, kotlin.math.abs(v))
        val g = if (peak > 0f) minOf(12f, 0.8f / peak) else 1f
        for (i in s.indices) s[i] *= g
    }

    fun close() {
        stop()
        executor.execute {
            try { track?.release(); tts?.release() } catch (_: Exception) {}
            track = null; tts = null
        }
        executor.shutdown()
    }
}
