package com.example.vision

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 通知：
 * 1. 這支手機的系統通知（背景執行時也看得到）
 * 2. 推播到家人手機（選用）：用 ntfy（免費、開源，可自架伺服器）。
 *    家人在手機安裝 ntfy App，訂閱同一個頻道名稱即可。只傳文字，不傳照片。
 *    注意：用公開伺服器 ntfy.sh 時，訊息會經過它的伺服器；頻道名稱等於密碼，不要外流。
 */
class Notifier(private val context: Context, private val more: MoreSettings) {

    companion object {
        private const val TAG = "Notifier"
        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_SERVICE = "service"
        private var nextId = 1000

        fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ALERTS, "警報", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "陌生人、危險物品、找到東西" }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_SERVICE, "背景監看", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "背景執行中的常駐通知" }
            )
        }
    }

    private val net = Executors.newSingleThreadExecutor()

    /** @param localNotification 是否發這支手機的系統通知（畫面開著時不用，避免重複） */
    fun alert(message: String, localNotification: Boolean = true) {
        if (localNotification) local(message)
        if (more.pushEnabled) push("VisionApp 警報", message)
    }

    private fun local(message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("VisionApp")
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(nextId++, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "沒有通知權限", e)
        }
    }

    /** 送到 ntfy。@param done 結果回報（測試按鈕用），在背景執行緒呼叫 */
    fun push(title: String, message: String, done: ((Boolean, String) -> Unit)? = null, tags: String = "warning") {
        val server = more.pushServer
        val topic = more.pushTopic
        net.execute {
            try {
                // 標題等參數放在網址上（ntfy 支援），中文才不會亂碼
                val q = "?title=" + java.net.URLEncoder.encode(title, "UTF-8") +
                    "&priority=high&tags=" + tags
                val conn = URL("$server/$topic$q").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                conn.outputStream.use { it.write(message.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                done?.invoke(code in 200..299, "HTTP $code")
            } catch (e: Exception) {
                Log.w(TAG, "推播失敗", e)
                done?.invoke(false, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun close() = net.shutdown()
}
