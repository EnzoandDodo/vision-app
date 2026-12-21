package com.example.vision

import java.util.Calendar

/**
 * 節日問候：今天是哪個節日（台灣常見的，和網頁版 web/js/holidays.js 相同）。
 * 農曆節日（春節、元宵、端午、中秋）用查表（2025～2030），之後的年份要再加。
 * 店家也可以自己加一天（店慶、週年慶）。
 */
object Holidays {
    class Holiday(
        val key: String,
        val emoji: String,
        /** 歡迎前面說的（中文） */
        val zh: String,
        val en: String,
        val ja: String,
        val ko: String,
        /** 謝謝光臨後面接的祝福（中文） */
        val wish: String,
    ) {
        fun hello(lang: String) = when (lang) { "en" -> en; "ja" -> ja; "ko" -> ko; else -> zh }
    }

    // 農曆春節（初一）、元宵、端午、中秋的國曆日期
    private val CNY = mapOf(2025 to "01-29", 2026 to "02-17", 2027 to "02-06", 2028 to "01-26", 2029 to "02-13", 2030 to "02-03")
    private val LANTERN = mapOf(2025 to "02-12", 2026 to "03-03", 2027 to "02-20", 2028 to "02-09", 2029 to "02-27", 2030 to "02-17")
    private val DRAGON = mapOf(2025 to "05-31", 2026 to "06-19", 2027 to "06-09", 2028 to "05-28", 2029 to "06-16", 2030 to "06-05")
    private val MOON = mapOf(2025 to "10-06", 2026 to "09-25", 2027 to "09-15", 2028 to "10-03", 2029 to "09-22", 2030 to "09-12")

    private val NEW_YEAR = Holiday("newyear", "🎉", "新年快樂", "Happy New Year!", "あけましておめでとうございます。", "새해 복 많이 받으세요!", "祝您新年快樂")
    private val SPRING = Holiday("spring", "🧧", "新年快樂，恭喜發財", "Happy Lunar New Year!", "旧正月おめでとうございます。", "설날 복 많이 받으세요!", "祝您新年快樂，恭喜發財")
    private val LANTERN_H = Holiday("lantern", "🏮", "元宵節快樂", "Happy Lantern Festival!", "元宵節おめでとうございます。", "정월대보름 잘 보내세요!", "祝您元宵節快樂")
    private val VALENTINE = Holiday("valentine", "💝", "情人節快樂", "Happy Valentine's Day!", "ハッピーバレンタイン！", "해피 발렌타인데이!", "祝您情人節快樂")
    private val CHILDREN = Holiday("children", "🎈", "兒童節快樂", "Happy Children's Day!", "子どもの日おめでとうございます。", "어린이날 축하해요!", "祝您兒童節快樂")
    private val MOTHER = Holiday("mother", "💐", "母親節快樂", "Happy Mother's Day!", "母の日おめでとうございます。", "어머니날 축하드려요!", "祝您母親節快樂")
    private val DRAGON_H = Holiday("dragon", "🐉", "端午節快樂", "Happy Dragon Boat Festival!", "端午節おめでとうございます。", "단오 잘 보내세요!", "祝您端午節快樂")
    private val FATHER = Holiday("father", "👔", "父親節快樂", "Happy Father's Day!", "父の日おめでとうございます。", "아버지날 축하드려요!", "祝您父親節快樂")
    private val MOON_H = Holiday("moon", "🥮", "中秋節快樂", "Happy Mid-Autumn Festival!", "中秋節おめでとうございます。", "즐거운 추석 보내세요!", "祝您中秋節快樂，闔家團圓")
    private val XMAS = Holiday("xmas", "🎄", "聖誕快樂", "Merry Christmas!", "メリークリスマス！", "메리 크리스마스!", "祝您聖誕快樂")
    private val NYE = Holiday("nye", "🎆", "新年快樂，跨年愉快", "Happy New Year's Eve!", "良いお年を！", "즐거운 연말 보내세요!", "祝您跨年愉快，新年快樂")

    private fun mmdd(cal: Calendar) = "%02d-%02d".format(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))

    /** 某年某個「MM-dd」往後 days 天（春節：除夕到初五） */
    private fun inRange(cal: Calendar, start: String?, from: Int, to: Int): Boolean {
        start ?: return false
        val y = cal.get(Calendar.YEAR)
        val s = Calendar.getInstance().apply { clear(); set(y, start.take(2).toInt() - 1, start.takeLast(2).toInt()) }
        val today = Calendar.getInstance().apply { clear(); set(y, cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)) }
        val diff = Math.round((today.timeInMillis - s.timeInMillis) / 86_400_000.0).toInt()
        return diff in from..to
    }

    /**
     * 今天的節日（沒有是 null）。customDate：店家自己加的「MM-dd」，customText：那天要說的中文（例如「本店週年慶」）。
     */
    fun today(t: Long = System.currentTimeMillis(), customDate: String = "", customText: String = ""): Holiday? {
        val cal = Calendar.getInstance().apply { timeInMillis = t }
        val md = mmdd(cal)
        val y = cal.get(Calendar.YEAR)
        if (customDate.length == 5 && customText.isNotBlank() && md == customDate)
            return Holiday("custom", "🎊", customText.trim(), "Thank you for celebrating with us!", "本日は特別な日です。ご来店ありがとうございます。", "오늘은 특별한 날입니다. 방문해 주셔서 감사합니다!", customText.trim())
        if (inRange(cal, CNY[y], -1, 4)) return SPRING           // 除夕到初五
        if (inRange(cal, LANTERN[y], 0, 0)) return LANTERN_H
        if (inRange(cal, DRAGON[y], 0, 0)) return DRAGON_H
        if (inRange(cal, MOON[y], 0, 0)) return MOON_H
        // 母親節：五月第二個星期日
        if (cal.get(Calendar.MONTH) == Calendar.MAY && cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY &&
            cal.get(Calendar.DAY_OF_MONTH) in 8..14) return MOTHER
        return when (md) {
            "01-01" -> NEW_YEAR
            "02-14" -> VALENTINE
            "04-04" -> CHILDREN
            "08-08" -> FATHER
            "12-24", "12-25" -> XMAS
            "12-31" -> NYE
            else -> null
        }
    }

    /** 「12/25」「1225」「12-25」→「12-25」；空白回傳空字串；看不懂 null */
    fun parseDate(text: String): String? {
        val t = text.trim().removeSuffix("日").removeSuffix("號")
        if (t.isEmpty()) return ""
        val m = Regex("""^(\d{1,2})\D+(\d{1,2})$""").find(t) ?: Regex("""^(\d{2})(\d{2})$""").find(t) ?: return null
        val mo = m.groupValues[1].toInt(); val d = m.groupValues[2].toInt()
        return if (mo in 1..12 && d in 1..31) "%02d-%02d".format(mo, d) else null
    }
}
