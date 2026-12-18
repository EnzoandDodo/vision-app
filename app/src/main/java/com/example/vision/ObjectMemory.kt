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
 * - 只記日常用品（不記人、車、動物），縮圖只存在這支手機的 App 私有資料夾
 * - 同一種東西每 20 秒最多更新一次縮圖，避免一直寫檔
 * - 位置：機器人可以用廣播告訴 App 現在在哪個房間（見 VisionService），也可以在設定裡手動填
 */
class ObjectMemory(context: Context) {

    companion object {
        private const val UPDATE_MS = 20_000L
        private const val MIN_SCORE = 0.5f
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
            if (o.cls !in findable || o.score < MIN_SCORE) continue
            if (now - (lastSaved[o.cls] ?: 0L) < UPDATE_MS) continue
            lastSaved[o.cls] = now
            saveThumb(o, frame, rotationDegrees)
            prefs.edit().putString(
                o.cls.toString(),
                JSONObject().put("time", now).put("location", location).toString(),
            ).apply()
        }
    }

    /** 所有紀錄，最近看到的在前面。 */
    fun all(): List<Sighting> = FINDABLE.mapNotNull { cls ->
        val js = prefs.getString(cls.toString(), null) ?: return@mapNotNull null
        val o = JSONObject(js)
        Sighting(cls, o.getLong("time"), o.optString("location", ""), File(dir, "$cls.jpg"))
    }.sortedByDescending { it.time }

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
        val tmp = File(dir, "${o.cls}.tmp")
        tmp.outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        tmp.renameTo(File(dir, "${o.cls}.jpg"))
        thumb.recycle()
    }
}
