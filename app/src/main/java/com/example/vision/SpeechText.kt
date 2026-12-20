package com.example.vision

/**
 * 給台灣腔語音模型（Breeze2）念的文字前處理：模型只認中文字和注音，
 * 阿拉伯數字、% 等符號要先轉成中文，不然會被跳過。
 * 和網頁版 web/js/speechtext.js 相同規則。
 */
object SpeechText {
    private val DIGITS = "零一二三四五六七八九"
    private val UNITS = arrayOf("", "十", "百", "千")
    /** 「2」後面接這些字時念「兩」 */
    private const val LIANG = "個位隻倍點種樣張台臺次天年週周小分秒公度杯件本隻"

    /** 有英文字母：Breeze 念不出來，整句改用手機內建的聲音 */
    fun hasLatin(text: String) = text.any { it in 'A'..'Z' || it in 'a'..'z' }

    /** 0 ~ 9999 9999 9999 念成中文（例如 1203 → 一千兩百零三；15 → 十五） */
    fun number(n: Long): String {
        if (n == 0L) return "零"
        if (n < 0) return "負" + number(-n)
        val parts = ArrayList<String>()
        var rest = n
        val big = arrayOf("", "萬", "億", "兆")
        var i = 0
        var zeroGap = false
        while (rest > 0 && i < big.size) {
            val sec = (rest % 10000).toInt()
            rest /= 10000
            if (sec > 0) {
                val s = (if (sec == 2 && i > 0) "兩" else section(sec)) + big[i]
                parts.add(0, if (zeroGap && parts.isNotEmpty()) s + "零" else s)
            }
            zeroGap = sec < 1000
            i++
        }
        val out = parts.joinToString("")
        return if (out.startsWith("一十")) out.substring(1) else out
    }

    private fun section(n: Int): String {
        val sb = StringBuilder()
        var zero = false
        for (p in 3 downTo 0) {
            val d = (n / pow10(p)) % 10
            if (d == 0) { if (sb.isNotEmpty()) zero = true; continue }
            if (zero) { sb.append('零'); zero = false }
            sb.append(if (d == 2 && p >= 2) '兩' else DIGITS[d]).append(UNITS[p])
        }
        return sb.toString()
    }

    private fun pow10(p: Int) = intArrayOf(1, 10, 100, 1000)[p]

    private fun digits(s: String) = s.map { if (it.isDigit()) DIGITS[it - '0'] else it }.joinToString("")

    private val TIME = Regex("(\\d{1,2})[:：](\\d{2})")
    private val PERCENT = Regex("(\\d+(?:\\.\\d+)?)\\s*[%％]")
    private val NUM = Regex("\\d+(?:\\.\\d+)?")

    /** 把文字裡的數字、時間、百分比轉成中文 */
    fun normalize(text: String): String {
        var t = text
            .replace(TIME) { m ->
                val h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
                (if (h == 2) "兩" else number(h.toLong())) + "點" + (if (min == 0) "" else number(min.toLong()) + "分")
            }
            .replace(PERCENT) { m -> "百分之" + readNum(m.groupValues[1], null) }
            .replace("°C", "度").replace("℃", "度").replace("°", "度")
            .replace(Regex("(\\d)\\s*[×xX]")) { m -> m.groupValues[1] + "倍" }
            .replace("+", "加").replace("&", "和").replace("~", "到").replace("～", "到")
        val src = t
        t = NUM.replace(src) { m ->
            val next = src.getOrNull(m.range.last + 1)?.takeIf { it != ' ' } ?: src.getOrNull(m.range.last + 2)
            val prev = src.getOrNull(m.range.first - 1)?.takeIf { it != ' ' } ?: src.getOrNull(m.range.first - 2)
            readNum(m.value, if (prev == '第') null else next)
        }
        return t.replace(Regex("(?<=[\\u4e00-\\u9fff])\\s+(?=[\\u4e00-\\u9fff])"), "")
    }

    private fun readNum(s: String, next: Char?): String {
        val dot = s.indexOf('.')
        val int = if (dot < 0) s else s.substring(0, dot)
        val frac = if (dot < 0) "" else "點" + digits(s.substring(dot + 1))
        // 電話、編號：0 開頭或太長就一個一個念
        if (int.length > 1 && int.startsWith("0") || int.length > 12) return digits(int) + frac
        val n = int.toLong()
        val head = if (n == 2L && frac.isEmpty() && next != null && next in LIANG) "兩" else number(n)
        return head + frac
    }
}
