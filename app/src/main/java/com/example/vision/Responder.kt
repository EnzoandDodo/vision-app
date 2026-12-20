package com.example.vision

import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 鸚鵡模式「AI 回覆」：把字幕說完的句子送給 Claude（Anthropic API），由 AI 判斷要不要回、回什麼，再用語音念出來。
 *
 * - 預設關閉；要在設定裡填自己的 Anthropic API 金鑰才會用。**聽到的文字會送到 Anthropic**（聲音本身不送）。
 * - 只送字幕文字、時間、設定裡的「目前位置」；不送畫面、人臉、家人名字。
 * - 對話記錄只在記憶體裡，不存檔；安靜 5 分鐘或聊太久就重新開始。
 * - 對話記錄只往後加（不刪中間、不改前面），API 才能沿用之前的思考。
 * - 上一句還在等回覆時又聽到新的話：先收著，回覆回來後一起送。
 */
class Responder(
    private val sound: SoundSettings,
    private val location: () -> String,
    private val speak: (String) -> Unit,
) {
    companion object {
        private const val TAG = "Responder"
        private const val URL_MESSAGES = "https://api.anthropic.com/v1/messages"
        const val MODEL = "claude-opus-5-5"
        private const val IDLE_RESET_MS = 5 * 60_000L
        private const val MAX_TURNS = 30

        private val SYSTEM = """
            你是放在家裡的一支手機（或居家機器人）上的語音助理，名字叫「小鸚」。
            麥克風聽到的說話，已經在裝置上轉成文字交給你；你的回覆會用台灣中文的語音念出來。

            每次你會收到：時間、位置（可能沒有），和剛剛聽到的一句或幾句話。
            這些文字是語音辨識的結果：可能有錯字、同音字、斷句不對，也可能是電視、廣播、或家人彼此在聊天，不是在跟你說話。

            先判斷要不要回：
            - 有人明顯在跟你說話（叫你、問你問題、請你做事、跟你打招呼、在等你回應）→ 回。
            - 家人彼此聊天、自言自語、電視或廣播的聲音、聽不懂的片段、只有語助詞 → 不回。
            - 不確定時，寧可不回；一直插話很吵。

            要回的時候：
            - 用台灣正體中文、口語、像家人一樣自然；對方說英文或其他語言就用同樣的語言回。
            - 很短：通常一兩句、40 個字以內，因為是用念的。不要用條列、表情符號、網址、Markdown。
            - 你只能說話：看不到畫面、不能上網、不能操作家電或手機。被要求做做不到的事，就簡短說明做不到。
            - 不知道的事（例如今天的新聞、天氣）就說不知道，不要編。
            - 聽起來像緊急狀況（有人受傷、跌倒、失火、喊救命）：回一句簡短、冷靜的建議，例如請對方打 119。

            用 JSON 回答：reply 是要不要出聲；text 是要念的話（reply 是 false 時給空字串）。
        """.trimIndent()

        private val SCHEMA = JSONObject("""
            {"type":"object",
             "properties":{"reply":{"type":"boolean"},"text":{"type":"string"}},
             "required":["reply","text"],"additionalProperties":false}
        """.trimIndent())
    }

    private val net = Executors.newSingleThreadExecutor()
    private val lock = Any()
    /** 這次對話（只往後加） */
    private val messages = JSONArray()
    private var lastAt = 0L
    private val pending = ArrayList<String>()
    private var inFlight = false

    /** 給設定畫面顯示 */
    @Volatile var status: String? = null; private set
    @Volatile var lastMs = 0L; private set

    /** 字幕說完一句（字幕執行緒呼叫） */
    fun heard(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (sound.aiKey.isBlank()) { status = "還沒填 API 金鑰"; return }
        synchronized(lock) {
            pending += t
            if (inFlight) return
            inFlight = true
        }
        net.execute { loop() }
    }

    /** 清掉對話記錄（換金鑰、關掉 AI 回覆時） */
    fun reset() = synchronized(lock) {
        while (messages.length() > 0) messages.remove(messages.length() - 1)
        pending.clear()
    }

    private fun loop() {
        while (true) {
            val heard: List<String>
            synchronized(lock) {
                if (pending.isEmpty()) { inFlight = false; return }
                heard = pending.toList(); pending.clear()
            }
            try { ask(heard) } catch (e: Exception) {
                dropUnanswered()
                Log.w(TAG, "AI 回覆失敗", e)
                status = "連線失敗：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /** 這句沒送成：從對話拿掉（它是最後一個，不影響前面的） */
    private fun dropUnanswered() = synchronized(lock) {
        val n = messages.length()
        if (n > 0 && messages.getJSONObject(n - 1).optString("role") == "user") messages.remove(n - 1)
    }

    private fun ask(heard: List<String>) {
        val now = SystemClock.elapsedRealtime()
        val time = SimpleDateFormat("M 月 d 日 EEEE HH:mm", Locale.TAIWAN).format(Date())
        val loc = location().trim()
        val user = buildString {
            append("時間：").append(time).append('\n')
            if (loc.isNotEmpty()) append("位置：").append(loc).append('\n')
            append("聽到：\n")
            heard.forEach { append("「").append(it).append("」\n") }
        }

        val body: JSONObject
        synchronized(lock) {
            // 安靜太久、或聊太久：重新開始（整段丟掉，不從中間刪）
            if (now - lastAt > IDLE_RESET_MS || messages.length() >= MAX_TURNS * 2) {
                while (messages.length() > 0) messages.remove(messages.length() - 1)
            }
            messages.put(JSONObject().put("role", "user").put("content", user))
            body = JSONObject()
                .put("model", MODEL)
                .put("max_tokens", 4000)
                .put("system", SYSTEM)
                .put("messages", JSONArray(messages.toString()))
                .put("output_config", JSONObject()
                    .put("effort", "low")
                    .put("format", JSONObject().put("type", "json_schema").put("schema", SCHEMA)))
                // 安全審查擋下時，自動改用其他模型回答
                .put("fallbacks", "default")
        }

        val t0 = SystemClock.elapsedRealtime()
        val conn = URL(URL_MESSAGES).openConnection() as HttpURLConnection
        val code: Int
        val text: String
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("x-api-key", sound.aiKey.trim())
            conn.setRequestProperty("anthropic-version", "2026-10-21")
            conn.setRequestProperty("anthropic-beta", "server-side-fallback-2026-07-01")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            code = conn.responseCode
            text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } finally {
            conn.disconnect()
        }
        lastMs = SystemClock.elapsedRealtime() - t0

        if (code !in 200..299) {
            dropUnanswered()
            val msg = try { JSONObject(text).optJSONObject("error")?.optString("message") } catch (e: Exception) { null }
            status = when (code) {
                401 -> "API 金鑰不對（HTTP 401）"
                429 -> "太頻繁或額度用完（HTTP 429）"
                else -> "HTTP $code${msg?.let { "：$it" } ?: ""}"
            }
            return
        }

        val res = JSONObject(text)
        val content = res.optJSONArray("content") ?: JSONArray()
        synchronized(lock) {
            // 回覆原封不動放回對話（含思考區塊），下一句才接得上
            messages.put(JSONObject().put("role", "assistant").put("content", content))
            lastAt = SystemClock.elapsedRealtime()
        }

        when (res.optString("stop_reason")) {
            "refusal" -> { status = "AI 拒絕回答這句"; return }
            "max_tokens" -> { status = "回覆太長被截斷"; return }
        }
        val out = (0 until content.length()).map { content.getJSONObject(it) }
            .filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
        val answer = try { JSONObject(out) } catch (e: Exception) { null }
        if (answer == null) { status = "看不懂 AI 的回覆"; return }
        val say = answer.optString("text").trim()
        if (answer.optBoolean("reply") && say.isNotEmpty()) {
            status = "回覆：$say"
            speak(say)
        } else {
            status = "判斷不用回（${heard.last().take(20)}）"
        }
    }

    fun close() = net.shutdown()
}
