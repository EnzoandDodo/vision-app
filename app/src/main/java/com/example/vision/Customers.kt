package com.example.vision

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 商店模式的熟客和來客統計（只存在這支手機，不上傳）。和網頁版 web/js/customers.js 相同規則。
 *
 * 熟客：沒登記的客人，用臉部特徵自動記成「客人 #12」（不知道名字，可以在名單裡取名字）。
 * - 和記住的客人相似度 ≥ [MATCH] 就是同一位（比認家人的門檻嚴一點，少把兩個人當成同一個）
 * - 隔 [NEW_VISIT_MS] 以上再看到才算「又來一次」；[END_VISIT_MS] 沒看到算這次離開（記停留時間）
 * - 每位留最多 [MAX_EMBS] 個不同角度的特徵；[KEEP_DAYS] 天沒來就刪掉；最多 [MAX_CUSTOMERS] 位
 *
 * 來客統計：每天每小時來了幾位（看畫面上人數變多，看不到臉的也算）、新客／回頭客（認得臉的才算）、平均停留。留 [KEEP_DAYS] 天。
 */
class Customers(context: Context) {
    companion object {
        private const val TAG = "Customers"
        const val MATCH = 0.40f
        const val NEW_VISIT_MS = 30 * 60_000L
        const val END_VISIT_MS = 2 * 60_000L
        const val MAX_EMBS = 3
        const val KEEP_DAYS = 90
        const val MAX_CUSTOMERS = 1000
        /** 來幾次以上算熟客（名單只列這些） */
        const val REGULAR_VISITS = 2
        private const val DAY_MS = 24 * 3600_000L

        fun day(t: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(t))
        fun hour(t: Long): Int = java.util.Calendar.getInstance().apply { timeInMillis = t }.get(java.util.Calendar.HOUR_OF_DAY)
    }

    class Customer(
        val id: Int,
        var name: String = "",
        val embs: MutableList<FloatArray> = ArrayList(),
        var visits: Int = 0,
        var firstSeen: Long = 0L,
        var lastSeen: Long = 0L,
        var visitStart: Long = 0L,
        /** 這次來店還沒記停留時間 */
        var open: Boolean = false,
        var totalMs: Long = 0L,
        var gender: String? = null,
        /** 說的語言（en、ja、ko；中文或不知道是 null）：下次用這個語言歡迎 */
        var lang: String? = null,
        /** 店員寫的備註（「喜歡無糖」「常買 A 商品」）：來店時推播、AI 也知道 */
        var note: String = "",
    ) {
        /** 這次來店之前，上一次看到的時間（「好久不見」用；第一次來是 0） */
        var prevSeen: Long = 0L
        /** 「王先生」或「客人 #12」 */
        val label: String get() = name.ifEmpty { "客人 #$id" }
    }

    class Day(val hours: IntArray = IntArray(24), var newCount: Int = 0, var returning: Int = 0, var dwellMs: Long = 0L, var dwellN: Int = 0) {
        val total: Int get() = hours.sum()
    }

    private val file = File(context.applicationContext.filesDir, "customers.json")
    private val customers = ArrayList<Customer>()
    private val days = java.util.TreeMap<String, Day>()
    private var nextId = 1
    private var dirtyAt = 0L
    private var savedAt = 0L

    init { load() }

    // ---------------- 熟客 ----------------

    /**
     * 看到一位客人的臉（分析執行緒）。回傳是哪一位，和這是不是「這次來店第一次看到」。
     */
    @Synchronized fun see(emb: FloatArray, now: Long = System.currentTimeMillis()): Pair<Customer, Boolean> {
        var best: Customer? = null
        var bestSim = -1f
        for (c in customers) for (e in c.embs) {
            val s = dot(emb, e)
            if (s > bestSim) { bestSim = s; best = c }
        }
        val c = if (best != null && bestSim >= MATCH) best else Customer(nextId++, firstSeen = now).also { customers += it }
        // 多留不同角度的特徵（太像的不用留）
        if (c.embs.size < MAX_EMBS && (c.embs.isEmpty() || c.embs.maxOf { dot(emb, it) } < 0.8f)) c.embs += emb.copyOf()
        val newVisit = c.visits == 0 || now - c.lastSeen > NEW_VISIT_MS
        if (newVisit) {
            endVisit(c)
            c.prevSeen = if (c.visits == 0) 0L else c.lastSeen
            c.visits++
            c.visitStart = now
            c.open = true
            dayOf(now).let { if (c.visits == 1) it.newCount++ else it.returning++ }
        } else if (!c.open) {
            c.open = true      // 短暫離開又回來：算同一次
        }
        c.lastSeen = now
        dirty(now)
        return c to newVisit
    }

