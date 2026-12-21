package com.example.vision

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gemini 雲端聲音（比手機上的聲音自然）：經網頁版伺服器的 /api/ai 轉接（金鑰只在 Cloudflare），回來的是 24 kHz 16-bit PCM。
 * - 念的文字會送到 Google；要網路，第一次念一句約 1～2 秒
 * - 短句（歡迎光臨這類）存在手機的快取，同一句第二次馬上念
 * - 失敗（沒網路、額度用完）就交給 [fallback] 用手機上的聲音念，10 分鐘內不再試
 * 和網頁版 web/js/cloudvoice.js 相同。
 */
class CloudVoice(context: Context) {
    companion object {
        private const val TAG = "CloudVoice"
        private const val BASE = "https://vision-app-pwa.pages.dev/api/ai/gemini/"
        /** 新的先試；成功的記住 */
        val MODELS = listOf("gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-3.1-flash-tts-preview", "gemini-2.5-flash-preview-tts")
        /** 聲音：名稱 → 說明 */
        val VOICES = linkedMapOf("Kore" to "女聲1", "Aoede" to "女聲2", "Puck" to "男聲1", "Charon" to "男聲2")
        private const val CACHE_MAX = 200
        private const val CACHE_TEXT = 60
        private const val DOWN_MS = 10 * 60_000L

        /** 給模型的念法說明（只念引號裡的話） */
        fun prompt(text: String, lang: String) = when (lang) {
            "en" -> "Say this in a warm, natural, friendly shop-assistant voice: $text"
            "ja" -> "温かく自然な、丁寧な店員の話し方で読んでください：$text"
            "ko" -> "따뜻하고 자연스러운 친절한 점원 말투로 읽어 주세요: $text"
            else -> "用台灣華語的口音、自然親切的語氣念出下面這句（只念這句）：$text"
        }
    }

    private val cacheDir = File(context.cacheDir, "cloud_tts").apply { mkdirs() }
    private val exec = Executors.newSingleThreadExecutor()
    private val gen = AtomicInteger()
    private val queued = AtomicInteger()
    @Volatile private var playing = false
    @Volatile private var downUntil = 0L
    @Volatile var lastError: String? = null; private set
    @Volatile var model: String? = null; private set
    private var track: AudioTrack? = null

    /** 現在可以用（最近沒失敗） */
    val available: Boolean get() = SystemClock.elapsedRealtime() >= downUntil
    fun busy() = playing || queued.get() > 0

    /** 念一句；失敗就呼叫 fallback（在背景執行緒） */
    fun speak(text: String, lang: String, voiceName: String, flush: Boolean = false, fallback: (String) -> Unit) {
        if (flush) stop()
        val my = gen.get()
        queued.incrementAndGet()
        exec.execute {
            try {
                if (gen.get() != my) return@execute
                val pcm = try { fetch(text, lang, voiceName) } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    Log.w(TAG, "雲端聲音失敗：$lastError")
                    downUntil = SystemClock.elapsedRealtime() + DOWN_MS
                    null
                }
                if (gen.get() != my) return@execute
                if (pcm == null) { fallback(text); return@execute }
                play(pcm.first, pcm.second, my)
            } finally { queued.decrementAndGet() }
        }
    }

    fun stop() {
        gen.incrementAndGet()
        try { track?.pause(); track?.flush() } catch (_: Exception) {}
    }

    fun close() { stop(); exec.execute { track?.release(); track = null }; exec.shutdown() }

    /** 試聽、設定畫面用：清掉失敗記錄 */
    fun resetError() { downUntil = 0L; lastError = null }

    private fun key(text: String, lang: String, voiceName: String) =
        MessageDigest.getInstance("SHA-1").digest("$voiceName|$lang|$text".toByteArray()).joinToString("") { "%02x".format(it) }

    /** 回傳（PCM，取樣率） */
    private fun fetch(text: String, lang: String, voiceName: String): Pair<ByteArray, Int> {
        val cacheable = text.length <= CACHE_TEXT
        val f = File(cacheDir, key(text, lang, voiceName) + ".pcm")
        if (cacheable && f.exists()) { f.setLastModified(System.currentTimeMillis()); return f.readBytes() to 24000 }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt(text, lang))))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)))))
            .toString()
        var last: Exception? = null
        for (m in model?.let { listOf(it) + MODELS.filter { x -> x != it } } ?: MODELS) {
            val conn = URL(BASE + m).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"; conn.connectTimeout = 8_000; conn.readTimeout = 20_000; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val text2 = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
                if (code == 404 || code == 400) { last = Exception("$m HTTP $code"); continue }     // 沒有這個模型：試下一個
                if (code !in 200..299) throw Exception("HTTP $code " + Regex("\"message\"\\s*:\\s*\"([^\"]{0,120})").find(text2)?.groupValues?.get(1).orEmpty())
                val parts = JSONObject(text2).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                for (i in 0 until parts.length()) {
                    val d = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    val rate = Regex("rate=(\\d+)").find(d.optString("mimeType"))?.groupValues?.get(1)?.toInt() ?: 24000
                    val pcm = Base64.decode(d.getString("data"), Base64.DEFAULT)
                    model = m
                    if (cacheable && rate == 24000) { f.writeBytes(pcm); trim() }
                    return pcm to rate
                }
                throw Exception("回覆裡沒有聲音")
            } finally { conn.disconnect() }
        }
        throw last ?: Exception("沒有可用的雲端聲音模型")
    }

    private fun trim() {
        val files = cacheDir.listFiles() ?: return
        if (files.size <= CACHE_MAX) return
        files.sortedBy { it.lastModified() }.take(files.size - CACHE_MAX).forEach { it.delete() }
    }

    private fun play(pcm: ByteArray, rate: Int, my: Int) {
        val t = track?.takeIf { it.sampleRate == rate } ?: run {
            track?.release()
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), rate))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build().also { track = it }
        }
        playing = true
        try {
            t.play()
            val start = t.playbackHeadPosition.toLong() and 0xffffffffL
            var off = 0
            while (off < pcm.size && gen.get() == my) {
                val n = t.write(pcm, off, minOf(8192, pcm.size - off), AudioTrack.WRITE_BLOCKING)
                if (n <= 0) break
                off += n
            }
            val frames = off / 2L
            val until = SystemClock.elapsedRealtime() + frames * 1000 / rate + 1500
            while (gen.get() == my && SystemClock.elapsedRealtime() < until) {
                if ((t.playbackHeadPosition.toLong() and 0xffffffffL) - start >= frames) break
                Thread.sleep(30)
            }
            if (gen.get() == my && queued.get() <= 1) t.pause()
        } finally { playing = false }
    }
}
