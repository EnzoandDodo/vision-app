package com.example.vision

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * 迎賓看板：整個畫面變成店門口的看板（大字歡迎光臨、店名、今日特價輪播、Wi-Fi、QR Code、時間、叫號）。
 * 鏡頭和辨識在後面照常跑：有人靠近就亮起來、用客人的語言歡迎；沒人 1 分鐘就變暗。
 * 左上角小「✕」或返回鍵離開。和網頁版 web/js/sign.js 相同。
 */
class SignBoard(
    private val activity: Activity,
    private val voice: VoiceSettings,
    private val engine: () -> VisionEngine?,
) {
    companion object {
        const val IDLE_MS = 60_000L
        private val WELCOME = linkedMapOf("zh" to "歡迎光臨", "en" to "Welcome", "ja" to "いらっしゃいませ", "ko" to "어서 오세요")

        fun qr(text: String, size: Int = 360): Bitmap? = try {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 1))
            Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).apply {
                for (y in 0 until size) for (x in 0 until size) setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
            }
        } catch (e: Exception) { null }

        /** Wi-Fi QR Code（手機相機掃了直接連線）：特殊字元要加反斜線 */
        fun wifiQr(ssid: String, pass: String): String {
            val esc = { s: String -> s.replace(Regex("""([\\;,:"])"""), """\\$1""") }
            return if (pass.isEmpty()) "WIFI:T:nopass;S:${esc(ssid)};;" else "WIFI:T:WPA;S:${esc(ssid)};P:${esc(pass)};;"
        }
    }

    private var root: FrameLayout? = null
    private lateinit var welcome: TextView
    private lateinit var line: TextView
    private lateinit var queue: TextView
    private lateinit var clock: TextView
    private lateinit var dim: View
    private val handler = Handler(Looper.getMainLooper())
    private var tick = 0
    @Volatile private var lastPersonAt = 0L
    val showing: Boolean get() = root != null

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, activity.resources.displayMetrics)
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun text(size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun show() {
        if (root != null) return
        lastPersonAt = SystemClock.elapsedRealtime()
        val r = FrameLayout(activity).apply { setBackgroundColor(Color.rgb(16, 24, 38)); isClickable = true }
        // 上面：店名、歡迎、輪播、叫號（置中、佔剩下的空間）；下面：QR Code（自己的位置，不會蓋到字）
        val page = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(40), dp(24), dp(8)) }
        if (voice.signName.isNotBlank()) col.addView(text(30f, Color.rgb(255, 214, 10), bold = true).apply { text = voice.signName })
        welcome = text(64f, bold = true).apply { setPadding(0, dp(12), 0, dp(12)) }
        col.addView(welcome)
        line = text(30f, Color.rgb(220, 230, 240))
        col.addView(line)
        queue = text(40f, Color.rgb(120, 200, 255), bold = true).apply { setPadding(0, dp(18), 0, 0) }
        col.addView(queue)
        page.addView(col, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 下方：Wi-Fi、QR Code
        val bottom = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(12), 0, dp(12), dp(16)) }
        fun qrBox(content: String, caption: String) {
            val bmp = qr(content) ?: return
            bottom.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(16), 0, dp(16), 0)
                addView(ImageView(activity).apply { setImageBitmap(bmp) }, LinearLayout.LayoutParams(dp(130), dp(130)))
                addView(text(15f).apply { text = caption; setPadding(0, dp(4), 0, 0) })
            })
        }
        if (voice.signWifi.isNotBlank()) qrBox(wifiQr(voice.signWifi, voice.signWifiPass),
            "📶 Wi-Fi：${voice.signWifi}" + if (voice.signWifiPass.isNotEmpty()) "\n密碼：${voice.signWifiPass}" else "")
        if (voice.signUrl.isNotBlank()) qrBox(voice.signUrl, voice.signUrlLabel.ifBlank { "掃描看更多" })
        if (voice.shopReview && voice.shopReviewUrl.isNotBlank()) qrBox(voice.shopReviewUrl.trim(), "⭐ 幫我們留評論")
        page.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        r.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        clock = text(22f, Color.rgb(170, 180, 195)).apply { setPadding(dp(16), dp(12), dp(16), 0) }
        r.addView(clock, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        dim = View(activity).apply { setBackgroundColor(Color.BLACK); alpha = 0f; isClickable = false }
        r.addView(dim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        r.addView(text(20f, Color.argb(90, 255, 255, 255)).apply {
            text = "✕"; setPadding(dp(16), dp(10), dp(16), dp(10)); setOnClickListener { hide() }
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))

        (activity.window.decorView as ViewGroup).addView(r, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root = r
        @Suppress("DEPRECATION")
        r.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        tick = 0
        update()
    }

    fun hide() {
        val r = root ?: return
        handler.removeCallbacksAndMessages(null)
        (activity.window.decorView as ViewGroup).removeView(r)
        root = null
        brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    /** 分析結果（主執行緒）：畫面上有人就亮起來 */
    fun onFrame(objects: List<TrackedObject>) {
        if (objects.any { it.cls == Labels.PERSON }) {
            val wasIdle = SystemClock.elapsedRealtime() - lastPersonAt > IDLE_MS
            lastPersonAt = SystemClock.elapsedRealtime()
            if (wasIdle && root != null) update(fromFrame = true)
        }
    }

    private fun brightness(v: Float) {
        val lp = activity.window.attributes
        if (lp.screenBrightness != v) { lp.screenBrightness = v; activity.window.attributes = lp }
    }

    private fun update(fromFrame: Boolean = false) {
        if (root == null) return
        val e = engine()
        val idle = voice.signDim && SystemClock.elapsedRealtime() - lastPersonAt > IDLE_MS
        dim.alpha = if (idle) 0.75f else 0f
        brightness(if (idle) 0.05f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        // 歡迎：聽到客人說外語就用他的語言；沒有就四種語言輪流
        val lang = e?.guestLang() ?: "zh"
        welcome.text = if (lang != "zh") WELCOME[lang] else WELCOME.values.elementAt((tick / 4) % WELCOME.size)
        val lines = voice.signText.ifBlank { voice.shopAnnounceText }.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .let { l -> e?.holiday()?.let { h -> listOf("${h.emoji} ${h.zh}") + l } ?: l }
        line.text = if (lines.isEmpty()) "" else lines[(tick / 6) % lines.size]
        line.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
        val q = e?.queue
        if (voice.shopQueue && q != null && (q.called > 0 || q.waiting > 0)) {
            queue.text = (if (q.called > 0) "🎫 請 ${q.called} 號" else "🎫 排隊叫號") + "　等候 ${q.waiting} 位"
            queue.visibility = View.VISIBLE
        } else queue.visibility = View.GONE
        clock.text = java.text.SimpleDateFormat("M/d (E) HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
        if (!fromFrame) {
            tick++
            handler.postDelayed({ update() }, 1_000L)
        }
    }
}
