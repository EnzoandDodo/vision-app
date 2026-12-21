package com.example.vision

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 店員打卡：登記的家人（店員）每天第一次被認出＝上班，最後一次被認出＝下班。
 * 留 [KEEP_DAYS] 天，只存在這支手機（filesDir/staff_clock.json）。和網頁版 web/js/staffclock.js 相同規則。
 * 過了半夜還在的，算到隔天的新一筆（從 0 點開始）。
 */
class StaffClock(context: Context) {
    companion object {
        private const val TAG = "StaffClock"
        const val KEEP_DAYS = 100
        private const val SAVE_MS = 60_000L

        fun hm(t: Long): String = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date(t))
        /** 「8 小時 5 分」 */
        fun dur(ms: Long): String {
            val m = (ms / 60_000L).coerceAtLeast(0)
            return if (m >= 60) "${m / 60} 小時 ${m % 60} 分" else "$m 分"
        }
    }

    /** 一天一個人：第一次、最後一次看到 */
    class Shift(val first: Long, var last: Long) { val ms: Long get() = last - first }

    private val file = File(context.applicationContext.filesDir, "staff_clock.json")
    private val days = java.util.TreeMap<String, LinkedHashMap<String, Shift>>()
    private var dirtyAt = 0L
    private var savedAt = 0L

    init { load() }

    /** 認出一位店員（分析執行緒）；回傳 true＝今天第一次看到（上班） */
    @Synchronized fun see(name: String, now: Long = System.currentTimeMillis()): Boolean {
        val d = days.getOrPut(Customers.day(now)) { LinkedHashMap() }
        val s = d[name]
        dirtyAt = now
        if (now - savedAt > SAVE_MS) save(now)
        if (s != null) { s.last = now; return false }
        d[name] = Shift(now, now)
        save(now)
        return true
    }

    @Synchronized fun day(t: Long = System.currentTimeMillis()): Map<String, Shift> = days[Customers.day(t)]?.toMap() ?: emptyMap()

    /** 「小美 08:55～18:02（9 小時 7 分）；阿明 …」（沒人回傳空字串） */
    fun dayText(t: Long = System.currentTimeMillis()): String =
        day(t).entries.joinToString("；") { (n, s) -> "$n ${hm(s.first)}～${hm(s.last)}（${dur(s.ms)}）" }

    /** 某個月（yyyy-MM）每個人：上班幾天、總時數 */
    @Synchronized fun month(ym: String): Map<String, Pair<Int, Long>> {
        val out = LinkedHashMap<String, Pair<Int, Long>>()
        for ((k, d) in days) if (k.startsWith(ym)) for ((n, s) in d) {
            val (c, ms) = out[n] ?: (0 to 0L)
            out[n] = (c + 1) to (ms + s.ms)
        }
        return out
    }

    /** 某個月每天的紀錄（日期 → 那天每個人） */
    @Synchronized fun monthDays(ym: String): List<Pair<String, Map<String, Shift>>> =
        days.filterKeys { it.startsWith(ym) }.map { it.key to it.value.toMap() }

    fun monthText(ym: String): String {
        val m = month(ym)
        if (m.isEmpty()) return "$ym 沒有出勤紀錄"
        return "$ym 出勤：" + m.entries.joinToString("；") { (n, v) -> "$n ${v.first} 天、共 ${dur(v.second)}" }
    }

    /** 一段日期（含頭尾，yyyy-MM-dd）每個人上班幾天、總時數；沒人是 null */
    @Synchronized fun rangeText(from: String, to: String): String? {
        val out = LinkedHashMap<String, Pair<Int, Long>>()
        for ((k, d) in days.subMap(from, true, to, true)) for ((n, s) in d) {
            val (c, ms) = out[n] ?: (0 to 0L)
            out[n] = (c + 1) to (ms + s.ms)
        }
        if (out.isEmpty()) return null
        return "店員出勤：" + out.entries.joinToString("；") { (n, v) -> "$n ${v.first} 天、共 ${dur(v.second)}" }
    }

    @Synchronized fun clear() { days.clear(); save() }

    @Synchronized fun saveIfDirty() { if (dirtyAt > savedAt) save() }

    @Synchronized fun save(now: Long = System.currentTimeMillis()) {
        val cut = Customers.day(now - KEEP_DAYS * 24 * 3600_000L)
        while (days.isNotEmpty() && days.firstKey() < cut) days.pollFirstEntry()
        try {
            val j = JSONObject()
            for ((k, d) in days) j.put(k, JSONObject().apply { for ((n, s) in d) put(n, org.json.JSONArray().put(s.first).put(s.last)) })
            val tmp = File(file.path + ".tmp")
            tmp.writeText(j.toString())
            tmp.renameTo(file)
            savedAt = now
        } catch (e: Exception) { Log.e(TAG, "存檔失敗", e) }
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val j = JSONObject(file.readText())
            for (k in j.keys()) {
                val o = j.getJSONObject(k)
                val d = LinkedHashMap<String, Shift>()
                for (n in o.keys()) { val a = o.getJSONArray(n); d[n] = Shift(a.getLong(0), a.getLong(1)) }
                days[k] = d
            }
        } catch (e: Exception) { Log.e(TAG, "讀取失敗", e) }
    }
}
