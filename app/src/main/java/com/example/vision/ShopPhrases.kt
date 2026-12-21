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

    /** 隨身物品的外語名稱（忘了東西提醒用） */
    private val ITEMS = mapOf(
        "背包" to Triple("backpack", "リュック", "배낭"), "雨傘" to Triple("umbrella", "傘", "우산"),
        "手提包" to Triple("bag", "バッグ", "가방"), "行李箱" to Triple("suitcase", "スーツケース", "여행가방"),
        "筆電" to Triple("laptop", "ノートパソコン", "노트북"), "手機" to Triple("phone", "スマホ", "휴대폰"),
        "書" to Triple("book", "本", "책"), "鑰匙" to Triple("keys", "鍵", "열쇠"), "眼鏡" to Triple("glasses", "メガネ", "안경"),
        "太陽眼鏡" to Triple("sunglasses", "サングラス", "선글라스"), "錢包" to Triple("wallet", "財布", "지갑"),
        "手錶" to Triple("watch", "時計", "시계"), "耳機" to Triple("headphones", "ヘッドホン", "헤드폰"),
        "無線耳機" to Triple("earbuds", "イヤホン", "이어폰"), "行動電源" to Triple("power bank", "モバイルバッテリー", "보조배터리"),
        "帽子" to Triple("hat", "帽子", "모자"), "外套" to Triple("jacket", "上着", "외투"), "平板" to Triple("tablet", "タブレット", "태블릿"),
        "相機" to Triple("camera", "カメラ", "카메라"), "保溫瓶" to Triple("bottle", "水筒", "보온병"),
    )

    private fun item(lang: String, n: String) = ITEMS[n]?.let { when (lang) { "en" -> it.first; "ja" -> it.second; "ko" -> it.third; else -> n } } ?: n

    /** 客人離開時：「謝謝光臨，您的手機好像忘了拿喔」 */
    fun leftBehind(lang: String, items: List<String>): String {
        val l = items.take(3).map { item(lang, it) }
        return when (lang) {
            "en" -> "Excuse me, you may have left your ${l.joinToString(" and ")} behind!"
            "ja" -> "お客様、${l.joinToString("と")}のお忘れ物はございませんか？"
            "ko" -> "손님, ${l.joinToString(", ")} 두고 가신 것 같아요!"
            else -> "謝謝光臨，您的${l.joinToString("、")}好像忘了拿喔"
        }
    }

    /** 客人等了一段時間、櫃台沒有店員 */
    fun staffComing(lang: String) = when (lang) {
        "en" -> "Welcome! A staff member will be with you shortly."
        "ja" -> "ただいまスタッフが参りますので、少々お待ちください。"
        "ko" -> "직원이 곧 올 거예요. 잠시만 기다려 주세요."
        else -> "請稍等一下，店員馬上就來"
    }

    /** 打烊前提醒（minutes 分鐘後打烊） */
    fun lastCall(lang: String, minutes: Int) = when (lang) {
        "en" -> "We will be closing in $minutes minutes. Thank you for visiting!"
        "ja" -> "まもなく閉店のお時間です。本日はご来店ありがとうございました。"
        "ko" -> "곧 영업을 마칠 예정입니다. 방문해 주셔서 감사합니다."
        else -> "各位貴賓您好，本店將在 $minutes 分鐘後打烊，謝謝您的光臨"
    }

    /** 拿號碼：「好的，您是 15 號，前面還有 3 位，請稍候」 */
    fun queueTake(lang: String, n: Int, ahead: Int) = when (lang) {
        "en" -> "Your number is $n. " + (if (ahead == 0) "You're next!" else "There ${if (ahead == 1) "is 1 person" else "are $ahead people"} ahead of you. Please wait.")
        "ja" -> "${n}番です。" + (if (ahead == 0) "次にお呼びします。" else "前に${ahead}名様お待ちです。少々お待ちください。")
        "ko" -> "${n}번입니다. " + (if (ahead == 0) "다음 순서입니다." else "앞에 ${ahead}분이 기다리고 계십니다. 잠시만 기다려 주세요.")
        else -> "好的，您是 $n 號，" + (if (ahead == 0) "下一位就是您" else "前面還有 $ahead 位，請稍候")
    }

    /** 叫號：「請 15 號客人到櫃台」 */
    fun queueCall(lang: String, n: Int) = when (lang) {
        "en" -> "Number $n, please come to the counter."
        "ja" -> "${n}番のお客様、カウンターまでお越しください。"
        "ko" -> "${n}번 손님, 카운터로 와 주세요."
        else -> "請 $n 號客人到櫃台"
    }

    /** 問排到哪裡：「現在叫到 12 號，還有 3 位在等」 */
    fun queueStatus(lang: String, called: Int, waiting: Int) = when (lang) {
        "en" -> (if (called > 0) "We're now serving number $called. " else "") + "$waiting waiting."
        "ja" -> (if (called > 0) "ただいま${called}番をお呼びしています。" else "") + "${waiting}名様お待ちです。"
        "ko" -> (if (called > 0) "지금 ${called}번 손님 차례입니다. " else "") + "${waiting}분이 기다리고 계십니다."
        else -> (if (called > 0) "現在叫到 $called 號，" else "") + if (waiting > 0) "還有 $waiting 位在等" else "目前沒有人在等"
    }

    /** 有人在門口待很久（營業中）：親切地招呼 */
    fun loiter(lang: String) = when (lang) {
        "en" -> "Hello! Feel free to come in and take a look."
        "ja" -> "こんにちは。どうぞお気軽にお入りください。"
        "ko" -> "안녕하세요. 편하게 들어와서 구경하세요."
        else -> "您好，需要幫忙嗎？歡迎進來看看"
    }

    /** 客滿：「歡迎光臨，不好意思，目前客滿，…」 */
    fun full(lang: String, queue: Boolean) = when (lang) {
        "en" -> "Welcome! Sorry, we're full right now." + if (queue) " Say \"take a number\" to join the waiting list." else " Please wait a moment."
        "ja" -> "いらっしゃいませ。申し訳ございません、ただいま満席です。" + if (queue) "「順番待ち」とおっしゃっていただければ番号をお取りします。" else "少々お待ちください。"
        "ko" -> "어서 오세요. 죄송합니다, 지금 자리가 다 찼습니다." + if (queue) " '번호표'라고 말씀하시면 대기 번호를 드립니다." else " 잠시만 기다려 주세요."
        else -> "歡迎光臨，不好意思，目前客滿，" + if (queue) "可以說「我要候位」幫您取號" else "請稍候一下"
    }

    /** 寵物進店：提醒規定（custom：自己寫的中文） */
    fun petRule(lang: String, custom: String) = when (lang) {
        "en" -> "Hello! Please keep your pet in a carrier or stroller. Thank you."
        "ja" -> "こんにちは。ペットはキャリーやカートに入れていただけますよう、お願いいたします。"
        "ko" -> "안녕하세요. 반려동물은 이동장이나 유모차에 넣어 주세요. 감사합니다."
        else -> custom.ifBlank { "您好，本店寵物請放在推車或籠子裡，謝謝配合" }
    }

    /** 寵物進店：歡迎毛小孩 */
    fun petWelcome(lang: String, dog: Boolean, custom: String) = when (lang) {
        "en" -> if (dog) "What a cute dog! Welcome!" else "What a cute cat! Welcome!"
        "ja" -> if (dog) "かわいいワンちゃん、いらっしゃいませ！" else "かわいいネコちゃん、いらっしゃいませ！"
        "ko" -> if (dog) "귀여운 강아지, 어서 오세요!" else "귀여운 고양이, 어서 오세요!"
        else -> custom.ifBlank { if (dog) "哇，可愛的狗狗，歡迎光臨！" else "哇，可愛的貓咪，歡迎光臨！" }
    }

    /** 滿意度調查：謝謝光臨＋問滿意嗎 */
    fun surveyAsk(lang: String) = when (lang) {
        "en" -> "Thank you for coming! Were you happy with everything today?"
        "ja" -> "ありがとうございました。本日はご満足いただけましたか？"
        "ko" -> "감사합니다. 오늘 만족하셨나요?"
        else -> "謝謝光臨，今天還滿意嗎？"
    }

    /** 客人回答之後（score：2 滿意、1 普通、0 不滿意） */
    fun surveyReply(lang: String, score: Int) = when (lang) {
        "en" -> when (score) { 2 -> "Thank you so much! See you again!"; 1 -> "Thank you for your feedback. We'll keep improving."; else -> "We're very sorry. We'll do better, and our staff will come to help." }
        "ja" -> when (score) { 2 -> "ありがとうございます！またのお越しをお待ちしております。"; 1 -> "ご意見ありがとうございます。もっと頑張ります。"; else -> "申し訳ございません。改善いたします。ただいま店員がまいります。" }
        "ko" -> when (score) { 2 -> "감사합니다! 또 오세요!"; 1 -> "의견 감사합니다. 더 노력하겠습니다."; else -> "죄송합니다. 개선하겠습니다. 직원이 곧 오겠습니다." }
        else -> when (score) { 2 -> "謝謝您的鼓勵，歡迎再來！"; 1 -> "謝謝您的意見，我們會更努力"; else -> "很抱歉，我們會改進，已經請店員過來了解" }
    }

    /** 熟客生日（name 可以是空的） */
    fun birthday(lang: String, name: String) = when (lang) {
        "en" -> "Happy birthday! Wishing you a wonderful year!"
        "ja" -> "お誕生日おめでとうございます！素敵な一年になりますように。"
        "ko" -> "생일 축하드립니다! 행복한 한 해 되세요!"
        else -> (if (name.isNotEmpty()) "$name，" else "") + "祝您生日快樂，天天開心！"
    }

    /** 集滿點數（reward：自己寫的中文獎品，空白就不說是什麼） */
    fun stampFull(lang: String, goal: Int, reward: String) = when (lang) {
        "en" -> "Congratulations! You've collected $goal stamps and earned a reward. Please let our staff know."
        "ja" -> "おめでとうございます！ポイントが${goal}個たまりました。特典がございますので、店員にお声がけください。"
        "ko" -> "축하합니다! 도장 ${goal}개를 모으셨어요. 직원에게 말씀해 주세요."
        else -> "恭喜您集滿 $goal 點，" + (if (reward.isNotBlank()) "可以兌換${reward.trim()}，" else "可以兌換好禮，") + "請跟店員說喔"
    }

    /** 差一點就集滿 */
    fun stampAlmost(lang: String) = when (lang) {
        "en" -> "Just one more visit to complete your stamp card!"
        "ja" -> "あと一回でポイントカードがいっぱいになります！"
        "ko" -> "한 번만 더 오시면 도장을 다 모으세요!"
        else -> "再來一次就集滿點數囉"
    }

    /** 訂位的客人到了 */
    fun reserveWelcome(lang: String, name: String, time: String, size: Int) = when (lang) {
        "en" -> "Welcome! Your table for $size at $time is ready. Our staff will be right with you."
        "ja" -> "いらっしゃいませ。${time}、${size}名様でご予約の${name}様ですね。ただいまご案内いたします。"
        "ko" -> "어서 오세요. ${time}에 ${size}분 예약하신 ${name}님이시죠. 곧 안내해 드리겠습니다."
        else -> "${name}您好，歡迎光臨，您 ${spokenTime(time)} ${size} 位的訂位已經準備好了，馬上幫您帶位"
    }

    /** 「19:00」→「7 點」、「19:30」→「7 點半」（念的） */
    fun spokenTime(time: String): String {
        val p = time.split(":"); val h = p[0].toIntOrNull() ?: return time; val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        val hh = if (h > 12) h - 12 else if (h == 0) 12 else h
        return "$hh 點" + when (m) { 0 -> ""; 30 -> "半"; else -> " $m 分" }
    }

    /** 客人說有訂位、但對不上名字 */
    fun reserveUnknown(lang: String) = when (lang) {
        "en" -> "Thank you. Our staff will check your reservation right away."
        "ja" -> "かしこまりました。ただいま店員がご予約を確認いたします。"
        "ko" -> "알겠습니다. 직원이 바로 예약을 확인해 드리겠습니다."
        else -> "好的，請稍等，店員馬上幫您確認訂位"
    }

    /** 不是店員的人進了員工區 */
    fun zoneWarn(lang: String) = when (lang) {
        "en" -> "Excuse me, this area is for staff only. Please ask our staff if you need help."
        "ja" -> "恐れ入りますが、こちらはスタッフ専用です。ご用の際は店員にお声がけください。"
        "ko" -> "죄송합니다. 이곳은 직원 전용 구역입니다. 도움이 필요하시면 직원에게 말씀해 주세요."
        else -> "不好意思，這裡是員工區喔，需要幫忙請找店員"
    }

    /** 邀請留評論（qr：看板或畫面上有 QR Code） */
    fun reviewAsk(lang: String, qr: Boolean) = when (lang) {
        "en" -> if (qr) "If you enjoyed your visit, please scan the QR code to leave us a review!" else "If you enjoyed your visit, we'd love a review on Google!"
        "ja" -> if (qr) "よろしければ、QRコードからレビューをお願いします！" else "よろしければ、Googleでレビューをお願いします！"
        "ko" -> if (qr) "괜찮으시면 QR 코드로 리뷰를 남겨 주세요!" else "괜찮으시면 구글에 리뷰를 남겨 주세요!"
        else -> if (qr) "喜歡的話，歡迎掃畫面上的 QR Code 幫我們留個評論喔" else "喜歡的話，歡迎在 Google 幫我們留個評論喔"
    }

    /** 客人的回答：先看不滿意（「不好」裡有「好」），再看普通，最後看滿意 */
    val SURVEY_BAD = Regex("不好|不滿意|不太滿意|很差|太差|太慢|難吃|不喜歡|很爛|糟|(?i)\\b((?<!not )bad|terrible|poor|awful|not good|not great|unhappy)\\b|良くない|不満|まずい|悪い|별로|불만|나빠|맛없")
    val SURVEY_OK = Regex("普通|還好|還可以|還行|一般|馬馬虎虎|(?i)\\b(so-so|okay|ok|not bad|average|fine)\\b|まあまあ|ふつう|그저 그래|보통|괜찮")
    val SURVEY_GOOD = Regex("很好|不錯|滿意|很棒|很讚|讚|好吃|喜歡|開心|太好了|(?i)\\b(good|great|excellent|awesome|amazing|love|perfect|happy|yes)\\b|良かった|満足|最高|おいしい|美味しい|よかった|좋아|만족|최고|맛있")

    /** 聽到的話是哪一種回答（2 滿意、1 普通、0 不滿意；聽不出來是 null） */
    fun surveyScore(t: String): Int? = when {
        SURVEY_BAD.containsMatchIn(t) -> 0
        SURVEY_OK.containsMatchIn(t) -> 1
        SURVEY_GOOD.containsMatchIn(t) -> 2
        else -> null
    }
}
