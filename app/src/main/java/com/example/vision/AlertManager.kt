package com.example.vision

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 警報：陌生人出現、刀或剪刀出現。
 *
 * - 每個物體 / 每張臉只警報一次（看追蹤 ID）
 * - 同一種警報 10 秒內不重複，避免一直響
 * - 震動、聲音、拍照存證都可以在設定裡開關
 */
class AlertManager(private val context: Context, private val settings: Settings) {

    companion object {
        private const val TAG = "AlertManager"
        private const val COOLDOWN_MS = 10_000L
        private val DANGER = setOf(Labels.KNIFE, Labels.SCISSORS)
    }

    /** 要顯示在畫面上的警報文字（UI 執行緒處理） */
    var onAlert: ((String) -> Unit)? = null

    /** 手勢「手掌」可以暫停警報（陌生人、危險物品）到這個時間（elapsedRealtime） */
    @Volatile var pausedUntil = 0L
    val paused: Boolean get() = SystemClock.elapsedRealtime() < pausedUntil

    private val lastAlert = HashMap<String, Long>()
    private val alertedFaces = HashSet<Int>()
    private var tone: ToneGenerator? = null

    /**
     * 每幀呼叫（分析執行緒）。
     * @param frame/rotation 拍照存證用
     */
    fun check(
        objects: List<TrackedObject>, faces: List<FaceLabel>,
        frame: Bitmap, rotationDegrees: Int,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now < pausedUntil) {
            alertedFaces.retainAll(faces.map { it.trackId }.toSet())
            return
        }

        if (settings.dangerAlert) {
            val danger = objects.filter { it.isNew && it.cls in DANGER }
            if (danger.isNotEmpty()) {
                val names = danger.map { Labels.NAMES[it.cls] }.distinct().joinToString("、")
                fire("danger", "⚠️ 偵測到$names", now)
            }
        }

        if (settings.strangerAlert) {
            val strangers = faces.filter {
                it.state == FaceLabel.State.STRANGER && it.confirmedStranger && it.trackId !in alertedFaces
            }
            if (strangers.isNotEmpty()) {
                strangers.forEach { alertedFaces.add(it.trackId) }
                if (fire("stranger", "⚠️ 陌生人出現（${strangers.size} 位）", now) && settings.strangerPhoto) {
                    savePhoto(frame, rotationDegrees)
                }
            }
        }
        // 只記得畫面上還在的臉
        val visible = faces.map { it.trackId }.toSet()
        alertedFaces.retainAll(visible)
    }

    /** 找東西：找到時通知（不受警報開關影響，但遵守震動、聲音設定） */
    fun found(message: String) {
        lastAlert.remove("found")   // 每次搜尋都要通知，不套用冷卻
        fire("found", message, SystemClock.elapsedRealtime())
    }

    /** 聲音警報（聲音執行緒呼叫）：同一種聲音 30 秒內只警報一次；手勢暫停警報時不發 */
    /** 居家機器人的事件（跌倒、火焰、檢查點…）：每種事件有自己的冷卻時間 */
    @Synchronized fun event(key: String, message: String, cooldown: Long): Boolean =
        fire("event_$key", message, SystemClock.elapsedRealtime(), cooldown = cooldown)

    @Synchronized fun sound(key: String, message: String) {
        val now = SystemClock.elapsedRealtime()
        if (now < pausedUntil) return
        fire("sound_$key", message, now, cooldown = 30_000L)
    }

    /** @return 是否真的發出警報（冷卻中就不發） */
    @Synchronized private fun fire(kind: String, message: String, now: Long, cooldown: Long = COOLDOWN_MS): Boolean {
        val last = lastAlert[kind]
        if (last != null && now - last < cooldown) return false
        lastAlert[kind] = now
        if (settings.vibrate) vibrate()
        if (settings.sound) beep()
        onAlert?.invoke(message)
        return true
    }

    private fun vibrate() {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 120, 250), -1))
    }

    private fun beep() {
        try {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90).also { tone = it }
            t.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
        } catch (e: RuntimeException) {
            Log.w(TAG, "無法播放提示音", e)
        }
    }

    /**
     * 存照片（陌生人存證、手勢拍照），轉正後存成 JPEG。
     * Android 10 以上存到相簿「Pictures/VisionApp」；舊版存在 App 專屬資料夾（不需要額外權限）。
     */
    fun savePhoto(frame: Bitmap, rotationDegrees: Int, prefix: String = "stranger"): Boolean {
        try {
            val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val upright = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, m, true)
            val name = prefix + "_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/VisionApp")
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                context.contentResolver.openOutputStream(uri)?.use {
                    upright.compress(Bitmap.CompressFormat.JPEG, 90, it)
                }
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: return false
                File(dir, name).outputStream().use { upright.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            }
            upright.recycle()
            Log.i(TAG, "已存照片 $name")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "存照片失敗", e)
            return false
        }
    }

    fun close() {
        tone?.release()
        tone = null
    }
}
