package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.json.JSONObject
import java.io.File

/**
 * 找東西：記住每種日常用品「最後在哪裡、什麼時候」看到，並存一張小縮圖（框起來）。
 *
 * - 只記日常用品和自訂物品（不記人、車、動物），縮圖只存在這支手機的 App 私有資料夾
 * - 同一種東西每 20 秒最多更新一次縮圖，避免一直寫檔
 * - 位置：機器人可以用廣播告訴 App 現在在哪個房間（見 VisionService），也可以在設定裡手動填
 */
class ObjectMemory(context: Context) {

    companion object {
        private const val UPDATE_MS = 20_000L
        private const val MIN_SCORE = 0.5f
        private const val CUSTOM_MIN_SCORE = 0.35f   // 自訂物品模型的分數普遍比較低
        private const val THUMB_W = 480

        /** 可以找的東西（COCO 類別編號） */
        val FINDABLE: List<Int> = listOf(
            67, 65, 63, 73, 24, 26, 28, 25, 39, 41, 40, 45, 76, 43, 42, 44,
            64, 66, 74, 75, 77, 78, 79, 32, 29, 27, 34, 35, 38, 36, 31, 30, 33, 37, 46, 47, 49,
        )
    }

    data class Sighting(val cls: Int, val time: Long, val location: String, val thumb: File)

    private val dir = File(context.filesDir, "sightings").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("sightings", Context.MODE_PRIVATE)
    private val lastSaved = HashMap<Int, Long>()
    private val findable = FINDABLE.toSet()
    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.rgb(255, 214, 10); isAntiAlias = true
    }

    /** 分析執行緒每幀呼叫。now 用牆上時鐘（System.currentTimeMillis）。 */
    fun update(objects: List<TrackedObject>, frame: Bitmap, rotationDegrees: Int, location: String, now: Long) {
        for (o in objects) {
            val custom = CustomVocab.isCustom(o.cls)
            if ((o.cls !in findable && !custom) || o.score < if (custom) CUSTOM_MIN_SCORE else MIN_SCORE) continue
            if (now - (lastSaved[o.cls] ?: 0L) < UPDATE_MS) continue
            lastSaved[o.cls] = now
            saveThumb(o, frame, rotationDegrees)
            prefs.edit().putString(
                key(o.cls),
                JSONObject().put("time", now).put("location", location).toString(),
            ).apply()
        }
    }

    /** 所有紀錄，最近看到的在前面。 */
    fun all(): List<Sighting> = prefs.all.keys.mapNotNull { k ->
        val cls = clsOf(k) ?: return@mapNotNull null
        val o = JSONObject(prefs.getString(k, null) ?: return@mapNotNull null)
        Sighting(cls, o.getLong("time"), o.optString("location", ""), thumbFile(cls))
    }.sortedByDescending { it.time }

    /** 存檔用的名稱：COCO 用編號；自訂物品用中文名稱（詞彙表改順序也不會亂） */
    private fun key(cls: Int) = if (CustomVocab.isCustom(cls)) "c:" + CustomVocab.nameOf(cls) else cls.toString()

    private fun clsOf(key: String): Int? =
        if (key.startsWith("c:")) CustomVocab.indexOf(key.substring(2)).takeIf { it >= 0 }?.plus(CustomVocab.BASE)
        else key.toIntOrNull()?.takeIf { it in findable }

    private fun thumbFile(cls: Int) = File(dir,
        if (CustomVocab.isCustom(cls)) "c_" + Integer.toHexString(CustomVocab.nameOf(cls).hashCode()) + ".jpg"
        else "$cls.jpg")

    fun clear() {
        prefs.edit().clear().apply()
        dir.listFiles()?.forEach { it.delete() }
        lastSaved.clear()
    }

    private fun saveThumb(o: TrackedObject, frame: Bitmap, rot: Int) {
        val rotated = rot % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val scale = THUMB_W.toFloat() / upW
        val thumb = Bitmap.createBitmap(THUMB_W, (upH * scale).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(thumb)
        val m = Matrix().apply { setUpright(frame.width, frame.height, rot); postScale(scale, scale) }
        c.drawBitmap(frame, m, Paint(Paint.FILTER_BITMAP_FLAG))
        c.drawRect(o.left * thumb.width, o.top * thumb.height, o.right * thumb.width, o.bottom * thumb.height, boxPaint)
        val dst = thumbFile(o.cls)
        val tmp = File(dir, dst.name + ".tmp")
        tmp.outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        tmp.renameTo(dst)
        thumb.recycle()
    }
}