    private fun endVisit(c: Customer) {
        if (!c.open) return
        c.open = false
        val ms = c.lastSeen - c.visitStart
        if (ms in 1 until 12 * 3600_000L) {
            c.totalMs += ms
            dayOf(c.visitStart).let { it.dwellMs += ms; it.dwellN++ }
        }
    }

    /** 每分鐘左右呼叫：太久沒看到的客人，這次來店結束（記停留時間），存檔 */
    @Synchronized fun sweep(now: Long = System.currentTimeMillis()) {
        for (c in customers) if (c.open && now - c.lastSeen > END_VISIT_MS) { endVisit(c); dirty(now) }
        if (dirtyAt > savedAt && now - savedAt > 30_000L) save(now)
    }

    @Synchronized fun regulars(): List<Customer> =
        customers.filter { it.visits >= REGULAR_VISITS || it.name.isNotEmpty() || it.note.isNotEmpty() }.sortedWith(compareByDescending<Customer> { it.visits }.thenByDescending { it.lastSeen })

    @Synchronized fun count() = customers.size

    @Synchronized fun rename(id: Int, name: String) { customers.find { it.id == id }?.name = name.trim().take(12); save() }
    @Synchronized fun setNote(id: Int, note: String) { customers.find { it.id == id }?.note = note.trim().take(100); save() }
    @Synchronized fun remove(id: Int) { customers.removeAll { it.id == id }; save() }
    @Synchronized fun clearCustomers() { customers.clear(); save() }

    // ---------------- 來客統計 ----------------

    private fun dayOf(t: Long) = days.getOrPut(day(t)) { Day() }

    /** 畫面上的客人變多了 n 位（ShopGreeter） */
    @Synchronized fun arrived(n: Int, now: Long = System.currentTimeMillis()) {
        if (n <= 0) return
        dayOf(now).hours[hour(now)] += n
        dirty(now)
    }

    @Synchronized fun today(now: Long = System.currentTimeMillis()): Day = days[day(now)] ?: Day()

    /** 最近 n 天（舊到新），沒有資料的是空的 */
    @Synchronized fun lastDays(n: Int, now: Long = System.currentTimeMillis()): List<Pair<String, Day>> =
        (n - 1 downTo 0).map { i -> day(now - i * DAY_MS).let { d -> d to (days[d] ?: Day()) } }

    @Synchronized fun clearStats() { days.clear(); save() }

    /** 給助理的一句話：「今天來客 12 位（新客 5、回頭客 3），平均停留 8 分鐘」 */
    @Synchronized fun summary(now: Long = System.currentTimeMillis()): String {
        val d = today(now)
        val avg = if (d.dwellN > 0) "，平均停留 ${(d.dwellMs / d.dwellN / 60_000L).coerceAtLeast(1)} 分鐘" else ""
        return "今天來客 ${d.total} 位（認得臉的：新客 ${d.newCount}、回頭客 ${d.returning}）$avg"
    }

