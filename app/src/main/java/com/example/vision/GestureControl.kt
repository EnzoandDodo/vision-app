package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import java.io.Closeable

/**
 * 手勢辨識（Google MediaPipe Gesture Recognizer）。
 *
 * 手勢要「比住」約半秒（連續 3 次辨識都一樣）才算數，觸發後要放下手或換手勢才會再觸發，
 * 避免手揮過去就誤觸發。
 */
class GestureControl(context: Context) : Closeable {

    companion object {
        const val MODEL = "gesture_recognizer.task"
        private const val MIN_SCORE = 0.6f
        private const val HOLD = 3
        private const val COOLDOWN_MS = 1500L
        private const val WIDTH = 320   // 先縮小再辨識，比較快（手部模型輸入本來就只有 192/224）

        /** MediaPipe 手勢名稱 → 畫面顯示 */
        val LABELS = mapOf(
            "Thumb_Up" to "👍 讚",
            "Open_Palm" to "✋ 手掌",
            "Victory" to "✌️ 勝利",
            "Closed_Fist" to "✊ 握拳",
            "Pointing_Up" to "☝️ 食指朝上",
            "Thumb_Down" to "👎 倒讚",
            "ILoveYou" to "🤟 我愛你",
        )
    }

    /** @param triggered 這一幀剛確認的手勢（MediaPipe 名稱）；current 目前看到的手勢 */
    data class Result(val triggered: String?, val current: String?, val ms: Float)

    private val recognizer: GestureRecognizer = GestureRecognizer.createFromOptions(
        context,
        GestureRecognizer.GestureRecognizerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.VIDEO)   // 影片模式：手持續在畫面中時會追蹤，不用每次重新找手
            .setNumHands(2)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build(),
    )

    private var small: Bitmap? = null
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var lastTs = 0L
    private var candidate: String? = null
    private var streak = 0
    private var lastFired: String? = null
    private var lastFiredAt = 0L

    fun process(frame: Bitmap, rotationDegrees: Int): Result {
        val t0 = System.nanoTime()
        // 轉正並縮小
        val rotated = rotationDegrees % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val scale = WIDTH.toFloat() / upW
        val h = (upH * scale).toInt()
        val bmp = small?.takeIf { it.height == h } ?: Bitmap.createBitmap(WIDTH, h, Bitmap.Config.ARGB_8888)
            .also { small = it }
        matrix.setUpright(frame.width, frame.height, rotationDegrees)
        matrix.postScale(scale, scale)
        Canvas(bmp).drawBitmap(frame, matrix, paint)

        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1     // 影片模式的時間必須遞增
        lastTs = ts
        val r = recognizer.recognizeForVideo(BitmapImageBuilder(bmp).build(), ts)

        // 所有手裡分數最高、而且是已知手勢的那一個
        var best: String? = null
        var bestScore = MIN_SCORE
        for (hand in r.gestures()) {
            val c = hand.firstOrNull() ?: continue
            if (c.categoryName() in LABELS && c.score() >= bestScore) {
                best = c.categoryName(); bestScore = c.score()
            }
        }

        if (best == null) {
            candidate = null; streak = 0; lastFired = null    // 手放下了，下次同一個手勢可以再觸發
        } else if (best == candidate) {
            streak++
        } else {
            candidate = best; streak = 1
        }
        val now = SystemClock.elapsedRealtime()
        var fired: String? = null
        if (best != null && streak >= HOLD && best != lastFired && now - lastFiredAt >= COOLDOWN_MS) {
            fired = best; lastFired = best; lastFiredAt = now
        }
        return Result(fired, best, (System.nanoTime() - t0) / 1e6f)
    }

    override fun close() {
        recognizer.close()
        small?.recycle(); small = null
    }
}
