package com.example.vision

/**
 * 商店模式：客人來的時候「早安，先生您好，歡迎光臨」，離開的時候「謝謝光臨」，待久了主動問「需要幫忙嗎」。
 *
 * 不靠追蹤 ID（人被擋住一下 ID 就會換，會一直重複歡迎），而是看「畫面上有幾個客人」：
 * - 客人 = 畫面上的人，但臉被認出是登記家人（店員）的不算
 * - 人數比之前多、而且維持 [ARRIVE_MS] → 歡迎（多一個人：對最新出現的那個人說；多好幾個：「各位好」）
 * - 比之前少、而且維持 [LEAVE_MS] → 謝謝光臨；同一句至少隔 [REPEAT_MS] 才再說（一群人陸續進來只說一次）
 * - 有客人連續待了 [CARE_MS] → 主動關心一次（客人都走了才重新算）
 * 這裡只決定「什麼時候說哪一種」，要說的話（早安／午安／晚安、先生／小姐）由 VisionEngine 組。
 * 和網頁版 web/js/shop.js 相同規則。
 */
class ShopGreeter {
    companion object {
        const val ARRIVE_MS = 1_000L
        const val LEAVE_MS = 3_000L
        const val REPEAT_MS = 5_000L
        const val CARE_MS = 60_000L

        /** 「9:00」「21:30」「9」→ 一天的第幾分鐘（看不懂回傳 null） */
        fun parseHm(s: String): Int? {
            val m = Regex("""^\s*(\d{1,2})\s*(?:[:：.]\s*(\d{2}))?\s*$""").find(s) ?: return null
            val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].ifEmpty { "0" }.toInt()
            return if (h in 0..24 && mi in 0..59) (h * 60 + mi) % (24 * 60) else null
        }

        /** 營業中嗎（打烊時間比開店早＝營業到隔天，例如 18:00～02:00）；時間看不懂回傳 null */
        fun isOpen(open: String, close: String, minuteOfDay: Int): Boolean? {
            val o = parseHm(open) ?: return null
            val c = parseHm(close) ?: return null
            return when {
                o == c -> true
                o < c -> minuteOfDay in o until c
                else -> minuteOfDay >= o || minuteOfDay < c
            }
        }

        /** 客人要找店員的說法（沒開 AI 回覆時用） */
        /** 客人說有訂位 */
        val RESERVE_WORDS = Regex("訂位|有訂|預約|訂了位|(?i)\\b(reservation|reserved|booking|booked)\\b|予約|예약")
        val STAFF_WORDS = Regex("店員|服務生|服務人員|有人在嗎|結帳|買單|老闆在|(?i)\\b(staff|excuse me|check,? please|the bill|anyone here)\\b|すみません|店員さん|お会計|저기요|직원|계산")

        /** 拿號碼、叫下一號、問排到哪裡（沒開 AI 回覆時用） */
        val QUEUE_TAKE_WORDS = Regex("候位|排隊|抽號|取號|拿號碼|號碼牌|要號碼|(?i)\\b(take a number|waiting list|join the (queue|line)|get a number)\\b|整理券|番号札|順番待ち|번호표|대기")
        val QUEUE_NEXT_WORDS = Regex("叫下一[號位個]|下一號|下一位|(?i)\\bnext (number|customer|please)\\b")
        val QUEUE_AGAIN_WORDS = Regex("再叫一次|重叫|再叫一遍")
        val QUEUE_STATUS_WORDS = Regex("叫到幾號|現在幾號|排到幾號|還要等多久|前面還有幾|還有幾[個位]人?在等|(?i)\\b(how long|what number)\\b|何番|몇 번")

        /** 現在該說早安、午安還是晚安（5～10 點早安，11～17 點午安，其他晚安） */
        fun timeWord(hour: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)) = when (hour) {
            in 5..10 -> "早安"
            in 11..17 -> "午安"
            else -> "晚安"
        }
    }

    enum class Event { WELCOME, WELCOME_MANY, THANKS, CARE }

    private var stable = 0
    private var changeSince = 0L
    private var lastWelcome = -REPEAT_MS
    private var lastThanks = -REPEAT_MS
    private var visitStart = 0L
    private var cared = false

    /** 客人變多了幾位（來客統計用；重複歡迎被壓掉的也算） */
    var onArrive: ((Int) -> Unit)? = null

    /** 要歡迎、但先等一下看清楚臉（認熟客）：開始等的時間、對象的追蹤 ID */
    class Pending(val at: Long, val targetId: Int)
    var pending: Pending? = null

    /** 徘徊提醒（這個鏡頭的） */
    val loiter = Loiter()
    /** 客人忘了東西（這個鏡頭的） */
    val left = LeftBehind()

    /** 現在畫面上有幾個客人（穩定後的） */
    val count: Int get() = stable

    fun reset() { stable = 0; changeSince = 0L; visitStart = 0L; cared = false; pending = null }

    /** 每一幀呼叫（座標都是 0..1）。回傳這一幀要說的（沒有就 null）和對象（最新出現的客人） */
    fun update(now: Long, objects: List<TrackedObject>, faces: List<FaceLabel>): Pair<Event, TrackedObject?>? {
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }
        val customers = objects.filter { o ->
            o.cls == Labels.PERSON && family.none { f ->
                val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
                cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom
            }
        }
        return update(now, customers.size)?.let { it to customers.maxByOrNull { c -> c.id } }
    }

    fun update(now: Long, count: Int): Event? {
        if (count == stable) {
            changeSince = 0L
            if (stable > 0 && !cared && visitStart > 0 && now - visitStart >= CARE_MS) { cared = true; return Event.CARE }
            return null
        }
        if (changeSince == 0L) changeSince = now
        val held = now - changeSince
        if (count > stable && held >= ARRIVE_MS) {
            val more = count - stable
            onArrive?.invoke(more)
            if (stable == 0) { visitStart = now; cared = false }
            stable = count; changeSince = 0L
            if (now - lastWelcome < REPEAT_MS) return null
            lastWelcome = now
            return if (more >= 2) Event.WELCOME_MANY else Event.WELCOME
        }
        if (count < stable && held >= LEAVE_MS) {
            stable = count; changeSince = 0L
            if (count == 0) { visitStart = 0L; pending = null }
            if (now - lastThanks < REPEAT_MS) return null
            lastThanks = now
            return Event.THANKS
        }
        return null
    }
}
