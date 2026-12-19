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
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 手勢辨識（Google MediaPipe Gesture Recognizer）＋用手指關節點自己判斷的手勢。
 *
 * MediaPipe 內建 7 種（👍 ✋ ✌️ ✊ ☝️ 👎 🤟）。另外用它給的 21 個關節點判斷：
 *   靜態：👌 OK、🤙 打電話、🤘 搖滾、3（三根手指）、4（四根手指、拇指收起）
 *        （1、2、5 根手指就是內建的 ☝️ ✌️ ✋）
 *   動態：手往左／右／上／下揮（以「比手勢的人」的方向為準）
 *   連續：🤏 拇指和食指（其他三指收起）比住半秒進入縮放，兩指張開＝放大、靠近＝縮小；換手勢或放下手結束
 *   左右手：每個手勢都分左手、右手，可以設定成不同動作
 *
 * 只看畫面上最大（最靠近鏡頭）的那隻手。
 * 靜態手勢要比住約 0.4 秒、而且手沒有在移動才算；觸發後要放下手或換手勢才會再觸發。
 */
class GestureControl(context: Context) : Closeable {

    companion object {
        const val MODEL = "gesture_recognizer.task"
        private const val MIN_SCORE = 0.6f
        private const val HOLD_MS = 400L
        private const val COOLDOWN_MS = 1500L
        private const val PINCH_ENTER_MS = 400L
        private const val PINCH_EXIT_MS = 400L
        private const val SWIPE_WINDOW_MS = 600L
        private const val SWIPE_DIST = 0.28f        // 畫面寬的比例
        private const val SWIPE_COOLDOWN_MS = 1000L
        private const val STILL = 0.04f             // 兩次辨識之間手掌移動少於畫面寬的 4% 才算「比住」
        private const val WIDTH = 320   // 先縮小再辨識，比較快（手部模型輸入本來就只有 192/224）

        /** MediaPipe 內建的手勢 */
        private val BUILT_IN = setOf("Thumb_Up", "Open_Palm", "Victory", "Closed_Fist", "Pointing_Up", "Thumb_Down", "ILoveYou")

        /** 手勢名稱 → 畫面顯示（順序就是設定畫面的順序） */
        val LABELS = linkedMapOf(
            "Thumb_Up" to "👍 讚",
            "Open_Palm" to "✋ 手掌",
            "Victory" to "✌️ 勝利",
            "Closed_Fist" to "✊ 握拳",
            "Pointing_Up" to "☝️ 食指朝上",
            "Thumb_Down" to "👎 倒讚",
            "ILoveYou" to "🤟 我愛你",
            "OK" to "👌 OK",
            "Call" to "🤙 打電話",
            "Rock" to "🤘 搖滾",
            "Three" to "3️⃣ 三根手指",
            "Four" to "4️⃣ 四根手指",
            "SwipeLeft" to "👈 往左揮",
            "SwipeRight" to "👉 往右揮",
            "SwipeUp" to "👆 往上揮",
            "SwipeDown" to "👇 往下揮",
        )
        const val PINCH_LABEL = "🤏 捏合縮放"

        fun handLabel(hand: Char) = if (hand == 'L') "左手" else "右手"
    }

    /**
     * @param triggered 這一幀剛確認的手勢（名稱），hand 是哪一隻手（'L'／'R'）
     * @param current 目前看到的手勢（顯示用，含左右手）
     * @param pinchScale 縮放模式中：兩指距離 ÷ 進入時的距離（不在縮放模式是 null）
     * @param pinchStarted 這一幀剛進入縮放模式
     * @param handVisible 畫面上有手（有手時要每幀辨識，揮手和縮放才跟得上）
     */
    data class Result(
        val triggered: String?, val hand: Char, val current: String?,
        val pinchScale: Float?, val pinchStarted: Boolean, val handVisible: Boolean, val ms: Float,
    )

    /** MediaPipe 的左右手是假設「鏡像畫面」（自拍）；相機原始畫面要對調。手在鏡頭後面比時可以在設定裡再對調。 */
    var swapHands = false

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

    // 靜態手勢
    private var candidate: String? = null
    private var candidateSince = 0L
    private var lastFired: String? = null
    private var lastFiredAt = 0L

