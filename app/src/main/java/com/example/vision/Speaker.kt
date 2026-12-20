package com.example.vision

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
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
    private val appContext = context.applicationContext
    /** 台灣腔女聲（選了、模型也下載好才用；沒有就用手機內建的聲音） */
    private var breezeVoice: BreezeVoice? = null

    companion object {
        private const val TAG = "Speaker"
        private const val GREET_COOLDOWN_MS = 10 * 60_000L
        private const val ECHO_TAIL_MS = 800L
        private val EMOJI = Regex("[\\p{So}\\p{Cn}\\uFE0F\\u200D]")
    }

    @Volatile private var ready = false
    /** 給設定畫面顯示的狀態 */
    @Volatile var status = "初始化中…"; private set
    private val lastGreet = HashMap<String, Long>()
    private var utterance = 0
    @Volatile private var lastActive = 0L

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { code ->
        if (code != TextToSpeech.SUCCESS) {
            status = "這支手機沒有可用的語音引擎"
            return@TextToSpeech
        }
        ready = true
        status = pickLanguage()
        applyVoice()
    }

    /**
     * 這支手機可用的中文聲音（台灣優先），只列不用網路的：
     * 念的內容可能有家人名字，不送到雲端。
     */
    fun voices(): List<Voice> {
        if (!ready) return emptyList()
        val all = try { tts.voices?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }
        return all.filter { v ->
            v.locale.language in setOf("zh", "cmn") && !v.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in (v.features ?: emptySet())
        }.sortedWith(compareBy({ if (isTW(it)) 0 else 1 }, { it.locale.toString() }, { it.name }))
    }

    private fun isTW(v: Voice) = v.locale.country.equals("TW", true)

    /** 要念的這句用不用 Breeze：選了、模型在、沒出錯，而且句子裡沒有英文 */
    private fun breeze(text: String): BreezeVoice? {
        if (!voice.breeze || SpeechText.hasLatin(text)) return null
        val b = breezeVoice ?: synchronized(this) {
            breezeVoice ?: if (BreezeVoice.modelReady(appContext)) BreezeVoice(appContext).also { breezeVoice = it } else null
        }
        return b?.takeIf { it.error == null }
    }

    /** 套用設定裡選的聲音和音高（設定改了也呼叫） */
    fun applyVoice(): String {
        if (ready) {
            tts.setPitch(voice.pitch)
            val chosen = voices().firstOrNull { it.name == voice.voiceName }
            status = if (chosen != null && tts.setVoice(chosen) == TextToSpeech.SUCCESS) "可用（${voiceLabel(chosen)}）" else pickLanguage()
        }
        if (voice.breeze && BreezeVoice.modelReady(appContext)) {
            if (breezeVoice == null) synchronized(this) {
                if (breezeVoice == null) breezeVoice = BreezeVoice(appContext).also { it.warmUp() }
            }
            status = breezeVoice?.error?.let { "台灣腔女聲無法使用：$it（改用手機內建的聲音）" }
                ?: "可用（台灣腔女聲 Breeze2；有英文的句子用手機內建的聲音）"
        }
        return status
    }

    /** 給人看的名稱：例如「中文（台灣）· cmn-tw-x-ctc-local」 */
    fun voiceLabel(v: Voice) = "${v.locale.getDisplayName(Locale.TAIWAN)} · ${v.name}"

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
    /** @param force 試聽：語音播報關著也念 */
    fun say(text: String, urgent: Boolean = false, force: Boolean = false) {
        if (!voice.enabled && !force) return
        val clean = text.replace(EMOJI, "").trim()
        if (clean.isEmpty()) return
        val b = breeze(clean)
        if (b == null && !ready) return
        lastActive = SystemClock.elapsedRealtime()
        if (b != null) {
            if (urgent && ready) tts.stop()
            b.speak(clean, flush = urgent)
            return
        }
        if (urgent) breezeVoice?.stop()
        val mode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts.speak(clean, mode, null, "u${utterance++}")
    }

    /** 鸚鵡模式：念出聽到的話（不看「語音播報」開關，只看鸚鵡模式自己的開關） */
    fun parrot(text: String) {
        val clean = text.replace(EMOJI, "").trim()
        if (clean.isEmpty()) return
        val b = breeze(clean)
        if (b == null && !ready) return
        lastActive = SystemClock.elapsedRealtime()
        if (b != null) b.speak(clean) else tts.speak(clean, TextToSpeech.QUEUE_ADD, null, "p${utterance++}")
    }

    /**
     * 正在念（或剛念完 0.8 秒內）：這段時間麥克風聽到的是自己的聲音，
     * 字幕不辨識，免得鸚鵡一直重複自己說的話。
     */
    fun busy(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (breezeVoice?.busy() == true) lastActive = now
        if (ready && tts.isSpeaking) lastActive = now
        return now - lastActive < ECHO_TAIL_MS
    }

    fun stop() {
        breezeVoice?.stop()
        if (ready) tts.stop()
    }

    /** 分析執行緒每幀呼叫：家人和寵物第一次出現時打招呼 */
    fun greet(faces: List<FaceLabel>, petNames: Collection<String>) {
        if (!voice.enabled) return
        val now = SystemClock.elapsedRealtime()
        if (voice.greetFamily) {
            faces.filter { it.state == FaceLabel.State.KNOWN }.mapNotNull { it.name }.distinct().forEach { name ->
                if (cooled("p:$name", now)) say("$name，${ShopGreeter.timeWord()}")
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
            breezeVoice?.close(); breezeVoice = null
            tts.stop(); tts.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "關閉語音失敗", e)
        }
    }
}