    /** 打烊報告：「12/21 來客 58 位（新客 21、回頭客 9），平均停留 12 分鐘；最忙 12～13 點（15 位）；比昨天多 5 位」 */
    @Synchronized fun report(dayMs: Long): String {
        val d = days[day(dayMs)] ?: Day()
        val y = days[day(dayMs - DAY_MS)]
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = dayMs }
        val sb = StringBuilder("${cal.get(java.util.Calendar.MONTH) + 1}/${cal.get(java.util.Calendar.DAY_OF_MONTH)} 來客 ${d.total} 位")
        if (d.newCount + d.returning > 0) sb.append("（新客 ${d.newCount}、回頭客 ${d.returning}）")
        if (d.dwellN > 0) sb.append("，平均停留 ${(d.dwellMs / d.dwellN / 60_000L).coerceAtLeast(1)} 分鐘")
        val peak = d.hours.indices.maxByOrNull { d.hours[it] }
        if (peak != null && d.hours[peak] > 0) sb.append("；最忙 $peak～${peak + 1} 點（${d.hours[peak]} 位）")
        if (y != null) {
            val diff = d.total - y.total
            sb.append(if (diff > 0) "；比昨天多 $diff 位" else if (diff < 0) "；比昨天少 ${-diff} 位" else "；和昨天一樣")
        }
        return sb.toString()
    }

    // ---------------- 存檔 ----------------

    private fun dirty(now: Long) { dirtyAt = now; if (now - savedAt > 30_000L) save(now) }

    @Synchronized fun save(now: Long = System.currentTimeMillis()) {
        prune(now)
        try {
            val cs = JSONArray()
            for (c in customers) cs.put(JSONObject().put("id", c.id).put("name", c.name).put("visits", c.visits)
                .put("first", c.firstSeen).put("last", c.lastSeen).put("start", c.visitStart).put("open", c.open)
                .put("total", c.totalMs).put("gender", c.gender ?: "").put("lang", c.lang ?: "").put("note", c.note)
                .put("embs", JSONArray().apply { c.embs.forEach { put(b64(it)) } }))
            val ds = JSONObject()
            for ((k, d) in days) ds.put(k, JSONObject().put("h", JSONArray().apply { d.hours.forEach { put(it) } })
                .put("new", d.newCount).put("ret", d.returning).put("dw", d.dwellMs).put("dn", d.dwellN))
            val tmp = File(file.path + ".tmp")
            tmp.writeText(JSONObject().put("next", nextId).put("customers", cs).put("days", ds).toString())
            tmp.renameTo(file)
            savedAt = now
        } catch (e: Exception) { Log.e(TAG, "存檔失敗", e) }
    }

    private fun prune(now: Long) {
        val cut = now - KEEP_DAYS * DAY_MS
        customers.removeAll { it.lastSeen < cut && it.name.isEmpty() && it.note.isEmpty() }
        if (customers.size > MAX_CUSTOMERS) {
            // 太多了：先丟只來過一次、最久沒來的
            val drop = customers.sortedWith(compareBy<Customer> { it.name.isNotEmpty() }.thenBy { it.visits }.thenBy { it.lastSeen })
                .take(customers.size - MAX_CUSTOMERS).toSet()
            customers.removeAll(drop)
        }
        val cutDay = day(cut)
        while (days.isNotEmpty() && days.firstKey() < cutDay) days.pollFirstEntry()
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val j = JSONObject(file.readText())
            nextId = j.optInt("next", 1)
            val cs = j.optJSONArray("customers") ?: JSONArray()
            for (i in 0 until cs.length()) {
                val o = cs.getJSONObject(i)
                val embs = o.optJSONArray("embs") ?: JSONArray()
                customers += Customer(o.getInt("id"), o.optString("name"),
                    MutableList(embs.length()) { unb64(embs.getString(it)) }, o.optInt("visits"),
                    o.optLong("first"), o.optLong("last"), o.optLong("start"), o.optBoolean("open"), o.optLong("total"),
                    o.optString("gender").ifEmpty { null }, o.optString("lang").ifEmpty { null }, o.optString("note"))
            }
            val ds = j.optJSONObject("days") ?: JSONObject()
            for (k in ds.keys()) {
                val o = ds.getJSONObject(k)
                val h = o.optJSONArray("h") ?: JSONArray()
                days[k] = Day(IntArray(24) { h.optInt(it) }, o.optInt("new"), o.optInt("ret"), o.optLong("dw"), o.optInt("dn"))
            }
        } catch (e: Exception) { Log.e(TAG, "讀取失敗", e) }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }
    private fun b64(a: FloatArray): String {
        val bb = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        a.forEach { bb.putFloat(it) }
        return Base64.encodeToString(bb.array(), Base64.NO_WRAP)
    }
    private fun unb64(s: String): FloatArray {
        val bb = ByteBuffer.wrap(Base64.decode(s, Base64.NO_WRAP)).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bb.remaining() / 4) { bb.getFloat() }
    }
}
