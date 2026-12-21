package com.example.vision

import android.content.Context

/**
 * 商店模式排隊叫號：客人說「我要候位」拿號碼，店員說「叫下一號」（或按按鈕、比手勢）叫號。
 * 每天從 1 號開始；存在手機（App 重開號碼還在）。和網頁版 web/js/shop.js 的 ShopQueue 相同規則。
 */
class ShopQueue(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("shop_queue", Context.MODE_PRIVATE)

    /** 最後發出的號碼 */
    var last = 0; private set
    /** 現在叫到的號碼（0 = 還沒叫） */
    var called = 0; private set
    /** 號碼 → 客人說的語言（外國客人叫號時多說一次他的語言） */
    private val langs = HashMap<Int, String>()
    private var day = ""

    init {
        day = prefs.getString("day", "") ?: ""
        last = prefs.getInt("last", 0); called = prefs.getInt("called", 0)
        prefs.getString("langs", "")?.split(',')?.forEach { p ->
            val (n, l) = p.split(':').takeIf { it.size == 2 } ?: return@forEach
            n.toIntOrNull()?.let { langs[it] = l }
        }
        rollover()
    }

    /** 還在等的人數 */
    val waiting: Int @Synchronized get() { rollover(); return (last - called).coerceAtLeast(0) }

    /** 拿號碼：回傳 (號碼, 前面還有幾位) */
    @Synchronized fun take(lang: String): Pair<Int, Int> {
        rollover()
        val ahead = (last - called).coerceAtLeast(0)
        last++
        if (lang != "zh") langs[last] = lang
        save()
        return last to ahead
    }

    /** 叫下一號：回傳叫到的號碼（沒人在等回傳 null） */
    @Synchronized fun next(): Int? {
        rollover()
        if (called >= last) return null
        called++
        langs.keys.removeAll { it < called }
        save()
        return called
    }

    @Synchronized fun langOf(n: Int): String = langs[n] ?: "zh"

    @Synchronized fun reset() { last = 0; called = 0; langs.clear(); save() }

    private fun rollover() {
        val today = Customers.day(System.currentTimeMillis())
        if (day != today) { day = today; last = 0; called = 0; langs.clear(); save() }
    }

    private fun save() {
        prefs.edit().putString("day", day).putInt("last", last).putInt("called", called)
            .putString("langs", langs.entries.joinToString(",") { "${it.key}:${it.value}" }).apply()
    }
}
