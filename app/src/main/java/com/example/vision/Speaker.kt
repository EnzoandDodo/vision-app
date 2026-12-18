package com.example.vision

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * 語音播報：用手機內建的文字轉語音（不用網路）。
 *
 * - 家人出現：「爸爸，你好」；登記的寵物出現：「看到咪咪」
 * - 警報、找到東西、手勢的回應也會唸出來
 * - 同一個人 / 同一隻寵物 10 分鐘內只打招呼一次
 */
class Speaker(context: Context, private val voice: VoiceSettings) {

    companion object {
        private const val TAG = "Speaker"
        private const val GREET_COOLDOWN_MS = 10 * 60_000L
        private val EMOJI = Regex("[\\p{So}\\p{Cn}\\uFE0F\\u200D]")
    }

    @Volatile private var ready = false
    /** 給設定畫面顯示的狀態 */
    @Volatile var status = "初始化中…"; private set
    private val lastGreet = HashMap<String, Long>()
    private var utterance = 0

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { code ->
        if (code != TextToSpeech.SUCCESS) {
            status = "這支手機沒有可用的語音引擎"
            return@TextToSpeech
        }
        ready = true
        status = pickLanguage()
    }

    private fun pickLanguage(): String {
        for (loc in listOf(Locale.TAIWAN, Locale("zh", "TW"), Locale.CHINESE, Locale.SIMPLIFIED_CHINESE)) {
            val r = tts.setLanguage(loc)
            if (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED) {
                return "可用（${loc.displayName}）"
            }
        }
        return "語音引擎沒有中文，請到手機設定 → 文字轉語音 下載中文語音"
    }

    /** @param urgent 警報：插隊，打斷正在唸的 */
    fun say(text: String, urgent: Boolean = false) {
        if (!voice.enabled || !ready) return
        val clean = text.replace(EMOJI, "").trim()
        if (clean.isEmpty()) return
        val mode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts.speak(clean, mode, null, "u${utterance++}")
    }

    fun stop() {
        if (ready) tts.stop()
    }

    /** 分析執行緒每幀呼叫：家人和寵物第一次出現時打招呼 */
    fun greet(faces: List<FaceLabel>, petNames: Collection<String>) {
        if (!voice.enabled || !ready) return
        val now = SystemClock.elapsedRealtime()
        if (voice.greetFamily) {
            faces.filter { it.state == FaceLabel.State.KNOWN }.mapNotNull { it.name }.distinct().forEach { name ->
                if (cooled("p:$name", now)) say("$name，你好")
            }
        }
        if (voice.greetPets) {
            petNames.distinct().forEach { name -> if (cooled("a:$name", now)) say("看到$name") }
        }
    }

    private fun cooled(key: String, now: Long): Boolean {
        val last = lastGreet[key]
        if (last != null && now - last < GREET_COOLDOWN_MS) return false
        lastGreet[key] = now
        return true
    }

    fun close() {
        try {
            tts.stop(); tts.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "關閉語音失敗", e)
        }
    }
}
