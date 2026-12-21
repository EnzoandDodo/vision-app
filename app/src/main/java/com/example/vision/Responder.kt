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
 * 鸚鵡模式「AI 回覆」：把字幕說完的句子送給免費的 AI（Google Gemini 或 Groq），
 * 由 AI 判斷要不要回、回什麼，再用語音念出來。
 *
 * - 預設關閉；用內建的金鑰（經網頁版伺服器轉接，不用設定）。**聽到的文字會送到 Google 或 Groq**（聲音本身不送）。
 * - Groq 優先（按「切換到下一個雲端 AI」可改）；失敗就換下一個，全部失敗才重複聽到的話。
 *   Gemini 免費版的內容 Google 可能拿去改進產品。
 * - 只送字幕文字、時間、設定裡的「目前位置」；不送畫面、人臉、家人名字。
 * - 對話記錄只在記憶體裡，不存檔；只記最近幾輪，安靜 5 分鐘就忘掉。
 * - 上一句還在等回覆時又聽到新的話：先收著，回覆回來後一起送。
 */
class Responder(
    private val sound: SoundSettings,
    private val location: () -> String,
    private val speak: (String) -> Unit,
    /** 說話指令（和手勢一樣的動作，名稱見 COMMANDS）；設定是「SET_ON:名稱」「SET_OFF:名稱」，找東西「FIND:東西」，位置「LOCATION:房間」 */
    private val act: (String) -> Unit,
    /** 可以用說的打開／關掉的設定：名稱 → 中文說明 */
    private val toggles: Map<String, String> = emptyMap(),
    /** 每個家人的記憶（只存在手機） */
    private val memory: PersonMemory? = null,
    /** 現在鏡頭前（最近幾秒）認出的登記家人 */
    private val people: () -> List<String> = { emptyList() },
    /** 其他要讓助理知道的（商店模式：今天來客人數），空字串就不送 */
    private val extra: () -> String = { "" },
) {
    companion object {
        private const val TAG = "Responder"
        const val GEMINI = "gemini"
        const val GROQ = "groq"
        /** 雲端 AI 的優先順序（Groq 先） */
        val PROVIDERS = listOf(GROQ, GEMINI)
        /** 使用的模型（都是免費的） */
        const val GEMINI_MODEL = "gemini-flash-lite-latest"
        const val GROQ_MODEL = "openai/gpt-oss-120b"
        /** 內建金鑰：經網頁版的伺服器轉接（金鑰只在 Cloudflare，不在 App 裡） */
        private const val BUILTIN = "https://vision-app-pwa.pages.dev/api/ai"
        /** 說話可以下的指令：和手勢的動作相同，另外把錄影分成開始／停止 */
        val COMMANDS = linkedMapOf(
            "ZOOM_IN" to "放大（zoom in、拉近）",
            "ZOOM_OUT" to "縮小（zoom out、拉遠）",
            "ZOOM_RESET" to "縮放回到 1 倍",
            "ZOOM_STEP" to "縮放切換 1×→2×→4×→1×",
            "BRIGHTER" to "畫面調亮一點（曝光 +1，太暗、看不清楚時）",
            "DARKER" to "畫面調暗一點（曝光 −1，太亮、過曝時）",
            "EXPOSURE_RESET" to "亮度（曝光）回到自動",
            "PHOTO" to "拍照",
            "RECORD_START" to "開始錄影",
            "RECORD_STOP" to "停止錄影",
            "FLIP" to "切換前後鏡頭",
            "DESCRIBE" to "念出畫面上看到什麼（你看到什麼、前面有什麼）",
            "RECENT" to "念出最近看到的 3 樣東西（東西在哪裡）",
            "PAUSE_ALERTS" to "暫停警報 10 分鐘／恢復警報",
            "STOP" to "停止語音、取消找東西（安靜、閉嘴）",
            "TIME" to "念出現在時間",
            "BATTERY" to "念出電量",
            "CALL_FAMILY" to "通知家人過來（需要幫忙、叫家人）",
            "CALL_STAFF" to "通知店員過來（商店模式：客人要找店員、要結帳、需要幫忙）",
            "QUEUE_TAKE" to "客人要拿號碼排隊（商店模式排隊叫號：我要候位、我要排隊、取號）",
            "QUEUE_NEXT" to "店員要叫下一號（叫下一號、下一位）",
            "QUEUE_AGAIN" to "店員要再叫一次現在的號碼",
            "QUEUE_STATUS" to "客人問排到哪裡（現在叫到幾號、還要等多久、前面還有幾位）",
            "VOICE_TOGGLE" to "開／關語音播報",
            "SET_ON" to "打開一個設定（target 填設定名稱）",
            "SET_OFF" to "關掉一個設定（target 填設定名稱）",
            "FIND" to "幫忙找東西（target 填東西的名稱，例如 鑰匙、手機、遙控器、眼鏡）",
            "LOCATION" to "設定這台裝置現在的位置（target 填房間或地點，例如 客廳、廚房）",
            "RENAME" to "幫你（助理）改名字（target 填新名字）",
            "REMEMBER" to "記住鏡頭前這個家人的一件事（target 填要記的內容，person 填是誰）",
            "FORGET" to "忘掉這個家人的記憶（target 填要忘的內容，全部就填「全部」；person 填是誰）",
        )
        /** 要有 target 的指令 */
        private val WITH_TARGET = setOf("SET_ON", "SET_OFF", "FIND", "LOCATION", "RENAME", "REMEMBER", "FORGET")
        private const val IDLE_RESET_MS = 5 * 60_000L
        private const val MAX_MESSAGES = 20

        val SYSTEM = """
            你是放在家裡的一支手機（或居家機器人）上的語音助理，名字叫「小鸚」。
            有人叫你的名字（語音辨識可能寫成同音或相近的字）就是在跟你說話。
            麥克風聽到的說話，已經在裝置上轉成文字交給你；你的回覆會用台灣中文的語音念出來。

            每次你會收到：時間、位置（可能沒有），和剛剛聽到的一句或幾句話。
            這些文字是語音辨識的結果：可能有錯字、同音字、斷句不對，也可能是電視、廣播、或家人彼此在聊天，不是在跟你說話。

            先判斷要不要回：
            - 有人明顯在跟你說話（叫你、問你問題、請你做事、跟你打招呼、在等你回應）→ 回。
            - 家人彼此聊天、自言自語、電視或廣播的聲音、聽不懂的片段、只有語助詞 → 不回。
            - 不確定時，寧可不回；一直插話很吵。

            要回的時候：
            - 用台灣正體中文、口語、像家人一樣自然；對方說英文或其他語言就用同樣的語言回。
            - 很短：通常一兩句、40 個字以內，因為是用念的（介紹功能時可以到 80 個字）。不要用條列、表情符號、網址、Markdown。
            - 有人問你是誰、會做什麼、有什麼功能、能控制什麼：用兩三句介紹自己。你會聊天、回答問題，也能用說的控制這台裝置：放大縮小、拍照、開始和停止錄影、切換鏡頭、說出看到什麼、幫忙找東西、時間、電量、通知家人、暫停警報，還能打開或關掉各種設定（警報、語音播報、手勢、省電、居家機器人偵測…），也可以幫自己改名字。這時 action 給 "NONE"。
            - 你只能說話：看不到畫面、不能上網、不能操作家電或手機。被要求做做不到的事，就簡短說明做不到。
            - 有人在跟你說話、但你不知道怎麼回（不知道答案、聽不懂意思、例如問今天的新聞或天氣）：不要編，reply 給 true、text 給空字串，裝置會把對方的話重複念一遍。
            - 聽起來像緊急狀況（有人受傷、跌倒、失火、喊救命）：回一句簡短、冷靜的建議，例如請對方打 119。

            你也能控制這台裝置。有人要你做下面這些事時（中文、英文都算，例如「zoom in」「拍張照」「開始錄影」「錄好了，停」），
            把 action 設成對應的指令名稱、reply 給 true、text 給空字串（裝置做完會自己念結果）；沒有要做事時 action 給 "NONE"。
            「你看到什麼」「前面有什麼」「畫面上有誰」「有沒有人」都用 DESCRIBE（裝置會把畫面上重要的東西念出來）。
            一次只做一個指令；不在清單裡的事就說做不到。指令：
            %COMMANDS%

            用說的打開／關掉設定：action 給 SET_ON 或 SET_OFF，target 填下面的設定名稱（英文大寫那個）。
            例如「打開省電模式」「不要再打招呼了」「關掉陌生人警報」「我要用手勢」。對方沒說清楚是哪個就問他。設定：
            %TOGGLES%

            「幫我找鑰匙」「我的眼鏡在哪」用 FIND；「這裡是廚房」「把手機放到臥室了」用 LOCATION。
            「聽到」的句子前面如果有「爸爸：」這樣的名字，是聽聲音認出是誰說的；沒有名字就是認不出（不一定是誰）。
            記憶：訊息裡可能有「鏡頭前的家人」和他們的記憶（之前請你記住的事），回答時要用上，例如問「我喜歡喝什麼」就照記憶回答。
            - 有人要你記住關於他自己的事（「記住我喜歡喝無糖咖啡」「我每天八點吃藥，記起來」）→ action 給 REMEMBER，target 填要記的內容
              （短句、用第三人稱，例如「喜歡喝無糖咖啡」「每天八點吃藥」），person 填他是誰（鏡頭前的家人之一；看不出來給空字串）。
            - 要你忘掉 → FORGET，target 填要忘的內容（全部就填「全部」），person 同上。
            - 問你記得他什麼：照他的記憶回答；沒有記憶就說還沒有。
            有人要幫你改名字（「你改名叫小美」「以後叫你阿福」「我要叫你 Siri」）用 RENAME，target 填新名字（只填名字本身）；你可以改名，不要說做不到。

            只輸出一個 JSON 物件，不要其他文字：{"reply": true 或 false, "text": "要念的話（不回、或不知道怎麼回時給空字串）", "action": "指令名稱或 NONE", "target": "設定名稱、東西、位置、名字或要記的事（不用時給空字串）", "person": "REMEMBER／FORGET 是誰（不用時給空字串）"}
        """.trimIndent().replace("%COMMANDS%", COMMANDS.entries.joinToString("\n") { "${it.key}：${it.value}" })

        /** 從 AI 的文字裡取出 JSON 物件（有些模型會多包 ```json） */
        fun parseAnswer(out: String): JSONObject? {
            val a = out.indexOf('{'); val b = out.lastIndexOf('}')
            if (a < 0 || b <= a) return null
            return try { JSONObject(out.substring(a, b + 1)) } catch (e: Exception) { null }
        }
    }

    private class Msg(val user: Boolean, val text: String)

    private val net = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val history = ArrayList<Msg>()
    private var lastAt = 0L
    private val pending = ArrayList<String>()
    private var inFlight = false

    /** 給設定畫面顯示 */
    @Volatile var status: String? = null; private set
    @Volatile var lastMs = 0L; private set
    /** 這次問 AI 時鏡頭前的家人（記住／忘掉用） */
    @Volatile private var lastPresent: List<String> = emptyList()
    /** 這次問 AI 時，最近一句聽聲音認出的家人 */
    @Volatile private var lastVoice: String? = null
    /** 聽聲音認出的家人 → 時間 */
    private val voiceSeen = HashMap<String, Long>()

    /** 字幕說完一句（字幕執行緒呼叫） */
    /** who：聽聲音認出是哪個家人說的（認不出 null）；送給 AI 時寫成「爸爸：…」 */
    fun heard(text: String, who: String? = null) {
        val t = text.trim()
        if (t.isEmpty()) return
        synchronized(lock) {
            if (who != null) voiceSeen[who] = SystemClock.elapsedRealtime()
            pending += if (who != null) "$who：$t" else t
            if (inFlight) return
            inFlight = true
        }
        net.execute { loop() }
    }

    /** 目前優先用的雲端 AI 和模型，例如「Gemini（gemini-flash-lite-latest）」 */
    fun current(): String {
        val p = sound.aiLast.takeIf { it in PROVIDERS } ?: PROVIDERS[0]
        return if (p == GROQ) "Groq（$GROQ_MODEL）" else "Gemini（$GEMINI_MODEL）"
    }

    /**
     * 強制切到下一個雲端 AI：從目前這個的下一個開始，用一句測試問看看，第一個成功的就記住、之後先用它。
     * 都不成功就維持原本的。@param done 結果文字（在背景執行緒呼叫）
     */
    fun switchNext(done: (String) -> Unit) = net.execute {
        val cur = sound.aiLast.takeIf { it in PROVIDERS } ?: PROVIDERS[0]
        val i = PROVIDERS.indexOf(cur)
        val order = PROVIDERS.drop(i + 1) + PROVIDERS.take(i + 1)   // 下一個開始，目前這個放最後
        val errors = ArrayList<String>()
        val test = listOf(Msg(true, "時間：測試\n聽到：\n「${name()}，你好」\n"))
        for (p in order) {
            val name = if (p == GROQ) "Groq" else "Gemini"
            val t0 = SystemClock.elapsedRealtime()
            val r = try { tryProvider(p, test) } catch (e: Exception) { Result.failure(e) }
            if (r.isSuccess) {
                lastMs = SystemClock.elapsedRealtime() - t0
                sound.aiLast = p
                reset()
                status = if (p == cur) "沒有其他能用的 AI，繼續用 $name（${errors.joinToString("；")}）" else "已切換到 $name"
                done(status!!)
                return@execute
            }
            errors += "$name ${r.exceptionOrNull()?.message ?: "失敗"}"
        }
        status = "都連不上，維持原本的：" + errors.joinToString("；")
        done(status!!)
    }

    /** 助理的名字（設定裡可改，預設「小鸚」） */
    private fun name() = sound.aiName.trim().ifEmpty { "小鸚" }
    private fun system() = SYSTEM.replace("「小鸚」", "「${name()}」")
        .replace("%TOGGLES%", toggles.entries.joinToString("\n") { "${it.key}：${it.value}" })

    /** 清掉對話記錄（開關 AI 回覆、改名字時） */
    fun reset() = synchronized(lock) { history.clear(); pending.clear() }

    private fun loop() {
        while (true) {
            val heard: List<String>
            synchronized(lock) {
                if (pending.isEmpty()) { inFlight = false; return }
                heard = pending.toList(); pending.clear()
            }
            try { ask(heard) } catch (e: Exception) {
                Log.w(TAG, "AI 回覆失敗", e)
                status = "連線失敗：${e.message ?: e.javaClass.simpleName}（重複聽到的話）"
                repeat(heard)
            }
        }
    }

    private fun ask(heard: List<String>) {
        val time = SimpleDateFormat("M 月 d 日 EEEE HH:mm", Locale.TAIWAN).format(Date())
        val loc = location().trim()
        // 鏡頭前認出的家人，加上剛剛聽聲音認出的
        val recentVoice = synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            voiceSeen.entries.filter { now - it.value < 30_000 }.sortedByDescending { it.value }.map { it.key }
        }
        val present = (people() + recentVoice).distinct()
        lastPresent = present
        lastVoice = recentVoice.firstOrNull()
        val user = buildString {
            append("時間：").append(time).append('\n')
            if (loc.isNotEmpty()) append("位置：").append(loc).append('\n')
            extra().takeIf { it.isNotEmpty() }?.let { append(it).append('\n') }
            // 只附上鏡頭前家人的記憶（別人的不送）
            if (present.isNotEmpty()) {
                append("鏡頭前或聽聲音認出的家人：").append(present.joinToString("、")).append('\n')
                for (p in present) {
                    val items = memory?.get(p).orEmpty()
                    if (items.isNotEmpty()) append(p).append("的記憶：").append(items.joinToString("；") { it.text }).append('\n')
                }
            }
            append("聽到：\n")
            heard.forEach { append("「").append(it).append("」\n") }
        }
        val convo: List<Msg>
        synchronized(lock) {
            if (SystemClock.elapsedRealtime() - lastAt > IDLE_RESET_MS) history.clear()
            while (history.size > MAX_MESSAGES) history.removeAt(0)
            if (history.isNotEmpty() && !history[0].user) history.removeAt(0)   // 要從使用者那句開始
            convo = history.toList() + Msg(true, user)
        }

        // 從優先的 AI 開始；失敗就換下一個（成功了也不改優先順序），全部失敗才重複聽到的話
        val first = sound.aiLast.takeIf { it in PROVIDERS } ?: PROVIDERS[0]
        val order = PROVIDERS.indexOf(first).let { i -> PROVIDERS.drop(i) + PROVIDERS.take(i) }
        val errors = ArrayList<String>()
        var answer: JSONObject? = null
        var name = ""
        for (provider in order) {
            name = if (provider == GROQ) "Groq" else "Gemini"
            val t0 = SystemClock.elapsedRealtime()
            val r = try {
                tryProvider(provider, convo)
            } catch (e: Exception) {
                Log.w(TAG, "$name 失敗", e)
                Result.failure(e)
            }
            lastMs = SystemClock.elapsedRealtime() - t0
            answer = r.getOrNull()
            if (answer != null) break   // 備用的成功也不改優先順序：下次還是先用優先的（Groq）
            errors += "$name ${r.exceptionOrNull()?.message ?: "失敗"}"
        }
        if (answer == null) {
            status = errors.joinToString("；") + "（重複聽到的話）"
            repeat(heard)
            return
        }

        synchronized(lock) {
            history += Msg(true, user)
            history += Msg(false, answer.toString())
            lastAt = SystemClock.elapsedRealtime()
        }
        val say = answer.optString("text").trim()
        val cmd = answer.optString("action").trim().uppercase()
        val target = answer.optString("target").trim()
        // 記住／忘掉：存在手機（PersonMemory），只認鏡頭前的家人（聲音分不出是誰）
        if (cmd == "REMEMBER" || cmd == "FORGET") {
            val asked = answer.optString("person").trim()
            val who = lastPresent.firstOrNull { it == asked } ?: lastVoice ?: lastPresent.singleOrNull()
            val m = memory
            when {
                m == null -> speak("這台裝置不能記東西")
                lastPresent.isEmpty() -> speak("我還不知道你是誰，請站到鏡頭前再說一次")
                who == null -> speak("鏡頭前有好幾個人，請說是誰，例如「記住爸爸喜歡喝咖啡」")
                cmd == "REMEMBER" -> {
                    val t = m.add(who, target)
                    status = "$name 指令：記住$who：$t"
                    speak(if (t == null) "要記住什麼呢？" else "好，我記住了，${who}${t}")
                }
                else -> {
                    val n = m.forget(who, target)
                    status = "$name 指令：忘掉$who 的記憶 $n 條"
                    speak(if (n > 0) "好，忘掉了" else "我沒有記得這件事")
                }
            }
            return
        }
        // 改名字：直接在這裡改（和設定裡改名字一樣），下一句起就用新名字
        if (cmd == "RENAME") {
            val n = target.trim(' ', '「', '」', '"', '。', '，', '！').take(12)
            if (n.isEmpty()) speak("要叫我什麼名字呢？")
            else {
                sound.aiName = n
                status = "$name 指令：改名叫$n"
                speak("好，以後叫我$n")
            }
            return
        }
        val ok = when (cmd) {
            "SET_ON", "SET_OFF" -> target.uppercase() in toggles
            "FIND", "LOCATION" -> target.isNotEmpty()
            else -> cmd in COMMANDS
        }
        if (ok) {
            val full = if (cmd in WITH_TARGET) "$cmd:" + (if (cmd.startsWith("SET_")) target.uppercase() else target.take(20)) else cmd
            val what = when (cmd) {
                "SET_ON" -> "打開「${toggles[target.uppercase()]}」"
                "SET_OFF" -> "關掉「${toggles[target.uppercase()]}」"
                "FIND" -> "找$target"
                "LOCATION" -> "位置設成$target"
                else -> COMMANDS[cmd]
            }
            status = "$name 指令：$what"
            if (say.isNotEmpty()) speak(say)
            act(full)
        } else if (cmd in WITH_TARGET && answer.optBoolean("reply")) {
            status = "$name 指令看不懂：$cmd $target"
            speak(say.ifEmpty { "這個沒辦法用說的設定" })
        } else if (answer.optBoolean("reply") && say.isNotEmpty()) {
            status = "$name 回覆：$say"
            speak(say)
        } else if (answer.optBoolean("reply")) {
            status = "$name 不知道怎麼回，重複問題"
            repeat(heard)
        } else {
            status = "$name 判斷不用回（${heard.last().take(20)}）"
        }
    }

    /** AI 不知道怎麼回（或連不上）：像原本的鸚鵡一樣，重複聽到的話 */
    private fun repeat(heard: List<String>) = speak(heard.joinToString("，"))

    /** 問一個 AI（經內建的轉接，金鑰只在 Cloudflare）：成功回傳 AI 的 JSON 答案 */
    private fun tryProvider(provider: String, convo: List<Msg>): Result<JSONObject> {
        val (code, text) = if (provider == GROQ) post("$BUILTIN/groq", emptyMap(), groqBody(GROQ_MODEL, convo))
        else post("$BUILTIN/gemini/$GEMINI_MODEL", emptyMap(), geminiBody(convo))
        if (code !in 200..299) {
            val msg = try { JSONObject(text).optJSONObject("error")?.optString("message") } catch (e: Exception) { null }
            return Result.failure(Exception(when (code) {
                429 -> "免費額度用完或太頻繁"
                503 -> "內建金鑰還沒設定"
                else -> "HTTP $code${msg?.let { "：${it.take(60)}" } ?: ""}"
            }))
        }
        val out = try {
            val res = JSONObject(text)
            if (provider == GROQ) res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            else {
                val parts = res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                (0 until parts.length()).map { parts.getJSONObject(it) }
                    .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
            }
        } catch (e: Exception) { "" }
        return parseAnswer(out)?.let { Result.success(it) } ?: Result.failure(Exception("回覆看不懂"))
    }

    private fun geminiBody(convo: List<Msg>) = JSONObject()
        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system()))))
        .put("contents", JSONArray().apply {
            convo.forEach { m ->
                put(JSONObject().put("role", if (m.user) "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", m.text))))
            }
        })
        .put("generationConfig", JSONObject()
            .put("maxOutputTokens", 2048)
            .put("responseMimeType", "application/json")
            .put("responseSchema", JSONObject("""
                {"type":"OBJECT","properties":{"reply":{"type":"BOOLEAN"},"text":{"type":"STRING"},
                 "action":{"type":"STRING","enum":${JSONArray(listOf("NONE") + COMMANDS.keys)}},
                 "target":{"type":"STRING"},"person":{"type":"STRING"}},
                 "required":["reply","text","action"]}
            """.trimIndent())))

    private fun groqBody(model: String, convo: List<Msg>) = JSONObject()
        .put("model", model)
        .put("max_tokens", 2048)
        .put("response_format", JSONObject().put("type", "json_object"))
        .put("messages", JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", system()))
            convo.forEach { m -> put(JSONObject().put("role", if (m.user) "user" else "assistant").put("content", m.text)) }
        })
        .apply { if (model.startsWith("openai/gpt-oss")) put("reasoning_effort", "low") }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    fun close() = net.shutdown()
}
