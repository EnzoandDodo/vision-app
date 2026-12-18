package com.example.vision

import android.content.Context
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat

/**
 * 啟動時實測每個硬體設定，選最快的，並記住結果（下次開啟不用再測）。
 *
 * 防當機：測某個設定前先記下「正在測 X」。如果 App 因為那個設定的驅動程式
 * 直接閃退，下次啟動會看到這個記號，把 X 列入黑名單，不再嘗試。
 */
class BackendSelector(private val context: Context) {

    companion object {
        private const val TAG = "BackendSelector"
        private const val PREFS = "backend"
        private const val KEY_PENDING = "pending"
        private const val KEY_BAD = "bad"
        private const val KEY_CHOSEN = "chosen"
        private const val KEY_RESULTS = "results"
        private const val KEY_VERSION = "version"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val appVersion: Long = PackageInfoCompat.getLongVersionCode(
        context.packageManager.getPackageInfo(context.packageName, 0),
    )

    init {
        // App 更新後，驅動相容性和速度可能不同，重新測
        if (prefs.getLong(KEY_VERSION, -1) != appVersion) {
            prefs.edit().clear().putLong(KEY_VERSION, appVersion).commit()
        }
        // 上次測到一半閃退 → 該設定列入黑名單
        prefs.getString(KEY_PENDING, null)?.let { crashed ->
            Log.w(TAG, "上次測 $crashed 時閃退，之後跳過")
            prefs.edit().putStringSet(KEY_BAD, bad() + crashed).remove(KEY_PENDING).commit()
        }
    }

    private fun bad(): Set<String> = prefs.getStringSet(KEY_BAD, emptySet()) ?: emptySet()

    /** 可用的設定（排除會閃退或建立失敗的）。 */
    fun usable(): List<Backend> = Backend.entries.filter { it.name !in bad() }

    /** 上次的測速結果文字，沒測過回傳 null。 */
    val lastResults: String? get() = prefs.getString(KEY_RESULTS, null)

    /** 已記住的選擇；沒有就回傳 null（需要測速）。 */
    fun saved(): Backend? = prefs.getString(KEY_CHOSEN, null)
        ?.let { name -> Backend.entries.firstOrNull { it.name == name } }
        ?.takeIf { it.name !in bad() }

    /** 使用者手動指定。 */
    fun choose(b: Backend) {
        prefs.edit().putString(KEY_CHOSEN, b.name).apply()
    }

    /** 建立失敗的設定記入黑名單。 */
    fun markBad(b: Backend) {
        prefs.edit().putStringSet(KEY_BAD, bad() + b.name).commit()
    }

    /** 建立 Detector；過程中若閃退，下次會跳過這個設定。 */
    fun open(b: Backend): Detector {
        prefs.edit().putString(KEY_PENDING, b.name).commit()
        try {
            return Detector(context, b)
        } finally {
            prefs.edit().remove(KEY_PENDING).commit()
        }
    }

    /**
     * 逐一實測，回傳最快的 Detector（已開啟，可直接用）。
     * @param progress 顯示目前在測哪一個
     */
    fun benchmarkAll(progress: (String) -> Unit): Detector {
        var best: Detector? = null
        var bestMs = Float.MAX_VALUE
        val lines = ArrayList<String>()
        for (b in usable()) {
            progress("測速中：${b.label}…")
            val d = try {
                open(b)
            } catch (e: Throwable) {
                Log.w(TAG, "${b.label} 無法使用", e)
                markBad(b)
                lines.add("${b.label}：不支援")
                continue
            }
            val ms = try {
                prefs.edit().putString(KEY_PENDING, b.name).commit()
                d.benchmark()
            } catch (e: Throwable) {
                Log.w(TAG, "${b.label} 執行失敗", e)
                markBad(b)
                d.close()
                lines.add("${b.label}：失敗")
                continue
            } finally {
                prefs.edit().remove(KEY_PENDING).commit()
            }
            lines.add("%s：%.1f ms".format(b.label, ms))
            if (ms < bestMs) {
                best?.close()
                best = d
                bestMs = ms
            } else {
                d.close()
            }
        }
        val chosen = best ?: throw IllegalStateException("沒有可用的硬體設定")
        val summary = "測速結果（推論中位數）\n" + lines.joinToString("\n") +
            "\n→ 使用 ${chosen.backend.label}"
        prefs.edit()
            .putString(KEY_CHOSEN, chosen.backend.name)
            .putString(KEY_RESULTS, summary)
            .apply()
        return chosen
    }
}
