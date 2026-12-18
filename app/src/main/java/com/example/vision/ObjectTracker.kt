package com.example.vision

import kotlin.math.max
import kotlin.math.min

/** 追蹤中的物體。座標 0..1（轉正後畫面），已平滑化。 */
data class TrackedObject(
    val id: Int, val cls: Int, val score: Float,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    /** 這一幀才剛確認（用來觸發警報，每個物體只觸發一次） */
    val isNew: Boolean,
)

/**
 * 簡單的 IoU 追蹤器（同類別、重疊最多者配對）。
 *
 * - 連續看到 2 幀才顯示（低分數的一閃而過誤判不會出現）；高分數（≥0.6）馬上顯示
 * - 短暫漏偵測（≤3 幀）時保留上一個框，畫面不閃爍
 * - 框的位置做平滑，不會抖動
 */
class ObjectTracker(startId: Int = 1) {

    companion object {
        private const val IOU_MATCH = 0.3f
        private const val CONFIRM_HITS = 2
        private const val INSTANT_SCORE = 0.6f
        private const val MAX_MISSES = 3
        private const val SMOOTH = 0.6f     // 新框的權重
    }

    private class Track(
        val id: Int, val cls: Int, var score: Float,
        var l: Float, var t: Float, var r: Float, var b: Float,
        var hits: Int = 1, var misses: Int = 0, var confirmed: Boolean = false,
    )

    private val tracks = ArrayList<Track>()
    private var nextId = startId

    fun update(dets: List<Detection>): List<TrackedObject> {
        val matched = HashSet<Track>()
        val fresh = ArrayList<Track>()
        for (d in dets.sortedByDescending { it.score }) {
            var best: Track? = null
            var bestIou = IOU_MATCH
            for (t in tracks) {
                if (t.cls != d.cls || t in matched) continue
                val v = iou(t, d)
                if (v > bestIou) { bestIou = v; best = t }
            }
            if (best != null) {
                best.l += SMOOTH * (d.left - best.l)
                best.t += SMOOTH * (d.top - best.t)
                best.r += SMOOTH * (d.right - best.r)
                best.b += SMOOTH * (d.bottom - best.b)
                best.score = d.score
                best.hits++
                best.misses = 0
                matched.add(best)
            } else {
                fresh.add(Track(nextId++, d.cls, d.score, d.left, d.top, d.right, d.bottom))
            }
        }
        tracks.removeAll { it !in matched && ++it.misses > MAX_MISSES }
        tracks.addAll(fresh)

        val out = ArrayList<TrackedObject>()
        for (t in tracks) {
            val newlyConfirmed = !t.confirmed && t.misses == 0 &&
                (t.hits >= CONFIRM_HITS || t.score >= INSTANT_SCORE)
            if (newlyConfirmed) t.confirmed = true
            if (t.confirmed) {
                out.add(TrackedObject(t.id, t.cls, t.score, t.l, t.t, t.r, t.b, newlyConfirmed))
            }
        }
        return out
    }

    fun clear() = tracks.clear()

    private fun iou(t: Track, d: Detection): Float {
        val iw = max(0f, min(t.r, d.right) - max(t.l, d.left))
        val ih = max(0f, min(t.b, d.bottom) - max(t.t, d.top))
        val inter = iw * ih
        val union = (t.r - t.l) * (t.b - t.t) + (d.right - d.left) * (d.bottom - d.top) - inter
        return if (union <= 0f) 0f else inter / union
    }
}
