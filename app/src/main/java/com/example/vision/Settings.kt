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

    /** 速度統計：預設關閉（0.9.33 起；舊版存過的設定也關一次，之後照使用者的選擇） */
    var showStats: Boolean
        get() {
            if (!prefs.getBoolean("stats_off_v1", false)) {
                prefs.edit().putBoolean("show_stats", false).putBoolean("stats_off_v1", true).apply()
            }
            return prefs.getBoolean("show_stats", false)
        }
        set(v) = prefs.edit().putBoolean("show_stats", v).apply()
}

/** P6 以後的設定 */
class MoreSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 離開 App 後繼續在背景監看：預設關閉（舊版打開過的也關一次，之後照使用者的選擇） */
    var background: Boolean
        get() {
            if (!prefs.getBoolean("background_off_v1", false)) {
                prefs.edit().putBoolean("background", false).putBoolean("background_off_v1", true).apply()
            }
            return prefs.getBoolean("background", false)
        }
        set(v) = prefs.edit().putBoolean("background", v).apply()

    /** 同時開前後鏡頭（部分手機才支援；兩個都辨識，比較耗電）。預設關閉 */
    var dualCamera: Boolean
        get() = prefs.getBoolean("dual_camera", false)
        set(v) = prefs.edit().putBoolean("dual_camera", v).apply()

    /** 推播到家人手機（ntfy）。預設關閉；只傳文字，不傳照片 */
    var pushEnabled: Boolean
        get() = prefs.getBoolean("push_enabled", false)
        set(v) = prefs.edit().putBoolean("push_enabled", v).apply()

    var pushServer: String
        get() = prefs.getString("push_server", "https://ntfy.sh") ?: "https://ntfy.sh"
        set(v) = prefs.edit().putString("push_server", v.trim().trimEnd('/')).apply()

    /** 遠端觀看：把鏡頭畫面分享給另一台手機（預設關閉） */
    var shareOn: Boolean
        get() = prefs.getBoolean("share_on", false)
        set(v) = prefs.edit().putBoolean("share_on", v).apply()
    /** 遠端觀看時把這支手機的麥克風（店裡的聲音）也送過去（預設關閉；觀看端按住說話一律可以） */
    var shareAudio: Boolean
        get() = prefs.getBoolean("share_audio", false)
        set(v) = prefs.edit().putBoolean("share_audio", v).apply()
    /** 遠端觀看的配對碼（等於密碼） */
    var shareCode: String
        get() = prefs.getString("share_code", null) ?: RemoteShare.newCode().also { shareCode = it }
        set(v) = prefs.edit().putString("share_code", v).apply()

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

