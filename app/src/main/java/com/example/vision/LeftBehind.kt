package com.example.vision

/**
 * 商店模式「客人忘了東西」：客人都離開時，畫面上多了客人來之前沒有的隨身物品（手機、包包、雨傘、錢包…）就提醒。
 *
 * - 沒有客人時看到的隨身物品記成「本來就在」（店裡的商品、店員的東西），[BASE_KEEP_MS] 沒再看到才忘掉
 * - 客人都離開的那一刻：最近 [RECENT_MS] 看到、不在「本來就在」的位置（同一種、距離 < [NEAR]），
 *   而且沒有拿在人身上（不在任何人的框裡，剩下的人是店員）的隨身物品 → 忘了的東西
 * 只看名稱，自訂物品（錢包、鑰匙…）要在設定裡選了才偵測得到。和網頁版 web/js/shop.js 的 LeftBehind 相同規則。
 */
class LeftBehind {
    companion object {
        const val RECENT_MS = 2_000L
        const val BASE_KEEP_MS = 30 * 60_000L
        const val NEAR = 0.08f
        /** 算「隨身物品」的東西 */
        val BELONGINGS = setOf(
            "背包", "雨傘", "手提包", "行李箱", "筆電", "手機", "書",
            "鑰匙", "眼鏡", "太陽眼鏡", "錢包", "手錶", "耳機", "無線耳機", "行動電源", "帽子", "外套", "平板", "相機", "保溫瓶",
        )
    }

    private class Seen(val name: String, var x: Float, var y: Float, var at: Long)

    private val base = ArrayList<Seen>()
    private val recent = ArrayList<Seen>()

    fun reset() { base.clear(); recent.clear() }

    /** 每一幀：customers = 穩定的客人數（0 = 沒有客人）；items = (名稱, 中心 x, 中心 y)，已排除拿在人身上的 */
    fun frame(now: Long, customers: Int, items: List<Triple<String, Float, Float>>) {
        for ((n, x, y) in items) {
            add(recent, n, x, y, now)
            if (customers == 0) add(base, n, x, y, now)
        }
        recent.removeAll { now - it.at > RECENT_MS }
        base.removeAll { now - it.at > BASE_KEEP_MS }
        if (base.size > 200) base.subList(0, base.size - 200).clear()
    }

    /** 客人都離開了：忘了的東西（名稱，不重複）。呼叫一次後就當作「本來就在」，不會一直提醒 */
    fun left(now: Long): List<String> {
        val out = recent.filter { r -> now - r.at <= RECENT_MS && base.none { it.name == r.name && near(it, r.x, r.y) } }
        for (r in out) add(base, r.name, r.x, r.y, now)
        return out.map { it.name }.distinct()
    }

    private fun near(s: Seen, x: Float, y: Float) = Math.hypot((s.x - x).toDouble(), (s.y - y).toDouble()) < NEAR

    private fun add(list: ArrayList<Seen>, n: String, x: Float, y: Float, now: Long) {
        val s = list.firstOrNull { it.name == n && near(it, x, y) }
        if (s != null) { s.x = x; s.y = y; s.at = now } else list.add(Seen(n, x, y, now))
    }
}
