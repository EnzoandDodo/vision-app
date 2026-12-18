package com.example.vision

import android.content.Context

/** 使用者設定（存在手機上）。 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var strangerAlert: Boolean
        get() = prefs.getBoolean("stranger_alert", true)
        set(v) = prefs.edit().putBoolean("stranger_alert", v).apply()

    var dangerAlert: Boolean
        get() = prefs.getBoolean("danger_alert", true)
        set(v) = prefs.edit().putBoolean("danger_alert", v).apply()

    var vibrate: Boolean
        get() = prefs.getBoolean("vibrate", true)
        set(v) = prefs.edit().putBoolean("vibrate", v).apply()

    var sound: Boolean
        get() = prefs.getBoolean("sound", false)
        set(v) = prefs.edit().putBoolean("sound", v).apply()

    /** 陌生人出現時拍照存證（預設關閉；照片只存在這支手機） */
    var strangerPhoto: Boolean
        get() = prefs.getBoolean("stranger_photo", false)
        set(v) = prefs.edit().putBoolean("stranger_photo", v).apply()

    /** 省電模式：最多每秒 15 幀 */
    var powerSave: Boolean
        get() = prefs.getBoolean("power_save", false)
        set(v) = prefs.edit().putBoolean("power_save", v).apply()

    /** 閒置降速：畫面上沒東西 5 秒後降到每秒 5 幀 */
    var idleSlowdown: Boolean
        get() = prefs.getBoolean("idle_slowdown", true)
        set(v) = prefs.edit().putBoolean("idle_slowdown", v).apply()

    var showStats: Boolean
        get() = prefs.getBoolean("show_stats", true)
        set(v) = prefs.edit().putBoolean("show_stats", v).apply()
}

/** P6 以後的設定 */
class MoreSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 離開 App 後繼續在背景監看 */
    var background: Boolean
        get() = prefs.getBoolean("background", false)
        set(v) = prefs.edit().putBoolean("background", v).apply()

    /** 推播到家人手機（ntfy）。預設關閉；只傳文字，不傳照片 */
    var pushEnabled: Boolean
        get() = prefs.getBoolean("push_enabled", false)
        set(v) = prefs.edit().putBoolean("push_enabled", v).apply()

    var pushServer: String
        get() = prefs.getString("push_server", "https://ntfy.sh") ?: "https://ntfy.sh"
        set(v) = prefs.edit().putString("push_server", v.trim().trimEnd('/')).apply()

    /** 頻道名稱：等於密碼，知道的人都能收到通知，所以預設產生一個隨機的 */
    var pushTopic: String
        get() = prefs.getString("push_topic", null) ?: newTopic().also { pushTopic = it }
        set(v) = prefs.edit().putString("push_topic", v.trim()).apply()

    /** 目前位置（機器人用廣播設定，或手動填） */
    var location: String
        get() = prefs.getString("location", "") ?: ""
        set(v) = prefs.edit().putString("location", v.trim()).apply()

    private fun newTopic(): String {
        val rnd = java.security.SecureRandom()
        val chars = "abcdefghijkmnpqrstuvwxyz23456789"
        return "vision-" + (1..16).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }
}
