package com.example.vision

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 訂位：店員輸入「王先生 19:00 4 位」，客人到了（認出取了名字的熟客，或客人說「我有訂位，姓王」）就歡迎、推播帶位；
 * 過了時間 15 分鐘還沒到就推播提醒。只存在這支手機（SharedPreferences shop_reservations），過了那天就刪掉。
 * 和網頁版 web/js/reservations.js 相同。
 */
class ShopReservations(context: Context) {
    companion object {
        /** 前後多久算「這個訂位」：早到 60 分鐘、晚到 60 分鐘 */
        const val EARLY_MS = 60 * 60_000L
        const val LATE_MS = 60 * 60_000L
        /** 過了幾分鐘沒到就提醒 */
        const val NO_SHOW_MS = 15 * 60_000L
        private val SUFFIX = Regex("(先生|小姐|太太|女士|老師|同學|醫師|經理)$")

        /** 「王先生」→「王」；比對用 */
        fun core(name: String) = name.trim().replace(SUFFIX, "").replace(" ", "").lowercase()

        /** 兩個名字是不是同一位（「王」和「王先生」、「王小明」和「小明」） */
        fun same(a: String, b: String): Boolean {
            val x = core(a); val y = core(b)
            if (x.isEmpty() || y.isEmpty()) return false
            return x == y || (x.length >= 2 && y.contains(x)) || (y.length >= 2 && x.contains(y))
        }
    }

    class Reservation(
        val id: Int,
        val name: String,
        /** 那天（yyyy-MM-dd） */
        val day: String,
        /** 「19:00」 */
        val time: String,
        val size: Int,
        val note: String = "",
        /** 0 還沒到、1 到了 */
        var arrived: Boolean = false,
        var noShowSent: Boolean = false,
    ) {
        /** 預定的時間（毫秒） */
        val at: Long get() {
            val (h, m) = time.split(":").map { it.toIntOrNull() ?: 0 }
            val p = day.split("-").map { it.toInt() }
            return java.util.Calendar.getInstance().apply { clear(); set(p[0], p[1] - 1, p[2], h, m) }.timeInMillis
        }
        /** 「王先生 19:00 4 位」 */
        val label: String get() = "$name $time ${size} 位" + if (note.isNotEmpty()) "（$note）" else ""
    }

    private val prefs = context.getSharedPreferences("shop_reservations", Context.MODE_PRIVATE)
    private val list = ArrayList<Reservation>()
    private var nextId = 1

    init { load() }

    @Synchronized fun all(): List<Reservation> = list.sortedWith(compareBy({ it.day }, { it.time }))
    @Synchronized fun isEmpty() = list.none { !it.arrived }

    /** 今天的（排好） */
    @Synchronized fun today(now: Long = System.currentTimeMillis()): List<Reservation> = all().filter { it.day == Customers.day(now) }

    @Synchronized fun add(name: String, day: String, time: String, size: Int, note: String): Reservation {
        val r = Reservation(nextId++, name.trim().take(12), day, time, size.coerceIn(1, 99), note.trim().take(40))
        list += r
        save()
        return r
    }

    @Synchronized fun remove(id: Int) { list.removeAll { it.id == id }; save() }
    @Synchronized fun setArrived(id: Int, on: Boolean) { list.find { it.id == id }?.arrived = on; save() }

    /** 現在前後的、還沒到的訂位裡，名字對得上的 */
    @Synchronized fun match(name: String, now: Long = System.currentTimeMillis()): Reservation? =
        list.filter { !it.arrived && now in (it.at - EARLY_MS)..(it.at + LATE_MS) && same(it.name, name) }.minByOrNull { Math.abs(it.at - now) }

    /** 客人說的一句話裡有沒有訂位的名字 */
    @Synchronized fun matchText(text: String, now: Long = System.currentTimeMillis()): Reservation? {
        val t = text.replace(" ", "").lowercase()
        return list.filter { !it.arrived && now in (it.at - EARLY_MS)..(it.at + LATE_MS) && core(it.name).let { c -> c.isNotEmpty() && t.contains(c) } }
            .minByOrNull { Math.abs(it.at - now) }
    }

    /** 現在前後只有一筆還沒到的訂位：回傳它（客人只說「我有訂位」時用） */
    @Synchronized fun onlyOne(now: Long = System.currentTimeMillis()): Reservation? =
        list.filter { !it.arrived && now in (it.at - EARLY_MS)..(it.at + LATE_MS) }.singleOrNull()

    /** 過了時間還沒到、還沒提醒過的（回傳後記成提醒過了） */
    @Synchronized fun dueNoShows(now: Long = System.currentTimeMillis()): List<Reservation> {
        val out = list.filter { !it.arrived && !it.noShowSent && now - it.at > NO_SHOW_MS && now - it.at < 12 * 3600_000L }
        if (out.isNotEmpty()) { out.forEach { it.noShowSent = true }; save() }
        return out
    }

    /** 給 AI 看：今天的訂位 */
    fun contextText(now: Long = System.currentTimeMillis()): String {
        val t = today(now)
        if (t.isEmpty()) return ""
        return "今天的訂位：" + t.joinToString("；") { it.label + if (it.arrived) "（已到）" else "" }
    }

    @Synchronized private fun save() {
        // 過了的日子刪掉
        val today = Customers.day(System.currentTimeMillis())
        list.removeAll { it.day < today }
        val a = JSONArray()
        for (r in list) a.put(JSONObject().put("id", r.id).put("name", r.name).put("day", r.day).put("time", r.time).put("size", r.size)
            .put("note", r.note).put("arrived", r.arrived).put("ns", r.noShowSent))
        prefs.edit().putString("list", a.toString()).putInt("next", nextId).apply()
    }

    private fun load() {
        try {
            nextId = prefs.getInt("next", 1)
            val a = JSONArray(prefs.getString("list", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                list += Reservation(o.getInt("id"), o.getString("name"), o.getString("day"), o.getString("time"), o.optInt("size", 1),
                    o.optString("note"), o.optBoolean("arrived"), o.optBoolean("ns"))
            }
        } catch (_: Exception) { }
    }
}
