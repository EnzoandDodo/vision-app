package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 跌倒／躺在地上（Google MediaPipe Pose Landmarker lite，33 個身體關節點）。
 *
 * 身體傾斜角度 = 「兩髖中點 → 兩肩中點」和垂直線的夾角（站或坐 ≈ 0°，躺 ≈ 90°）。
 *  - 跌倒：1.5 秒內從直立（< 35°）變成躺下（> 60°），而且臀部往下掉超過畫面寬的 10%
 *  - 躺著不動：躺下超過設定的秒數，而且不是躺在床或沙發上（主模型偵測到的床、沙發框）
 * 只在畫面上有人時才跑（每 3 幀一次），最多同時看 2 個人。
 */
class FallDetector(context: Context) : Closeable {

    companion object {
        const val MODEL = "pose_landmarker_lite.task"
        private const val WIDTH = 256
        private const val UPRIGHT = 35f
        private const val LYING = 60f
        private const val FALL_WINDOW_MS = 1500L
        private const val FALL_DROP = 0.10f
        private const val MOVE_STILL = 0.03f     // 躺著時每次移動小於畫面寬 3% 算「不動」
        /** 跌倒時臀部一下子會移動很多（站→地上約畫面高的 3 成），追蹤距離要放寬，不然會當成另一個人 */
        private const val TRACK_DIST = 0.6f
    }

    /** 一個人的狀態（畫面座標 0..1） */
    data class Person(val box: RectF, val angle: Float, val lying: Boolean, val hipX: Float, val hipY: Float)

    /** fall：剛跌倒；lyingMs：已經躺著不動多久 */
    data class Result(val people: List<Person>, val fall: Person?, val lying: Person?, val lyingMs: Long, val ms: Float)

    private val landmarker = PoseLandmarker.createFromOptions(
        context,
        PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.VIDEO)
            .setNumPoses(2)
            .setMinPoseDetectionConfidence(0.5f)
            .setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build(),
    )

    private var small: Bitmap? = null
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var lastTs = 0L

    /** 每個追蹤中的人：最近 2 秒的（時間, 角度, 臀部 y） */
    private class Sample(val t: Long, val angle: Float, val hipY: Float)
    private class Track(var x: Float, var y: Float) {
        val hist = ArrayDeque<Sample>()
        var lyingSince = 0L
        var stillSince = 0L
        var seenAt = 0L
    }
    private val tracks = ArrayList<Track>()

    fun process(frame: Bitmap, rotationDegrees: Int): Result {
        val t0 = System.nanoTime()
        val rotated = rotationDegrees % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val scale = WIDTH.toFloat() / upW
        val h = (upH * scale).toInt()
        val bmp = small?.takeIf { it.height == h } ?: Bitmap.createBitmap(WIDTH, h, Bitmap.Config.ARGB_8888).also { small = it }
        matrix.setUpright(frame.width, frame.height, rotationDegrees)
        matrix.postScale(scale, scale)
        Canvas(bmp).drawBitmap(frame, matrix, paint)

        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1
        lastTs = ts
        val r = landmarker.detectForVideo(BitmapImageBuilder(bmp).build(), ts)
        val now = SystemClock.elapsedRealtime()
        val aspect = h.toFloat() / WIDTH   // y 換成「畫面寬」單位

        val people = ArrayList<Person>()
        var fall: Person? = null
        var lying: Person? = null
        var lyingMs = 0L
        for (lm in r.landmarks()) {
            fun vis(i: Int) = lm[i].visibility().orElse(0f)
            if (minOf(vis(11), vis(12)) < 0.4f && minOf(vis(23), vis(24)) < 0.4f) continue
            val sx = (lm[11].x() + lm[12].x()) / 2; val sy = (lm[11].y() + lm[12].y()) / 2 * aspect
            val hx = (lm[23].x() + lm[24].x()) / 2; val hy = (lm[23].y() + lm[24].y()) / 2 * aspect
            val angle = Math.toDegrees(atan2(abs(sx - hx).toDouble(), (hy - sy).toDouble())).toFloat()   // 0 = 肩在髖正上方
            val pts = lm.filter { it.visibility().orElse(0f) > 0.3f }
            if (pts.size < 6) continue
            val box = RectF(pts.minOf { it.x() }.coerceIn(0f, 1f), pts.minOf { it.y() }.coerceIn(0f, 1f),
                pts.maxOf { it.x() }.coerceIn(0f, 1f), pts.maxOf { it.y() }.coerceIn(0f, 1f))
            val isLying = angle > LYING
            val p = Person(box, angle, isLying, hx, hy / aspect)

            // 追蹤：找最近的人（臀部位置）
            val tr = tracks.minByOrNull { hypot(it.x - hx, it.y - hy) }?.takeIf { hypot(it.x - hx, it.y - hy) < TRACK_DIST }
                ?: Track(hx, hy).also { tracks += it }
            val moved = hypot(tr.x - hx, tr.y - hy)
            tr.x = hx; tr.y = hy; tr.seenAt = now
            tr.hist.addLast(Sample(now, angle, hy))
            while (tr.hist.isNotEmpty() && now - tr.hist.first().t > 2000) tr.hist.removeFirst()

            if (isLying) {
                if (tr.lyingSince == 0L) tr.lyingSince = now
                if (moved > MOVE_STILL || tr.stillSince == 0L) tr.stillSince = now
                val fell = tr.hist.any { now - it.t <= FALL_WINDOW_MS && it.angle < UPRIGHT && hy - it.hipY > FALL_DROP }
                if (fell) fall = p
                val still = now - tr.stillSince
                if (still > lyingMs) { lyingMs = still; lying = p }
            } else {
                tr.lyingSince = 0L; tr.stillSince = 0L
            }
            people += p
        }
        tracks.removeAll { now - it.seenAt > 3000 }
        return Result(people, fall, lying, lyingMs, (System.nanoTime() - t0) / 1e6f)
    }

    override fun close() = landmarker.close()
}
