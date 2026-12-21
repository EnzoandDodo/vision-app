package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 商店模式人潮熱區圖：客人（不是店員）在畫面哪裡停留、待多久（秒），每天一張 [W]×[H] 的格子，留 [KEEP_DAYS] 天。
 * 背景是「沒有人的時候」拍的一張畫面（不會拍到客人）；只存在這支手機。和網頁版 web/js/heatmap.js 相同規則。
 */
class Heatmap(context: Context) {
    companion object {
        private const val TAG = "Heatmap"
        const val W = 32
        const val H = 24
        const val KEEP_DAYS = 30

        /** 某一格在畫面哪裡：「左上」「中間」「右下」… */
        fun where(x: Float, y: Float): String {
            val h = when { x < 1 / 3f -> "左"; x < 2 / 3f -> "中"; else -> "右" }
            val v = when { y < 1 / 3f -> "上"; y < 2 / 3f -> "中"; else -> "下" }
            return if (h == "中" && v == "中") "中間" else if (h == "中") "中$v" else if (v == "中") "${h}邊" else "$h$v"
        }

        /** 冷 → 熱：藍、青、綠、黃、紅 */
        private fun color(t: Float): Int {
            val stops = arrayOf(floatArrayOf(0f, 0f, 255f), floatArrayOf(0f, 220f, 255f), floatArrayOf(0f, 220f, 0f), floatArrayOf(255f, 230f, 0f), floatArrayOf(255f, 0f, 0f))
            val p = t.coerceIn(0f, 1f) * (stops.size - 1)
            val i = p.toInt().coerceAtMost(stops.size - 2); val f = p - i
            val a = stops[i]; val b = stops[i + 1]
            return Color.rgb((a[0] + (b[0] - a[0]) * f).toInt(), (a[1] + (b[1] - a[1]) * f).toInt(), (a[2] + (b[2] - a[2]) * f).toInt())
        }

        /** 模糊一下（3×3 平均兩次），看起來像熱區不像格子 */
        fun blur(g: FloatArray): FloatArray {
            var a = g
            repeat(2) {
                val b = FloatArray(W * H)
                for (y in 0 until H) for (x in 0 until W) {
                    var s = 0f; var n = 0
                    for (dy in -1..1) for (dx in -1..1) {
                        val xx = x + dx; val yy = y + dy
                        if (xx in 0 until W && yy in 0 until H) { s += a[yy * W + xx]; n++ }
                    }
                    b[y * W + x] = s / n
                }
                a = b
            }
            return a
        }
    }

    private val dir = context.applicationContext.filesDir
    private val file = File(dir, "heatmap.json")
    private val bgFile = File(dir, "heat_bg.jpg")
    private val days = java.util.TreeMap<String, FloatArray>()
    private var dirtyAt = 0L
    private var savedAt = 0L
    var bgAt = 0L; private set

    init { load(); bgAt = if (bgFile.exists()) bgFile.lastModified() else 0L }

    /** 這一幀畫面上的客人（框中心，0..1），各加 dtMs 毫秒 */
    @Synchronized fun add(points: List<Pair<Float, Float>>, dtMs: Long, now: Long = System.currentTimeMillis()) {
        if (points.isEmpty() || dtMs <= 0) return
        val g = days.getOrPut(Customers.day(now)) { FloatArray(W * H) }
        for ((x, y) in points) {
            val cx = (x * W).toInt().coerceIn(0, W - 1); val cy = (y * H).toInt().coerceIn(0, H - 1)
            g[cy * W + cx] += dtMs / 1000f
        }
        dirtyAt = now
        if (now - savedAt > 60_000L) save(now)
    }

    /** 最近幾天加起來（1 = 今天） */
    @Synchronized fun grid(n: Int, now: Long = System.currentTimeMillis()): FloatArray {
        val out = FloatArray(W * H)
        for (i in 0 until n) days[Customers.day(now - i * 24 * 3600_000L)]?.let { g -> for (k in g.indices) out[k] += g[k] }
        return out
    }

