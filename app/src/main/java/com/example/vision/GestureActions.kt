package com.example.vision

import android.content.Context

/** 手勢可以做的事 */
enum class GestureAction(val label: String) {
    NONE("不做事"),
    DESCRIBE("唸出畫面上看到什麼"),
    PAUSE_ALERTS("暫停警報 10 分鐘／恢復"),
    PHOTO("拍照"),
    STOP("停止語音、取消找東西"),
    RECENT("唸出最近看到的 3 樣東西"),
    RECORD("開始／停止錄影"),
    ZOOM_STEP("縮放 1×→2×→4×→1×"),
    ZOOM_IN("放大一段"),
    ZOOM_OUT("縮小一段"),
    ZOOM_RESET("縮放回到 1×"),
    BRIGHTER("調亮一點（曝光 +1）"),
    DARKER("調暗一點（曝光 −1）"),
    EXPOSURE_RESET("亮度回到自動（曝光 0）"),
    FLIP("切換前後鏡頭"),
    TIME("唸出現在時間"),
    BATTERY("唸出電量"),
    CALL_FAMILY("通知家人過來（推播只送文字）"),
    VOICE_TOGGLE("開／關語音播報"),
    QUEUE_NEXT("叫下一號（商店排隊叫號）"),
}

/**
 * 每個手勢（分左右手）要做什麼。使用者可以在設定裡改，沒改的用預設。
 * 預設：右手和以前一樣；左手大致相同，只有 👍 改成唸時間、✌️ 改成錄影（示範左右手不同）。
 */
class GestureMap(context: Context) {

    private val prefs = context.getSharedPreferences("gesture_map", Context.MODE_PRIVATE)

    fun get(gesture: String, hand: Char): GestureAction =
        prefs.getString(key(gesture, hand), null)?.let { runCatching { GestureAction.valueOf(it) }.getOrNull() }
            ?: default(gesture, hand)

    fun set(gesture: String, hand: Char, action: GestureAction) {
        prefs.edit().putString(key(gesture, hand), action.name).apply()
    }

    fun reset() = prefs.edit().clear().apply()

    private fun key(gesture: String, hand: Char) = "$hand:$gesture"

    companion object {
        fun default(gesture: String, hand: Char): GestureAction {
            if (hand == 'L') when (gesture) {
                "Thumb_Up" -> return GestureAction.TIME
                "Victory" -> return GestureAction.RECORD
            }
            return when (gesture) {
                "Thumb_Up" -> GestureAction.DESCRIBE
                "Open_Palm" -> GestureAction.PAUSE_ALERTS
                "Victory" -> GestureAction.PHOTO
                "Closed_Fist" -> GestureAction.STOP
                "Pointing_Up" -> GestureAction.RECENT
                "Thumb_Down" -> GestureAction.ZOOM_STEP
                "ILoveYou" -> GestureAction.RECORD
                "OK" -> GestureAction.ZOOM_RESET
                "Call" -> GestureAction.CALL_FAMILY
                "Rock" -> GestureAction.VOICE_TOGGLE
                "Three" -> GestureAction.TIME
                "Four" -> GestureAction.BATTERY
                "SwipeLeft", "SwipeRight" -> GestureAction.FLIP
                "SwipeUp" -> GestureAction.ZOOM_IN
                "SwipeDown" -> GestureAction.ZOOM_OUT
                else -> GestureAction.NONE
            }
        }
    }
}
