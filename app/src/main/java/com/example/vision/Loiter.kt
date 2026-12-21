package com.example.vision

/**
 * 商店模式徘徊提醒：同一個位置（畫面上距離 < [NEAR]）一直有人、超過設定的時間 → 提醒。
 * 不靠追蹤 ID（被擋住一下 ID 就會換），看「位置」：中間沒看到超過 [GAP_MS] 就重新算。
 * 提醒後人還在，每 [REPEAT_MS] 再提醒一次。和網頁版 web/js/shop.js 的 Loiter 相同規則。
 */
class Loiter {
    companion object {
        const val NEAR = 0.12f
        const val GAP_MS = 10_000L
        const val REPEAT_MS = 10 * 60_000L
    }

    private class Spot(var x: Float, var y: Float, val since: Long, var last: Long, var alertedAt: Long = 0L)
    private val spots = ArrayList<Spot>()

    fun reset() = spots.clear()

    /** 每一幀：points = 不是店員的人（框中心）；回傳這一幀要提醒的「待了幾毫秒」（沒有就 null） */
    fun frame(now: Long, points: List<Pair<Float, Float>>, limitMs: Long): Long? {
        for ((x, y) in points) {
            val s = spots.minByOrNull { Math.hypot((it.x - x).toDouble(), (it.y - y).toDouble()) }
                ?.takeIf { Math.hypot((it.x - x).toDouble(), (it.y - y).toDouble()) < NEAR }
            if (s != null) { s.x = s.x * 0.9f + x * 0.1f; s.y = s.y * 0.9f + y * 0.1f; s.last = now }
            else spots.add(Spot(x, y, now, now))
        }
        spots.removeAll { now - it.last > GAP_MS }
        if (spots.size > 30) spots.subList(0, spots.size - 30).clear()
        for (s in spots) {
            if (now - s.last > 1_000L || now - s.since < limitMs) continue
            if (s.alertedAt == 0L || now - s.alertedAt >= REPEAT_MS) { s.alertedAt = now; return now - s.since }
        }
        return null
    }
}