    // 揮手：手掌中心的軌跡（x、y 都以畫面寬為單位）
    private val trail = ArrayDeque<FloatArray>()   // [t, x, y]
    private var lastSwipeAt = 0L
    private var prevX = Float.NaN
    private var prevY = Float.NaN

    // 縮放模式
    private var pinchSince = 0L
    private var pinchActive = false
    private var pinchD0 = 0f
    private var pinchLostSince = 0L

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
        val now = SystemClock.elapsedRealtime()
        val ms = { (System.nanoTime() - t0) / 1e6f }

        // ---- 最大的那隻手 ----
        val aspect = h.toFloat() / WIDTH   // y 換成「畫面寬」單位
        var best = -1
        var bestArea = 0f
        r.landmarks().forEachIndexed { i, lm ->
            val xs = lm.map { it.x() }; val ys = lm.map { it.y() * aspect }
            val area = (xs.max() - xs.min()) * (ys.max() - ys.min())
            if (area > bestArea) { bestArea = area; best = i }
        }
        if (best < 0) {
            resetHand()
            return Result(null, 'R', null, null, false, false, ms())
        }
        val lm = r.landmarks()[best]
        val mpHand = r.handedness().getOrNull(best)?.firstOrNull()?.categoryName()
        val hand = if ((mpHand == "Left") != swapHands) 'R' else 'L'
        val px = FloatArray(21) { lm[it].x() }
        val py = FloatArray(21) { lm[it].y() * aspect }

        val builtIn = r.gestures().getOrNull(best)?.firstOrNull()
            ?.takeIf { it.categoryName() in BUILT_IN && it.score() >= MIN_SCORE }?.categoryName()
        val custom = classify(px, py)
        // 關節點判斷出的形狀比較明確時優先（內建模型只有 7 類，常把 OK、搖滾等歸到最像的那類）
        val shape = custom ?: builtIn

        // 手掌中心（手腕＋四個指根）
        val cx = (px[0] + px[5] + px[9] + px[13] + px[17]) / 5f
        val cy = (py[0] + py[5] + py[9] + py[13] + py[17]) / 5f
        val still = prevX.isNaN() || hypot(cx - prevX, cy - prevY) < STILL
        prevX = cx; prevY = cy

        // ---- 縮放模式（🤏）----
        val hs = handSize(px, py)
        var pinchStarted = false
        if (shape == "Pinch") {
            pinchLostSince = 0L
            if (!pinchActive) {
                if (pinchSince == 0L || !still) pinchSince = now
                if (now - pinchSince >= PINCH_ENTER_MS) {
                    pinchActive = true; pinchStarted = true
                    pinchD0 = (dist(px, py, 4, 8) / hs).coerceAtLeast(0.15f)
                }
            }
        } else {
            pinchSince = 0L
            if (pinchActive) {
                if (pinchLostSince == 0L) pinchLostSince = now
                if (now - pinchLostSince >= PINCH_EXIT_MS) pinchActive = false
            }
        }
        if (pinchActive) {
            trail.clear(); candidate = null
            val ratio = if (shape == "Pinch") (dist(px, py, 4, 8) / hs).coerceAtLeast(0.15f) / pinchD0 else null
            return Result(null, hand, PINCH_LABEL, ratio ?: Float.NaN, pinchStarted, true, ms())
        }

        // ---- 揮手 ----
        trail.addLast(floatArrayOf(now.toFloat(), cx, cy))
        while (trail.isNotEmpty() && now - trail.first()[0] > SWIPE_WINDOW_MS) trail.removeFirst()
        if (now - lastSwipeAt >= SWIPE_COOLDOWN_MS && trail.size >= 3) {
            val first = trail.first()
            val dx = cx - first[1]
            val dy = cy - first[2]
            // 面對鏡頭的人往「自己的右邊」揮，在原始畫面上是往左
            val swipe = when {
                abs(dx) > SWIPE_DIST && abs(dx) > 2 * abs(dy) -> if (dx < 0) "SwipeRight" else "SwipeLeft"
                abs(dy) > SWIPE_DIST && abs(dy) > 2 * abs(dx) -> if (dy < 0) "SwipeUp" else "SwipeDown"
                else -> null
            }
            if (swipe != null) {
                lastSwipeAt = now; trail.clear(); candidate = null; lastFired = null
                return Result(swipe, hand, "${handLabel(hand)} ${LABELS[swipe]}", null, false, true, ms())
            }
        }

