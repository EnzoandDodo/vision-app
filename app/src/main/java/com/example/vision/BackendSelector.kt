package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import kotlin.math.abs
import androidx.core.content.pm.PackageInfoCompat

/**
 * 啟動時實測每個硬體設定，選最快的，並記住結果（下次開啟不用再測）。
 *
 * 防當機：測某個設定前先記下「正在測 X」。如果 App 因為那個設定的驅動程式
 * 直接閃退，下次啟動會看到這個記號，把 X 列入黑名單，不再嘗試。
 *
 * 防算錯：有些手機的 GPU / NPU 驅動不會報錯，但算出來的結果是錯的。
 * 每個設定都用同一張相機畫面跑一次，框的位置要和 CPU 的結果一致（平均差 < [MAX_BOX_DIFF]）。
 * 電腦上實測：正常的 FP16、完全 INT8 和 CPU 差 0.004～0.02；算錯（等於亂猜）差 0.07 以上。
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
        private const val MAX_BOX_DIFF = 0.04f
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
    fun usable(): List<Backend> = Backend.entries.filter {
        // NNAPI 在 Android 9 以前太陽春，常常比 CPU 還慢
        it.name !in bad() && (!it.nnapi || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
    }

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
     * @param frame/rotation 目前的相機畫面，用來比對結果是否正確
     * @param progress 顯示目前在測哪一個
     */
    fun benchmarkAll(frame: Bitmap, rotation: Int, progress: (String) -> Unit): Detector {
        var best: Detector? = null
        var bestScore = Float.MAX_VALUE
        var reference: FloatArray? = null   // CPU 的框座標輸出
        val lines = ArrayList<String>()
        for (b in usable()) {
            if (!b.isCpu && reference == null) {
                lines.add("${b.label}：略過（沒有 CPU 結果可以比對）")
                continue
            }
            progress("測速中：${b.label}…")
            val d = try {
                open(b)
            } catch (e: Throwable) {
                Log.w(TAG, "${b.label} 無法使用", e)
                markBad(b)
                lines.add("${b.label}：不支援")
                continue
            }
            var diff = 0f
            val ms = try {
                prefs.edit().putString(KEY_PENDING, b.name).commit()
                d.detect(frame, rotation)
                val boxes = d.boxOutput()
                val ref = reference
                if (ref == null) reference = boxes else diff = meanDiff(boxes, ref)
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
            if (diff > MAX_BOX_DIFF) {
                Log.w(TAG, "${b.label} 結果不正確（差 $diff）")
                markBad(b)
                d.close()
                lines.add("%s：結果不正確（差 %.3f）".format(b.label, diff))
                continue
            }
            lines.add("%s：%.1f ms%s".format(b.label, ms, if (b.gain > 1f) "（要快 ${((b.gain - 1) * 100).toInt()}% 以上才選）" else ""))
            // 精度較低的設定要快到一定程度才選
            val score = ms * b.gain
            if (score < bestScore) {
                best?.close()
                best = d
                bestScore = score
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

    private fun meanDiff(a: FloatArray, b: FloatArray): Float {
        var sum = 0.0
        for (i in a.indices) sum += abs(a[i] - b[i])
        return (sum / a.size).toFloat()
    }
}