/** P7：語音播報 */
class VoiceSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("voice", true)
        set(v) = prefs.edit().putBoolean("voice", v).apply()

    /** 家人出現時打招呼 */
    var greetFamily: Boolean
        get() = prefs.getBoolean("voice_family", true)
        set(v) = prefs.edit().putBoolean("voice_family", v).apply()

    /** 商店模式：客人來說「歡迎光臨」、離開說「謝謝光臨」（預設關閉） */
    var shopGreet: Boolean
        get() = prefs.getBoolean("voice_shop", false)
        set(v) = prefs.edit().putBoolean("voice_shop", v).apply()

    /** 商店模式：歡迎時分辨先生／小姐（不確定就只說「您好」） */
    var shopGender: Boolean
        get() = prefs.getBoolean("voice_shop_gender", true)
        set(v) = prefs.edit().putBoolean("voice_shop_gender", v).apply()

    /** 商店模式：認得熟客（記住客人的臉，只存在手機，90 天沒來自動刪掉） */
    var shopRegulars: Boolean
        get() = prefs.getBoolean("voice_shop_regulars", true)
        set(v) = prefs.edit().putBoolean("voice_shop_regulars", v).apply()

    /** 商店模式：熟客來店推播給店員（要先在「推播到家人手機」設好 ntfy） */
    var shopNotify: Boolean
        get() = prefs.getBoolean("voice_shop_notify", true)
        set(v) = prefs.edit().putBoolean("voice_shop_notify", v).apply()

    /** 來幾次以上才通知（有取名字的一律通知） */
    var shopNotifyVisits: Int
        get() = prefs.getInt("voice_shop_notify_visits", 3)
        set(v) = prefs.edit().putInt("voice_shop_notify_visits", v).apply()

    /** 推播寫名字（關掉只寫「客人 #12」，名字不經過推播伺服器） */
    var shopNotifyName: Boolean
        get() = prefs.getBoolean("voice_shop_notify_name", true)
        set(v) = prefs.edit().putBoolean("voice_shop_notify_name", v).apply()

    /** 熟客來店時門口手機發出「叮咚」提示音 */
    var shopChime: Boolean
        get() = prefs.getBoolean("voice_shop_chime", true)
        set(v) = prefs.edit().putBoolean("voice_shop_chime", v).apply()

    /** 店家資料（營業時間、價格、特價、Wi-Fi…）：客人問助理就照這個回答 */
    var shopInfo: String
        get() = prefs.getString("voice_shop_info", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_info", v.take(2000)).apply()

    /** 客人說「店員」「結帳」「有人在嗎」→ 叮咚＋推播叫店員 */
    var shopCallStaff: Boolean
        get() = prefs.getBoolean("voice_shop_call_staff", true)
        set(v) = prefs.edit().putBoolean("voice_shop_call_staff", v).apply()

    /** 設定營業時間（打烊報告、打烊後變保全要用） */
    var shopHours: Boolean
        get() = prefs.getBoolean("voice_shop_hours", false)
        set(v) = prefs.edit().putBoolean("voice_shop_hours", v).apply()
    var shopOpen: String
        get() = prefs.getString("voice_shop_open", "09:00") ?: "09:00"
        set(v) = prefs.edit().putString("voice_shop_open", v).apply()
    var shopClose: String
        get() = prefs.getString("voice_shop_close", "21:00") ?: "21:00"
        set(v) = prefs.edit().putString("voice_shop_close", v).apply()
    /** 打烊時推播今天的來客報告 */
    var shopReport: Boolean
        get() = prefs.getBoolean("voice_shop_report", true)
        set(v) = prefs.edit().putBoolean("voice_shop_report", v).apply()
    /** 打烊後自動變保全（不說歡迎光臨、打開陌生人警報），開店時切回來 */
    var shopGuard: Boolean
        get() = prefs.getBoolean("voice_shop_guard", true)
        set(v) = prefs.edit().putBoolean("voice_shop_guard", v).apply()
    /** 上次套用的營業狀態（open／closed；空＝還沒套用過） */
    var shopHoursState: String
        get() = prefs.getString("voice_shop_hours_state", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_hours_state", v).apply()

    /** 外語接待：聽到客人說英語、日語、韓語，就用同樣的語言接待（要打開字幕） */
    var shopForeign: Boolean
        get() = prefs.getBoolean("voice_shop_foreign", true)
        set(v) = prefs.edit().putBoolean("voice_shop_foreign", v).apply()
    /** 歡迎時加說英文「Welcome!」 */
    var shopWelcomeEn: Boolean
        get() = prefs.getBoolean("voice_shop_welcome_en", false)
        set(v) = prefs.edit().putBoolean("voice_shop_welcome_en", v).apply()

    /** 客人都離開時，畫面上多了他們的手機、包包、雨傘… → 提醒客人、推播店員 */
    var shopLeftBehind: Boolean
        get() = prefs.getBoolean("voice_shop_left_behind", true)
        set(v) = prefs.edit().putBoolean("voice_shop_left_behind", v).apply()
    /** 櫃台沒人：有客人、但一段時間沒看到店員（登記的家人）→ 叮咚＋推播 */
    var shopNoStaff: Boolean
        get() = prefs.getBoolean("voice_shop_no_staff", true)
        set(v) = prefs.edit().putBoolean("voice_shop_no_staff", v).apply()
    var shopNoStaffSec: Int
        get() = prefs.getInt("voice_shop_no_staff_sec", 60)
        set(v) = prefs.edit().putInt("voice_shop_no_staff_sec", v).apply()
    /** 定時廣播：有客人時每隔幾分鐘念一句（每行一句，輪流念） */
    var shopAnnounce: Boolean
        get() = prefs.getBoolean("voice_shop_announce", false)
        set(v) = prefs.edit().putBoolean("voice_shop_announce", v).apply()
    var shopAnnounceText: String
        get() = prefs.getString("voice_shop_announce_text", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_announce_text", v.take(1000)).apply()
    var shopAnnounceMin: Int
        get() = prefs.getInt("voice_shop_announce_min", 30)
        set(v) = prefs.edit().putInt("voice_shop_announce_min", v).apply()
    /** 排隊叫號：客人說「我要候位」拿號碼，店員說「叫下一號」叫號 */
    var shopQueue: Boolean
        get() = prefs.getBoolean("voice_shop_queue", false)
        set(v) = prefs.edit().putBoolean("voice_shop_queue", v).apply()
    /** 徘徊提醒：同一個地方一直有人（不是店員）超過幾分鐘 → 推播 */
    var shopLoiter: Boolean
        get() = prefs.getBoolean("voice_shop_loiter", false)
        set(v) = prefs.edit().putBoolean("voice_shop_loiter", v).apply()
    var shopLoiterMin: Int
        get() = prefs.getInt("voice_shop_loiter_min", 5)
        set(v) = prefs.edit().putInt("voice_shop_loiter_min", v).apply()
    /** 徘徊時（營業中）親切地問「需要幫忙嗎？歡迎進來看看」 */
    var shopLoiterSay: Boolean
        get() = prefs.getBoolean("voice_shop_loiter_say", true)
        set(v) = prefs.edit().putBoolean("voice_shop_loiter_say", v).apply()

    /** 店員打卡：登記的家人每天第一次、最後一次被認出 */
    var shopClock: Boolean
        get() = prefs.getBoolean("voice_shop_clock", true)
        set(v) = prefs.edit().putBoolean("voice_shop_clock", v).apply()
    /** 店員上班時推播 */
    var shopClockPush: Boolean
        get() = prefs.getBoolean("voice_shop_clock_push", false)
        set(v) = prefs.edit().putBoolean("voice_shop_clock_push", v).apply()
    /** 客滿人數（0 = 不限） */
    var shopCapacity: Int
        get() = prefs.getInt("voice_shop_capacity", 0)
        set(v) = prefs.edit().putInt("voice_shop_capacity", v).apply()
    /** 寵物入店提醒 */
    var shopPet: Boolean
        get() = prefs.getBoolean("voice_shop_pet", false)
        set(v) = prefs.edit().putBoolean("voice_shop_pet", v).apply()
    /** rule＝提醒規定（推車、籠子），welcome＝歡迎毛小孩 */
    var shopPetMode: String
        get() = prefs.getString("voice_shop_pet_mode", "rule") ?: "rule"
        set(v) = prefs.edit().putString("voice_shop_pet_mode", v).apply()
    /** 自己寫的中文提醒（空白用預設） */
    var shopPetText: String
        get() = prefs.getString("voice_shop_pet_text", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_pet_text", v.take(100)).apply()
    var shopPetPush: Boolean
        get() = prefs.getBoolean("voice_shop_pet_push", false)
        set(v) = prefs.edit().putBoolean("voice_shop_pet_push", v).apply()

    /** 滿意度調查：客人離開時問滿意嗎（說的、比讚、點螢幕） */
    var shopSurvey: Boolean
        get() = prefs.getBoolean("voice_shop_survey", false)
        set(v) = prefs.edit().putBoolean("voice_shop_survey", v).apply()
    /** 客人不滿意時推播給店員 */
    var shopSurveyPush: Boolean
        get() = prefs.getBoolean("voice_shop_survey_push", true)
        set(v) = prefs.edit().putBoolean("voice_shop_survey_push", v).apply()
    /** 熟客生日問候 */
    var shopBirthday: Boolean
        get() = prefs.getBoolean("voice_shop_birthday", true)
        set(v) = prefs.edit().putBoolean("voice_shop_birthday", v).apply()
    /** 來店集點 */
    var shopStamp: Boolean
        get() = prefs.getBoolean("voice_shop_stamp", false)
        set(v) = prefs.edit().putBoolean("voice_shop_stamp", v).apply()
    /** 幾點換一次 */
    var shopStampGoal: Int
        get() = prefs.getInt("voice_shop_stamp_goal", 10)
        set(v) = prefs.edit().putInt("voice_shop_stamp_goal", v).apply()
    /** 集滿送什麼（「一杯飲料」） */
    var shopStampReward: String
        get() = prefs.getString("voice_shop_stamp_reward", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_stamp_reward", v.take(30)).apply()
    /** 每週一推播上週營業報告 */
    var shopWeekly: Boolean
        get() = prefs.getBoolean("voice_shop_weekly", true)
        set(v) = prefs.edit().putBoolean("voice_shop_weekly", v).apply()
    /** 上次推播的週報（那週的星期一 yyyy-MM-dd） */
    var shopWeeklyLast: String
        get() = prefs.getString("voice_shop_weekly_last", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_weekly_last", v).apply()

    /** 訂位接待 */
    var shopReserve: Boolean
        get() = prefs.getBoolean("voice_shop_reserve", true)
        set(v) = prefs.edit().putBoolean("voice_shop_reserve", v).apply()
    /** 節日問候 */
    var shopHoliday: Boolean
        get() = prefs.getBoolean("voice_shop_holiday", true)
        set(v) = prefs.edit().putBoolean("voice_shop_holiday", v).apply()
    /** 店家自己的節日（「MM-dd」）和要說的話 */
    var shopHolidayDate: String
        get() = prefs.getString("voice_shop_holiday_date", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_holiday_date", v).apply()
    var shopHolidayText: String
        get() = prefs.getString("voice_shop_holiday_text", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_holiday_text", v.take(30)).apply()
    /** 櫃台禁區提醒 */
    var shopZone: Boolean
        get() = prefs.getBoolean("voice_shop_zone", false)
        set(v) = prefs.edit().putBoolean("voice_shop_zone", v).apply()
    /** 禁區格子：48 個字元（8×6），1＝禁區 */
    var shopZoneCells: String
        get() = prefs.getString("voice_shop_zone_cells", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_zone_cells", v).apply()
    /** 營業中有人進禁區時開口提醒 */
    var shopZoneSay: Boolean
        get() = prefs.getBoolean("voice_shop_zone_say", true)
        set(v) = prefs.edit().putBoolean("voice_shop_zone_say", v).apply()
    /** 邀請留評論 */
    var shopReview: Boolean
        get() = prefs.getBoolean("voice_shop_review", false)
        set(v) = prefs.edit().putBoolean("voice_shop_review", v).apply()
    /** 評論網址（Google 評論連結） */
    var shopReviewUrl: String
        get() = prefs.getString("voice_shop_review_url", "") ?: ""
        set(v) = prefs.edit().putString("voice_shop_review_url", v.trim().take(500)).apply()

    /** 人潮熱區圖：記錄客人在畫面哪裡停留 */
    var shopHeat: Boolean
        get() = prefs.getBoolean("voice_shop_heat", true)
        set(v) = prefs.edit().putBoolean("voice_shop_heat", v).apply()

    // ---- 迎賓看板 ----
    var signName: String
        get() = prefs.getString("sign_name", "") ?: ""
        set(v) = prefs.edit().putString("sign_name", v.take(30)).apply()
    /** 看板上輪流顯示的字（每行一句；空白就用定時廣播的句子） */
    var signText: String
        get() = prefs.getString("sign_text", "") ?: ""
        set(v) = prefs.edit().putString("sign_text", v.take(1000)).apply()
    var signWifi: String
        get() = prefs.getString("sign_wifi", "") ?: ""
        set(v) = prefs.edit().putString("sign_wifi", v.take(32)).apply()
    var signWifiPass: String
        get() = prefs.getString("sign_wifi_pass", "") ?: ""
        set(v) = prefs.edit().putString("sign_wifi_pass", v.take(63)).apply()
    /** QR Code 網址（菜單、LINE、粉專…） */
    var signUrl: String
        get() = prefs.getString("sign_url", "") ?: ""
        set(v) = prefs.edit().putString("sign_url", v.trim().take(300)).apply()
    var signUrlLabel: String
        get() = prefs.getString("sign_url_label", "") ?: ""
        set(v) = prefs.edit().putString("sign_url_label", v.take(20)).apply()
    /** 沒人時變暗（省電、不刺眼），有人靠近亮起來 */
    var signDim: Boolean
        get() = prefs.getBoolean("sign_dim", true)
        set(v) = prefs.edit().putBoolean("sign_dim", v).apply()

    /** 打烊前 10 分鐘提醒客人（要設定營業時間） */
    var shopLastCall: Boolean
        get() = prefs.getBoolean("voice_shop_last_call", true)
        set(v) = prefs.edit().putBoolean("voice_shop_last_call", v).apply()

    /** 商店模式：客人待了 1 分鐘主動問「需要幫忙嗎」 */
    var shopCare: Boolean
        get() = prefs.getBoolean("voice_shop_care", true)
        set(v) = prefs.edit().putBoolean("voice_shop_care", v).apply()

    /** 登記的寵物出現時唸名字 */
    var greetPets: Boolean
        get() = prefs.getBoolean("voice_pets", true)
        set(v) = prefs.edit().putBoolean("voice_pets", v).apply()

    /** 警報、找到東西時唸出來 */
    var alerts: Boolean
        get() = prefs.getBoolean("voice_alerts", true)
        set(v) = prefs.edit().putBoolean("voice_alerts", v).apply()

    /** 選的聲音（語音引擎裡的名稱，空白＝自動選台灣中文） */
    var voiceName: String
        get() = prefs.getString("voice_name", "") ?: ""
        set(v) = prefs.edit().putString("voice_name", v).apply()

    /** 用台灣腔女聲 Breeze2（聯發科，手機上合成；要先下載模型） */
    /** Gemini 雲端聲音（比較自然；要網路，念的文字會送到 Google） */
    var cloudVoice: Boolean
        get() = prefs.getBoolean("voice_cloud", false)
        set(v) = prefs.edit().putBoolean("voice_cloud", v).apply()
    var cloudVoiceName: String
        get() = prefs.getString("voice_cloud_name", "Kore") ?: "Kore"
        set(v) = prefs.edit().putString("voice_cloud_name", v).apply()

    var breeze: Boolean
        get() = prefs.getBoolean("voice_breeze", false)
        set(v) = prefs.edit().putBoolean("voice_breeze", v).apply()

    /** 音高：1.0 正常，越大越高（聽起來比較像女生、小孩） */
    var pitch: Float
        get() = prefs.getFloat("voice_pitch", 1f)
        set(v) = prefs.edit().putFloat("voice_pitch", v).apply()
}

/** P7：自訂物品、手勢 */
class P7Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 偵測自訂物品（比較耗電：模型比主模型慢約 3 倍，每隔幾幀跑一次） */
    var customItems: Boolean
        get() = prefs.getBoolean("custom_items", true)
        set(v) = prefs.edit().putBoolean("custom_items", v).apply()

    /** 自訂物品每幾幀跑一次（省電模式自動加倍） */
    val customEvery: Int get() = 4

    /** 手勢控制：預設關閉（舊版打開過的也關一次，之後照使用者的選擇） */
    var gestures: Boolean
        get() {
            if (!prefs.getBoolean("gestures_off_v1", false)) {
                prefs.edit().putBoolean("gestures", false).putBoolean("gestures_off_v1", true).apply()
            }
            return prefs.getBoolean("gestures", false)
        }
        set(v) = prefs.edit().putBoolean("gestures", v).apply()

    /** 只接受登記家人的手勢（避免陌生人用手勢暫停警報） */
    var gestureFamilyOnly: Boolean
        get() = prefs.getBoolean("gesture_family_only", true)
        set(v) = prefs.edit().putBoolean("gesture_family_only", v).apply()

    /** 🤏 捏合連續縮放 */
    var gesturePinchZoom: Boolean
        get() = prefs.getBoolean("gesture_pinch_zoom", true)
        set(v) = prefs.edit().putBoolean("gesture_pinch_zoom", v).apply()

    /** 左右手對調（手在鏡頭後面、背對鏡頭比手勢時打開） */
    var gestureSwapHands: Boolean
        get() = prefs.getBoolean("gesture_swap_hands", false)
        set(v) = prefs.edit().putBoolean("gesture_swap_hands", v).apply()

    /** 把手勢用廣播送給機器人程式（預設關：其他 App 也收得到，內容含家人名字） */
    var gestureBroadcast: Boolean
        get() = prefs.getBoolean("gesture_broadcast", false)
        set(v) = prefs.edit().putBoolean("gesture_broadcast", v).apply()
}

/** 聲音辨識（YAMNet）。麥克風預設關閉；聲音只在記憶體分析，不錄音、不存檔、不上傳 */
class SoundSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("sound_enabled", false)
        set(v) = prefs.edit().putBoolean("sound_enabled", v).apply()

    /** 畫面上顯示聽到的聲音 */
    var showLabel: Boolean
        get() = prefs.getBoolean("sound_show", true)
        set(v) = prefs.edit().putBoolean("sound_show", v).apply()

    /** 聽到寵物叫、畫面上也看到登記的寵物時唸「○○在叫」 */
    var petVoice: Boolean
        get() = prefs.getBoolean("sound_pet_voice", true)
        set(v) = prefs.edit().putBoolean("sound_pet_voice", v).apply()

    /** 說話字幕（語音轉文字，只顯示在畫面上；預設關閉） */
    var captions: Boolean
        get() = prefs.getBoolean("sound_captions", false)
        set(v) = prefs.edit().putBoolean("sound_captions", v).apply()

    /** 鸚鵡模式：把字幕說完的句子用語音念出來（要先開字幕） */
    var parrot: Boolean
        get() = prefs.getBoolean("sound_parrot", false)
        set(v) = prefs.edit().putBoolean("sound_parrot", v).apply()

    /** 鸚鵡模式改成「AI 回覆」：聽到的文字送給免費的 AI 判斷要不要回、回什麼（預設開；文字會送到 Google 或 Groq） */
    var parrotAi: Boolean
        get() = prefs.getBoolean("sound_parrot_ai", true)
        set(v) = prefs.edit().putBoolean("sound_parrot_ai", v).apply()

    /** 聲紋：聽聲音認出是哪個家人在說話（家人單獨在鏡頭前說話時學他的聲音；全部在手機上） */
    var voicePrint: Boolean
        get() = prefs.getBoolean("sound_voiceprint", true)
        set(v) = prefs.edit().putBoolean("sound_voiceprint", v).apply()

    init {
        // 0.9.48：AI 回覆只用內建金鑰，刪掉舊版存的金鑰、模型、選擇
        val old = prefs.all.keys.filter { it.startsWith("sound_ai_key") || it.startsWith("sound_ai_model_") || it == "sound_ai_provider" }
        if (old.isNotEmpty()) prefs.edit().apply { old.forEach { remove(it) } }.apply()
        // Groq 改成優先：舊版記住的 Gemini 改回 Groq 一次
        if (!prefs.getBoolean("ai_groq_first_v1", false)) prefs.edit().remove("sound_ai_last").putBoolean("ai_groq_first_v1", true).apply()
    }

    /** AI 助理的名字（叫它的名字就是在跟它說話） */
    var aiName: String
        get() = prefs.getString("sound_ai_name", "小鸚") ?: "小鸚"
        set(v) = prefs.edit().putString("sound_ai_name", v.trim()).apply()

    /** 優先用的雲端 AI（預設 Groq；按「切換到下一個雲端 AI」才會改），失敗時自動換另一個 */
    var aiLast: String
        get() = prefs.getString("sound_ai_last", Responder.GROQ) ?: Responder.GROQ
        set(v) { if (v != aiLast) prefs.edit().putString("sound_ai_last", v).apply() }

    /** 要發出警報的聲音類別（null = 用預設） */
    var alertKeys: Set<String>?
        get() = prefs.getStringSet("sound_alert_keys", null)
        set(v) = prefs.edit().putStringSet("sound_alert_keys", v).apply()
}

/** 居家機器人功能（跌倒、房間、居家檢查、障礙物、距離） */
class RobotSettings(context: Context) {
    private val prefs = context.getSharedPreferences("robot", Context.MODE_PRIVATE)
    private fun b(k: String, d: Boolean) = prefs.getBoolean(k, d)
    private fun setB(k: String, v: Boolean) = prefs.edit().putBoolean(k, v).apply()

    /** 跌倒／躺在地上（有人時才跑姿勢模型） */
    var fall: Boolean get() = b("fall", true); set(v) = setB("fall", v)
    /** 躺著不動多久（秒）要警報 */
    var lyingSeconds: Int
        get() = prefs.getInt("lying_seconds", 60)
        set(v) = prefs.edit().putInt("lying_seconds", v).apply()
    /** 場景辨識（約每秒一次）：認房間、火焰／濃煙、地上有水、檢查點 */
    var scene: Boolean get() = b("scene", true); set(v) = setB("scene", v)
    var fireAlert: Boolean get() = b("fire_alert", true); set(v) = setB("fire_alert", v)
    var waterAlert: Boolean get() = b("water_alert", true); set(v) = setB("water_alert", v)
    /** 檢查點的「晚上提醒」從幾點開始（到早上 6 點） */
    var nightHour: Int
        get() = prefs.getInt("night_hour", 22)
        set(v) = prefs.edit().putInt("night_hour", v).apply()
    /** 爐火等「沒人在旁邊」多久（分鐘）要提醒 */
    var unattendedMinutes: Int
        get() = prefs.getInt("unattended_minutes", 10)
        set(v) = prefs.edit().putInt("unattended_minutes", v).apply()
    /** 地上障礙物（YOLOE 居家詞彙，畫面下方、前方的東西） */
    var obstacles: Boolean get() = b("obstacles", false); set(v) = setB("obstacles", v)
    /** 單鏡頭估距離（標籤顯示公尺） */
    var depth: Boolean get() = b("depth", false); set(v) = setB("depth", v)
    /** 把房間、障礙物、跌倒用廣播送給機器人程式 */
    var broadcast: Boolean get() = b("broadcast", false); set(v) = setB("broadcast", v)
}