        // ---- 靜態手勢 ----
        val shown = shape?.takeIf { it != "Pinch" }
        if (shown == null) {
            candidate = null
            if (shape == null) lastFired = null   // 手放鬆了，下次同一個手勢可以再觸發
        } else if (shown != candidate || !still) {
            candidate = shown; candidateSince = now
        }
        var fired: String? = null
        if (shown != null && shown == candidate && now - candidateSince >= HOLD_MS &&
            shown != lastFired && now - lastFiredAt >= COOLDOWN_MS
        ) {
            fired = shown; lastFired = shown; lastFiredAt = now
        }
        val current = shape?.let { if (it == "Pinch") "${handLabel(hand)} $PINCH_LABEL（比住進入）" else "${handLabel(hand)} ${LABELS[it]}" }
        return Result(fired, hand, current, null, false, true, ms())
    }

    private fun resetHand() {
        candidate = null; lastFired = null
        trail.clear(); prevX = Float.NaN; prevY = Float.NaN
        pinchSince = 0L
        if (pinchActive) pinchActive = false
    }

    // ---- 用關節點判斷手型 ----
    // 關節點：0 手腕；拇指 1-4；食指 5-8；中指 9-12；無名指 13-16；小指 17-20（每指：指根、PIP、DIP、指尖）

    private fun dist(px: FloatArray, py: FloatArray, a: Int, b: Int) = hypot(px[a] - px[b], py[a] - py[b])

    /** 手的大小：手腕到中指根，用來把距離正規化（手離鏡頭遠近不影響） */
    private fun handSize(px: FloatArray, py: FloatArray) = dist(px, py, 0, 9).coerceAtLeast(1e-4f)

    /** 1 伸直、0 彎起、-1 看不清楚 */
    private fun finger(px: FloatArray, py: FloatArray, tip: Int, pip: Int): Int {
        val t = dist(px, py, tip, 0)
        val p = dist(px, py, pip, 0)
        return when {
            t > p * 1.15f -> 1
            t < p * 1.0f -> 0
            else -> -1
        }
    }

    private fun thumb(px: FloatArray, py: FloatArray, hs: Float): Int {
        val awayFromIndex = dist(px, py, 4, 5) / hs
        val outward = dist(px, py, 4, 17) > dist(px, py, 3, 17) * 1.05f
        return when {
            outward && awayFromIndex > 0.5f -> 1
            !outward || awayFromIndex < 0.35f -> 0
            else -> -1
        }
    }

    /** 自己判斷的手型（OK、Call、Rock、Three、Four、Pinch），判斷不出來是 null */
    private fun classify(px: FloatArray, py: FloatArray): String? {
        val hs = handSize(px, py)
        val th = thumb(px, py, hs)
        val ix = finger(px, py, 8, 6)
        val md = finger(px, py, 12, 10)
        val rg = finger(px, py, 16, 14)
        val pk = finger(px, py, 20, 18)
        val touch = dist(px, py, 4, 8) / hs < 0.3f
        val threeFolded = md == 0 && rg == 0 && pk == 0
        return when {
            touch && md == 1 && rg == 1 && pk == 1 -> "OK"
            // 食指不能完全彎起（握拳時拇指尖也會靠近食指尖）
            threeFolded && ix != 0 && ((ix == 1 && th == 1) || touch) -> "Pinch"
            th == 1 && pk == 1 && ix == 0 && md == 0 && rg == 0 -> "Call"
            th == 0 && ix == 1 && pk == 1 && md == 0 && rg == 0 -> "Rock"
            th != -1 && ix != -1 && md != -1 && rg != -1 && pk != -1 -> {
                val n = th + ix + md + rg + pk
                when {
                    n == 4 && th == 0 -> "Four"
                    n == 3 && pk == 0 && ix == 1 && md == 1 -> "Three"   // 拇指＋食指＋中指，或食指＋中指＋無名指
                    else -> null
                }
            }
            else -> null
        }
    }

    override fun close() {
        recognizer.close()
        small?.recycle(); small = null
    }
}