    /** 「最多人停留：畫面左下（佔 23%）；共 85 人·分鐘」 */
    fun describe(g: FloatArray): String {
        val total = g.sum()
        if (total < 1f) return "還沒有資料（商店模式開著、有客人時才會記）"
        // 3×3 九宮格，找最多的一格
        val nine = FloatArray(9)
        for (y in 0 until H) for (x in 0 until W) nine[(y * 3 / H) * 3 + (x * 3 / W)] += g[y * W + x]
        val order = nine.indices.sortedByDescending { nine[it] }
        val name = { i: Int -> where((i % 3 + 0.5f) / 3, (i / 3 + 0.5f) / 3) }
        val pct = { i: Int -> (nine[i] * 100 / total).toInt() }
        return "最多人停留：畫面${name(order[0])}（${pct(order[0])}%），其次${name(order[1])}（${pct(order[1])}%）；" +
            "最少：${name(order[8])}（${pct(order[8])}%）。共 ${(total / 60).toInt().coerceAtLeast(1)} 人·分鐘"
    }

    /** 熱區圖：背景（沒有就深灰）＋半透明顏色 */
    fun render(g: FloatArray, width: Int = 640): Bitmap {
        val bg = background()
        val height = if (bg != null) width * bg.height / bg.width else width * 3 / 4
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (bg != null) c.drawBitmap(bg, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG)) else c.drawColor(Color.rgb(40, 40, 46))
        val b = blur(g)
        val max = b.maxOrNull()?.takeIf { it > 0f } ?: return out
        val cells = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        for (y in 0 until H) for (x in 0 until W) {
            val t = b[y * W + x] / max
            if (t < 0.05f) continue
            val col = color(t)
            cells.setPixel(x, y, Color.argb((70 + 130 * t).toInt(), Color.red(col), Color.green(col), Color.blue(col)))
        }
        c.drawBitmap(cells, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        cells.recycle()
        return out
    }

    /** 沒有人的時候拍一張背景（已經轉正） */
    fun saveBackground(frame: Bitmap, rotation: Int) {
        try {
            val scale = 480f / maxOf(frame.width, frame.height)
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation.toFloat()) }
            val bmp = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, m, true)
            val tmp = File(bgFile.path + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 75, it) }
            tmp.renameTo(bgFile)
            bmp.recycle()
            bgAt = System.currentTimeMillis()
        } catch (e: Exception) { Log.e(TAG, "存背景失敗", e) }
    }

    private fun background(): Bitmap? = if (bgFile.exists()) BitmapFactory.decodeFile(bgFile.path) else null

    @Synchronized fun clear() { days.clear(); save(); bgFile.delete(); bgAt = 0L }

    @Synchronized fun save(now: Long = System.currentTimeMillis()) {
        val cut = Customers.day(now - KEEP_DAYS * 24 * 3600_000L)
        while (days.isNotEmpty() && days.firstKey() < cut) days.pollFirstEntry()
        try {
            val j = JSONObject()
            for ((k, g) in days) j.put(k, JSONArray().apply { g.forEach { put(Math.round(it)) } })
            val tmp = File(file.path + ".tmp")
            tmp.writeText(j.toString())
            tmp.renameTo(file)
            savedAt = now
        } catch (e: Exception) { Log.e(TAG, "存檔失敗", e) }
    }

    @Synchronized fun saveIfDirty() { if (dirtyAt > savedAt) save() }

    private fun load() {
        try {
            if (!file.exists()) return
            val j = JSONObject(file.readText())
            for (k in j.keys()) {
                val a = j.getJSONArray(k)
                if (a.length() == W * H) days[k] = FloatArray(W * H) { a.optDouble(it).toFloat() }
            }
        } catch (e: Exception) { Log.e(TAG, "讀取失敗", e) }
    }
}
