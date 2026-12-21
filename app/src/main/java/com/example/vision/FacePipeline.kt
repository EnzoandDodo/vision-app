package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min

/** 畫在畫面上的一張臉。座標 0..1（相對轉正後畫面）。 */
data class FaceLabel(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val state: State, val name: String?, val similarity: Float,
    /** 追蹤 ID（同一張臉在不同幀相同；登記中為 0） */
    val trackId: Int = 0,
    /** 連續 2 次比對都不是名單上的人（警報用，避免一個角度沒拍好就誤報） */
    val confirmedStranger: Boolean = false,
    /** 陌生人最近一次的臉部特徵（商店模式認熟客用；家人、還沒辨識的是 null） */
    val embedding: FloatArray? = null,
) {
    enum class State { KNOWN, STRANGER, PENDING, ENROLLING }
}

data class FaceResult(val faces: List<FaceLabel>, val ms: Float)

/**
 * 人臉流程：偵測 → 追蹤 → （需要時）算特徵 → 比對名單。
 *
 * 速度設計：
 * - 畫面上沒有「人」（YOLO 沒偵測到）就完全不跑人臉模型
 * - 用追蹤器跟住同一張臉，不必每幀算特徵：
 *   新出現的臉馬上辨識；陌生人每 0.7 秒重新確認；認得的人每 2 秒重新確認
 * - 每幀最多算 2 張臉的特徵，人多時也不會卡
 *
 * 只能在分析執行緒上呼叫（startEnroll / cancelEnroll 除外）。
 */
class FacePipeline(context: Context, private val db: FaceDatabase, startTrackId: Int = 1) : Closeable {

    companion object {
        private const val STRANGER_RECHECK_MS = 700L
        private const val KNOWN_RECHECK_MS = 2000L
        private const val MAX_EMBEDS_PER_FRAME = 2
        private const val MAX_MISSES = 5
        private const val ENROLL_SAMPLES = 5
        private const val ENROLL_INTERVAL_MS = 400L
        private const val ENROLL_TIMEOUT_MS = 20_000L
        private const val ENROLL_MIN_FACE_PX = 60f
    }

    private val detector = FaceDetector(context)
    private val embedder = FaceEmbedder(context)

    private class Track(
        val id: Int,
        var face: Face,
        var name: String? = null,
        var similarity: Float = 0f,
        var checked: Boolean = false,
        var lastEmbed: Long = 0L,
        var misses: Int = 0,
        var strangerStreak: Int = 0,
        var emb: FloatArray? = null,
    )
    private val tracks = ArrayList<Track>()
    private var nextTrackId = startTrackId

    // ---- 登記 ----
    /** 登記進度回報：(訊息, 是否結束) */
    var onEnrollStatus: ((String, Boolean) -> Unit)? = null
    @Volatile private var enrollRequest: String? = null
    @Volatile private var cancelRequest = false
    private var enrollName: String? = null
    private val enrollSamples = ArrayList<FloatArray>()
    private var enrollStart = 0L
    private var lastSample = 0L

    /** UI 執行緒呼叫：開始登記這個名字。 */
    fun startEnroll(name: String) { cancelRequest = false; enrollRequest = name }

    /** UI 執行緒呼叫：取消登記。 */
    fun cancelEnroll() { cancelRequest = true }

    val isEnrolling: Boolean get() = enrollName != null || enrollRequest != null

    fun process(frame: Bitmap, rotationDegrees: Int, personPresent: Boolean): FaceResult {
        val t0 = System.nanoTime()
        val now = SystemClock.elapsedRealtime()

        enrollRequest?.let {
            enrollRequest = null
            enrollName = it
            enrollSamples.clear()
            enrollStart = now
            lastSample = 0L
        }
        if (cancelRequest) {
            cancelRequest = false
            if (enrollName != null) {
                enrollName = null
                onEnrollStatus?.invoke("已取消登記", true)
            }
        }

        val enrolling = enrollName
        if (!personPresent && enrolling == null) {
            tracks.clear()
            return FaceResult(emptyList(), 0f)
        }

        val rotated = rotationDegrees % 180 != 0
        val upW = (if (rotated) frame.height else frame.width).toFloat()
        val upH = (if (rotated) frame.width else frame.height).toFloat()
        val faces = detector.detect(frame, rotationDegrees)

        val labels = if (enrolling != null) {
            enroll(enrolling, frame, rotationDegrees, faces, now)
            faces.map { label(it, upW, upH, FaceLabel.State.ENROLLING, enrolling, 0f) }
        } else {
            recognize(frame, rotationDegrees, faces, now, upW, upH)
        }
        return FaceResult(labels, (System.nanoTime() - t0) / 1e6f)
    }

