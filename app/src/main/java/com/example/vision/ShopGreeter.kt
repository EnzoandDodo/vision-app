package com.example.vision

/**
 * 商店模式：客人來的時候說「歡迎光臨」，離開的時候說「謝謝光臨」。
 *
 * 不靠追蹤 ID（人被擋住一下 ID 就會換，會一直重複歡迎），而是看「畫面上有幾個客人」：
 * - 客人 = 畫面上的人，但臉被認出是登記家人（店員）的不算
 * - 人數比之前多、而且維持 [ARRIVE_MS] → 歡迎光臨；比之前少、而且維持 [LEAVE_MS] → 謝謝光臨
 * - 同一句至少隔 [REPEAT_MS] 才再說（一群人陸續進來只說一次）
 * 和網頁版 web/js/shop.js 相同規則。
 */
class ShopGreeter(private val say: (String) -> Unit) {
    companion object {
        const val ARRIVE_MS = 1_000L
        const val LEAVE_MS = 3_000L
        const val REPEAT_MS = 5_000L
        const val WELCOME = "歡迎光臨"
        const val THANKS = "謝謝光臨"
    }

    private var stable = 0
    private var changeSince = 0L
    private var lastWelcome = -REPEAT_MS
    private var lastThanks = -REPEAT_MS

    fun reset() { stable = 0; changeSince = 0L }

    /** 每一幀呼叫：objects 是追蹤中的物體，faces 是人臉（座標都是 0..1） */
    fun update(now: Long, objects: List<TrackedObject>, faces: List<FaceLabel>) {
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }
        val count = objects.count { o ->
            o.cls == Labels.PERSON && family.none { f ->
                val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
                cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom
            }
        }
        update(now, count)
    }

    fun update(now: Long, count: Int) {
        if (count == stable) { changeSince = 0L; return }
        if (changeSince == 0L) changeSince = now
        val held = now - changeSince
        if (count > stable && held >= ARRIVE_MS) {
            stable = count; changeSince = 0L
            if (now - lastWelcome >= REPEAT_MS) { lastWelcome = now; say(WELCOME) }
        } else if (count < stable && held >= LEAVE_MS) {
            stable = count; changeSince = 0L
            if (now - lastThanks >= REPEAT_MS) { lastThanks = now; say(THANKS) }
        }
    }
}
