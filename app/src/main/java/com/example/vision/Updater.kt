package com.example.vision

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 檢查更新：到公開的 GitHub repo（[BuildConfig.UPDATE_REPO]）看最新版本，
 * 有新版就下載 APK、交給系統安裝程式（使用者要按「安裝」確認）。
 *
 * - 只連 api.github.com 和 GitHub 的下載伺服器，不傳任何個人資料
 * - 每一版都用同一把金鑰簽章，系統才允許覆蓋安裝；金鑰不同時系統會拒絕，不會被換成別人的 App
 */
class Updater(private val context: Context) {

    companion object {
        private const val TAG = "Updater"
        private const val PREFS = "updater"
        private const val CHECK_EVERY_MS = 60 * 60_000L   // 自動檢查：最多每小時一次
        private const val TIMEOUT_MS = 15_000
    }

    data class Release(val versionCode: Long, val title: String, val notes: String, val apkUrl: String, val size: Long)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    val currentVersion: Long = PackageInfoCompat.getLongVersionCode(
        context.packageManager.getPackageInfo(context.packageName, 0),
    )

    /** 自動檢查更新（設定裡可關） */
    var autoCheck: Boolean
        get() = prefs.getBoolean("auto", true)
        set(v) = prefs.edit().putBoolean("auto", v).apply()

    /** 使用者按「略過這版」的版本 */
    var skipped: Long
        get() = prefs.getLong("skipped", 0)
        set(v) = prefs.edit().putLong("skipped", v).apply()

    /** 上次查到、還沒裝的新版本（存起來：沒網路時開 App 也看得到更新提醒） */
    var known: Release?
        get() {
            val v = prefs.getLong("k_ver", 0)
            if (v <= currentVersion) return null
            return Release(v, prefs.getString("k_title", "") ?: "", prefs.getString("k_notes", "") ?: "",
                prefs.getString("k_url", "") ?: "", prefs.getLong("k_size", 0))
        }
        set(r) {
            val e = prefs.edit()
            if (r == null) e.remove("k_ver") else e.putLong("k_ver", r.versionCode).putString("k_title", r.title)
                .putString("k_notes", r.notes).putString("k_url", r.apkUrl).putLong("k_size", r.size)
            e.apply()
        }

    /** 已經自動跳出過更新視窗的版本（同一版只自動跳一次，之後用橫幅提醒） */
    var prompted: Long
        get() = prefs.getLong("prompted", 0)
        set(v) = prefs.edit().putLong("prompted", v).apply()

    /** 開 App 時呼叫：距離上次檢查夠久才真的檢查 */
    fun shouldAutoCheck(): Boolean =
        autoCheck && System.currentTimeMillis() - prefs.getLong("last", 0) > CHECK_EVERY_MS

    /**
     * 查最新版本（背景執行緒），結果回到 UI 執行緒。
     * @param done (新版本或 null, 錯誤訊息或 null)
     */
    fun check(done: (Release?, String?) -> Unit) {
        io.execute {
            val result = try {
                prefs.edit().putLong("last", System.currentTimeMillis()).apply()
                val conn = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                val code = conn.responseCode
                if (code == 404) {
                    Pair(null, null)   // 還沒有任何發佈
                } else if (code != 200) {
                    Pair(null, "伺服器回應 $code")
                } else {
                    val js = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val version = js.getString("tag_name").removePrefix("v").toLong()
                    val assets = js.getJSONArray("assets")
                    var apk: JSONObject? = null
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.getString("name").endsWith(".apk")) apk = a
                    }
                    if (apk == null || version <= currentVersion) Pair(null, null)
                    else Pair(
                        Release(version, js.optString("name", "v$version"), js.optString("body", ""),
                            apk.getString("browser_download_url"), apk.getLong("size")),
                        null,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "檢查更新失敗", e)
                Pair(null, e.message ?: e.javaClass.simpleName)
            }
            if (result.second == null) known = result.first   // 查成功才更新記錄（查不到網路就保留上次的）
            main.post { done(result.first, result.second) }
        }
    }

    /**
     * 下載 APK（背景執行緒）。
     * @param progress 0..100，在 UI 執行緒呼叫
     * @param done 下載好的檔案或 null、錯誤訊息
     */
    fun download(r: Release, progress: (Int) -> Unit, done: (File?, String?) -> Unit) {
        io.execute {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "VisionApp-${r.versionCode}.apk")
            val err = try {
                val conn = URL(r.apkUrl).openConnection() as HttpURLConnection   // 會自動跟著轉址到下載伺服器
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                if (conn.responseCode != 200) throw IllegalStateException("下載失敗（${conn.responseCode}）")
                var got = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            val pct = (got * 100 / r.size.coerceAtLeast(1)).toInt()
                            if (pct != lastPct) { lastPct = pct; main.post { progress(pct) } }
                        }
                    }
                }
                if (got != r.size) throw IllegalStateException("檔案不完整（$got / ${r.size}）")
                checkApk(file, r.versionCode)
                null
            } catch (e: Exception) {
                Log.w(TAG, "下載更新失敗", e)
                file.delete()
                e.message ?: e.javaClass.simpleName
            }
            main.post { done(if (err == null) file else null, err) }
        }
    }

    /** 確認下載的是這個 App 的新版本 */
    private fun checkApk(file: File, expected: Long) {
        val info = context.packageManager.getPackageArchiveInfo(file.path, 0)
            ?: throw IllegalStateException("不是有效的 APK")
        if (info.packageName != context.packageName) throw IllegalStateException("APK 不是這個 App")
        val v = PackageInfoCompat.getLongVersionCode(info)
        if (v != expected) throw IllegalStateException("版本不符（$v）")
    }

    /** 使用者要先允許這個 App 安裝其他 App（只要允許一次） */
    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(): Intent =
        Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /** 交給系統安裝程式 */
    fun installIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