    private fun enroll(name: String, frame: Bitmap, rot: Int, faces: List<Face>, now: Long) {
        val status = onEnrollStatus
        if (now - enrollStart > ENROLL_TIMEOUT_MS) {
            enrollName = null
            status?.invoke("登記逾時，請再試一次", true)
            return
        }
        val n = enrollSamples.size
        when {
            faces.isEmpty() -> status?.invoke("登記「$name」：找不到臉（$n/$ENROLL_SAMPLES）", false)
            faces.size > 1 -> status?.invoke("登記「$name」：畫面中只能有一張臉", false)
            faces[0].w < ENROLL_MIN_FACE_PX -> status?.invoke("登記「$name」：請靠近一點", false)
            now - lastSample >= ENROLL_INTERVAL_MS -> {
                enrollSamples.add(embedder.embed(frame, rot, faces[0]))
                lastSample = now
                val k = enrollSamples.size
                if (k >= ENROLL_SAMPLES) {
                    db.add(name, enrollSamples)
                    enrollName = null
                    tracks.clear()   // 讓畫面上的人重新辨識
                    status?.invoke("已登記「$name」", true)
                } else {
                    status?.invoke("登記「$name」：請慢慢左右轉頭（$k/$ENROLL_SAMPLES）", false)
                }
            }
        }
    }

    private fun recognize(
        frame: Bitmap, rot: Int, faces: List<Face>, now: Long, upW: Float, upH: Float,
    ): List<FaceLabel> {
        // 1. 把這幀的臉配對到既有的追蹤（重疊最多者）
        val matched = HashSet<Track>()
        val current = ArrayList<Track>()
        for (f in faces) {
            var best: Track? = null
            var bestIou = 0.3f
            for (t in tracks) {
                if (t in matched) continue
                val v = iou(t.face, f)
                if (v > bestIou) { bestIou = v; best = t }
            }
            val t = best?.also { it.face = f; it.misses = 0 } ?: Track(nextTrackId++, f)
            matched.add(t)
            current.add(t)
        }
        for (t in tracks) if (t !in matched && ++t.misses <= MAX_MISSES) current.add(t)
        tracks.clear()
        tracks.addAll(current)

        // 2. 需要辨識的臉：沒辨識過的優先，再來是最久沒確認的
        var budget = MAX_EMBEDS_PER_FRAME
        val due = tracks.filter { it.misses == 0 && needsCheck(it, now) }
            .sortedWith(compareBy<Track> { it.checked }.thenBy { it.lastEmbed })
        for (t in due) {
            if (budget-- <= 0) break
            val emb = embedder.embed(frame, rot, t.face)
            val m = db.match(emb)
            t.name = m?.name
            t.strangerStreak = if (m == null) t.strangerStreak + 1 else 0
            t.emb = if (m == null) emb else null
            t.similarity = m?.similarity ?: db.bestSimilarity(emb)
            t.checked = true
            t.lastEmbed = now
        }

        // 3. 輸出（只畫這幀有看到的臉）
        return tracks.filter { it.misses == 0 }.map { t ->
            val state = when {
                !t.checked -> FaceLabel.State.PENDING
                t.name != null -> FaceLabel.State.KNOWN
                else -> FaceLabel.State.STRANGER
            }
            label(t.face, upW, upH, state, t.name, t.similarity, t.id, t.strangerStreak >= 2, if (state == FaceLabel.State.STRANGER) t.emb else null)
        }
    }

    private fun needsCheck(t: Track, now: Long): Boolean = when {
        !t.checked -> true
        t.name == null -> now - t.lastEmbed >= STRANGER_RECHECK_MS
        else -> now - t.lastEmbed >= KNOWN_RECHECK_MS
    }

    private fun label(
        f: Face, upW: Float, upH: Float, state: FaceLabel.State, name: String?, sim: Float,
        trackId: Int = 0, confirmedStranger: Boolean = false, embedding: FloatArray? = null,
    ) = FaceLabel(
        (f.x / upW).coerceIn(0f, 1f), (f.y / upH).coerceIn(0f, 1f),
        ((f.x + f.w) / upW).coerceIn(0f, 1f), ((f.y + f.h) / upH).coerceIn(0f, 1f),
        state, name, sim, trackId, confirmedStranger, embedding,
    )

    private fun iou(a: Face, b: Face): Float {
        val iw = max(0f, min(a.x + a.w, b.x + b.w) - max(a.x, b.x))
        val ih = max(0f, min(a.y + a.h, b.y + b.h) - max(a.y, b.y))
        val inter = iw * ih
        return inter / (a.w * a.h + b.w * b.h - inter)
    }

    override fun close() {
        detector.close()
        embedder.close()
    }
}
