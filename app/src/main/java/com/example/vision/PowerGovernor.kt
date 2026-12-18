package com.example.vision

import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * 決定這一幀要不要處理，用來省電、降溫。相機預覽不受影響，永遠流暢。
 *
 * 規則（取最嚴格的）：
 * - 手機過熱（系統回報「中等」以上）→ 每秒最多 10 幀；「嚴重」以上 → 每秒 4 幀
 * - 省電模式 → 每秒最多 15 幀
 * - 閒置（5 秒沒看到任何東西）→ 每秒 5 幀，一看到東西馬上恢復全速
 */
class PowerGovernor(context: Context, private val settings: Settings) {

    companion object {
        private const val IDLE_AFTER_MS = 5_000L
    }

    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var lastProcessed = 0L
    private var lastActivity = 0L
    private var thermalCache = 0
    private var thermalCheckedAt = 0L

    /** 目前的模式說明（顯示用） */
    var mode = "全速"
        private set

    fun shouldProcess(now: Long): Boolean {
        var maxFps = Float.MAX_VALUE
        val reasons = ArrayList<String>()

        val thermal = thermalStatus(now)
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) { maxFps = 4f; reasons.add("過熱") }
        else if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) { maxFps = 10f; reasons.add("偏熱") }
        if (settings.powerSave && maxFps > 15f) { maxFps = 15f; reasons.add("省電") }
        if (settings.idleSlowdown && lastActivity > 0 && now - lastActivity > IDLE_AFTER_MS && maxFps > 5f) {
            maxFps = 5f; reasons.add("閒置")
        }
        mode = if (reasons.isEmpty()) "全速" else reasons.joinToString("+") + " ≤%.0f fps".format(maxFps)

        if (maxFps != Float.MAX_VALUE && now - lastProcessed < 1000f / maxFps) return false
        lastProcessed = now
        if (lastActivity == 0L) lastActivity = now
        return true
    }

    /** 有看到東西時呼叫，結束閒置模式。 */
    fun reportActivity(now: Long) { lastActivity = now }

    private fun thermalStatus(now: Long): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        if (now - thermalCheckedAt > 2000) {
            thermalCache = power.currentThermalStatus
            thermalCheckedAt = now
        }
        return thermalCache
    }
}
