package com.example.vision

/**
 * 商店模式的接待用語：中文（台灣）、英語、日語、韓語。和網頁版 web/js/shop.js 的 PHRASES 相同。
 * lang：zh、en、ja、ko。gender：「先生」「小姐」或 null。
 */
object ShopPhrases {
    val LANGS = linkedMapOf("zh" to "中文", "en" to "英語", "ja" to "日語", "ko" to "韓語")

    /** 時段問候 */
    fun hi(lang: String, hour: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)) = when (lang) {
        "en" -> when (hour) { in 5..11 -> "Good morning"; in 12..17 -> "Good afternoon"; else -> "Good evening" }
        "ja" -> when (hour) { in 5..10 -> "おはようございます"; in 11..17 -> "こんにちは"; else -> "こんばんは" }
        "ko" -> "안녕하세요"
        else -> ShopGreeter.timeWord(hour)
    }

    /** 歡迎一位客人。back：來過（熟客），long：很久沒來，name：取的名字（沒有就空字串） */
    fun welcome(lang: String, gender: String?, back: Boolean, long: Boolean, name: String): String {
        val hi = hi(lang)
        return when (lang) {
            "en" -> when {
                back && name.isNotEmpty() -> "Welcome back, $name! $hi."
                else -> hi + when (gender) { "先生" -> ", sir"; "小姐" -> ", ma'am"; else -> "" } + ". " +
                    if (back) (if (long) "Long time no see, welcome back!" else "Welcome back!") else "Welcome!"
            }
            "ja" -> when {
                back && name.isNotEmpty() -> "${name}様、いらっしゃいませ。いつもありがとうございます。"
                back -> "いらっしゃいませ。" + (if (long) "お久しぶりです。" else "") + "いつもありがとうございます。"
                else -> "いらっしゃいませ。$hi。"
            }
            "ko" -> when {
                back && name.isNotEmpty() -> "${name}님, 어서 오세요. 다시 찾아주셔서 감사합니다."
                back -> "어서 오세요. " + (if (long) "오랜만이에요. " else "") + "다시 찾아주셔서 감사합니다."
                else -> "어서 오세요. $hi."
            }
            else -> when {
                back && name.isNotEmpty() -> "$name，$hi，歡迎再次光臨"
                else -> "$hi，${gender ?: ""}您好，" + (if (long) "好久不見，" else "") + if (back) "歡迎再次光臨" else "歡迎光臨"
            }
        }
    }

    fun welcomeMany(lang: String) = when (lang) {
        "en" -> "${hi(lang)}, everyone. Welcome!"
        "ja" -> "いらっしゃいませ。皆様、${hi(lang)}。"
        "ko" -> "어서 오세요. 여러분 안녕하세요."
        else -> "${hi(lang)}，各位好，歡迎光臨"
    }

    fun thanks(lang: String) = when (lang) {
        "en" -> "Thank you for coming. See you again!"
        "ja" -> "ありがとうございました。またお越しくださいませ。"
        "ko" -> "감사합니다. 또 오세요."
        else -> "謝謝光臨，歡迎再來"
    }

    fun care(lang: String) = when (lang) {
        "en" -> "Is there anything I can help you with? Just let me know."
        "ja" -> "何かお探しですか？お気軽にお声がけください。"
        "ko" -> "도와드릴까요? 필요하시면 말씀해 주세요."
        else -> "請問需要幫忙嗎？有需要可以跟我說"
    }

    /** 叫店員之後跟客人說的（already：30 秒內已經叫過） */
    fun staffCalled(lang: String, already: Boolean) = when (lang) {
        "en" -> if (already) "A staff member is on the way. Please wait a moment." else "Sure, I've called a staff member. Please wait a moment."
        "ja" -> if (already) "ただいまスタッフが参りますので、少々お待ちください。" else "かしこまりました。スタッフをお呼びしましたので、少々お待ちください。"
        "ko" -> if (already) "직원이 곧 갈 거예요. 잠시만 기다려 주세요." else "네, 직원을 불렀습니다. 잠시만 기다려 주세요."
        else -> if (already) "已經通知店員了，請稍等一下" else "好的，已經幫您通知店員，請稍等一下"
    }
}
