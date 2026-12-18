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
