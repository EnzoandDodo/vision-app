package com.example.vision

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.Closeable

/**
 * 所有辨識工作：物體 → 自訂物品 → 追蹤 → 人臉 → 寵物 → 手勢 → 找東西 → 警報 → 語音。
 * 由 VisionService 在背景執行緒上呼叫 analyze()；畫面（MainActivity）只負責顯示結果。
 */
class VisionEngine(private val context: Context) : Closeable {

    companion object {
        private const val TAG = "VisionEngine"
        const val ZONE_COLS = 8
        const val ZONE_ROWS = 6
        /** 給機器人程式的手勢廣播（設定裡打開才會送） */
        const val ACTION_GESTURE = "com.example.vision.GESTURE"
        /** 給機器人程式的居家事件（設定裡打開才會送）：type = room／obstacles／fall／alert，json = 內容 */
        const val ACTION_ROBOT = "com.example.vision.ROBOT"
        /** 地上障礙物：YOLOE 居家詞彙（一次最多 16 種，和使用者選的自訂物品輪流跑） */
        val HOME_SET = listOf("襪子", "鞋子", "拖鞋", "電線", "延長線", "玩具", "積木", "寵物大便",
            "紙箱", "塑膠袋", "衣服", "毛巾", "購物袋", "積水", "寵物碗", "包裹")
        /** 也算障礙物的 COCO 類別：背包、手提包、行李箱、球、瓶子、杯子、碗、書、泰迪熊、貓、狗、椅子 */
        val OBSTACLE_COCO = setOf(24, 26, 28, 32, 39, 41, 45, 73, 77, 15, 16, 56)
        private const val BED = 59
        private const val COUCH = 57
        private const val PAUSE_MS = 10 * 60_000L
    }

    /** 一幀的結果（給畫面顯示） */
    class Frame(
        val objects: List<TrackedObject>,
        val faces: List<FaceLabel>,
        val petNames: Map<Int, String>,
        val frameWidth: Int,
        val frameHeight: Int,
        val stats: String,
        /** 物體 id → 距離（公尺），有開距離估計才有 */
        val distances: Map<Int, Float> = emptyMap(),
    )

    /** 畫面在前景時才會設定；所有回呼都在分析執行緒上 */
    interface Listener {
        fun onFrame(frame: Frame)
        fun onMessage(text: String)                       // 例如「測速中…」
        fun onToast(text: String)
        fun onEnrollStatus(text: String, done: Boolean)
        fun onAlert(text: String)
        fun onGesture(text: String)                       // 看到的手勢、手勢的動作
        fun onSound(text: String?) {}                     // 聽到的聲音（null = 沒有）
        fun onRobot(text: String?) {}                     // 房間、前方障礙物（null = 沒有）
        fun onCaption(text: String?) {}                   // 說話字幕（null = 清掉）
        fun onSecondFrame(frame: Frame?) {}               // 雙鏡頭：第二個鏡頭的結果（null = 關掉了）
        fun onRemoteViewers(count: Int) {}
        fun onQueue(called: Int, waiting: Int) {}
        fun onRemoteTalk(talking: Boolean) {}
        fun onSurvey(open: Boolean) {}                    // 滿意度調查：顯示／收起 😊😐😞 按鈕
        fun onReview(show: Boolean) {}                    // 邀請留評論：顯示評論 QR Code
        fun onZoneShot(bitmap: Bitmap) {}                 // 櫃台禁區：設定用的畫面（轉正）
    }

    @Volatile var listener: Listener? = null

    /** 手勢要控制相機（拍照、錄影、縮放）時呼叫；由 VisionService 實作。在分析執行緒上呼叫。 */
    interface CameraActions {
        /** 拍高解析度照片；不行時回傳 false（改存辨識畫面） */
        fun gesturePhoto(): Boolean
        /** 開始／停止錄影，回傳要顯示的文字 */
        fun gestureRecord(): String
        /** 縮放 1× → 2× → 4× → 1×，回傳要顯示的文字 */
        fun gestureZoom(): String
        /** 放大（+1）或縮小（-1）一段 */
        fun gestureZoomBy(direction: Int): String
        /** 縮放到指定倍數（🤏 連續縮放），回傳實際倍數 */
        fun gestureZoomTo(ratio: Float): Float
        /** 目前縮放倍數 */
        fun currentZoom(): Float
        /** 曝光：+1 調亮、-1 調暗（約 1 EV）、0 回到自動，回傳要念的文字 */
        fun gestureExposure(direction: Int): String
        /** 切換前後鏡頭 */
        fun gestureFlip(): String
        /** 正在錄影 */
        fun recordingNow(): Boolean
    }

    @Volatile var cameraActions: CameraActions? = null

    /** 錄影中：每一幀的辨識結果寫進這裡（VisionService 設定） */
    @Volatile var recordingLog: RecordingLog? = null

    val settings = Settings(context)
    val more = MoreSettings(context)
    val faceDb = FaceDatabase(context)
    val petDb = FaceDatabase(context, "pets.bin", PetPipeline.THRESHOLD)
    val memory = ObjectMemory(context)
    val selector = BackendSelector(context)
    val notifier = Notifier(context, more)
    /** 遠端觀看：把前後鏡頭畫面分享給另一台手機 */
    val remoteShare = RemoteShare(context).also { r ->
        r.onChange = { n -> listener?.onRemoteViewers(n) }
        r.shareAudio = { more.shareAudio }
        r.onTalk = { on -> listener?.onRemoteTalk(on) }
    }
    /** 依設定開始／停止分享（換配對碼、換推播伺服器後也呼叫） */
    fun syncRemoteShare() { if (more.shareOn) remoteShare.start(more.pushServer, more.shareCode) else remoteShare.stop() }
    val voice = VoiceSettings(context)
    val p7 = P7Settings(context)
    val speaker = Speaker(context, voice)
    private val powerMonitor = PowerMonitor(context)
    private val governor = PowerGovernor(context, settings)
    private val tracker = ObjectTracker()
    private val customTracker = ObjectTracker(startId = 1_000_000)
    private val alerts = AlertManager(context, settings)

    // ---- 聲音辨識（YAMNet）----
    val sound = SoundSettings(context)
    val soundGroups by lazy { SoundGroups(context) }
    private var soundMonitor: SoundMonitor? = null
    private val soundSeen = HashMap<String, Long>()
    private val soundHitAt = HashMap<String, Long>()
    private var lastPetCall = 0L
    /** 最近聽到的聲音（只存時間和類別名稱，在記憶體裡，關掉 App 就消失） */
    private val soundLog = ArrayDeque<Pair<Long, String>>()
    /** 畫面上看到的已登記寵物（類別, 名字），給「○○在叫」用 */
    @Volatile private var visiblePets: List<Pair<Int, String>> = emptyList()

    // ---- 居家機器人 ----
    val robot = RobotSettings(context)

    /** 可以用說的打開／關掉的設定。safety＝關掉會少了保護：設定「只接受家人」時，要家人在鏡頭前說才能關 */
    private class VoiceToggle(val label: String, val safety: Boolean, val get: () -> Boolean, val set: (Boolean) -> Unit)
    private val voiceToggles: Map<String, VoiceToggle> = linkedMapOf(
        "STRANGER_ALERT" to VoiceToggle("陌生人出現時警報", true, { settings.strangerAlert }) { settings.strangerAlert = it },
        "DANGER_ALERT" to VoiceToggle("偵測到刀、剪刀時警報", true, { settings.dangerAlert }) { settings.dangerAlert = it },
        "ALERT_VIBRATE" to VoiceToggle("警報時震動", false, { settings.vibrate }) { settings.vibrate = it },
        "ALERT_SOUND" to VoiceToggle("警報時發出聲音", false, { settings.sound }) { settings.sound = it },
        "STRANGER_PHOTO" to VoiceToggle("陌生人出現時拍照存證", true, { settings.strangerPhoto }) { settings.strangerPhoto = it },
        "PUSH" to VoiceToggle("推播通知到家人手機", true, { more.pushEnabled }) { more.pushEnabled = it },
        "BACKGROUND" to VoiceToggle("離開 App 後繼續監看", true, { more.background }) { more.background = it },
        "POWER_SAVE" to VoiceToggle("省電模式", false, { settings.powerSave }) { settings.powerSave = it },
        "IDLE_SLOWDOWN" to VoiceToggle("閒置降速", false, { settings.idleSlowdown }) { settings.idleSlowdown = it },
        "VOICE" to VoiceToggle("語音播報", false, { voice.enabled }) { voice.enabled = it },
        "GREET_FAMILY" to VoiceToggle("家人出現時打招呼", false, { voice.greetFamily }) { voice.greetFamily = it },
        "SHOP_GREET" to VoiceToggle("商店模式（客人來說歡迎光臨、離開說謝謝光臨）", false, { voice.shopGreet }) { voice.shopGreet = it; shop.reset() },
        "GREET_PETS" to VoiceToggle("寵物出現時唸名字", false, { voice.greetPets }) { voice.greetPets = it },
        "VOICE_ALERTS" to VoiceToggle("警報、找到東西時唸出來", false, { voice.alerts }) { voice.alerts = it },
        "CUSTOM_ITEMS" to VoiceToggle("自訂物品偵測（鑰匙、眼鏡…）", false, { p7.customItems }) { p7.customItems = it; customItemsChanged = true },
        "GESTURES" to VoiceToggle("手勢控制", false, { p7.gestures }) { p7.gestures = it },
        "GESTURE_FAMILY_ONLY" to VoiceToggle("只接受登記的家人比手勢", true, { p7.gestureFamilyOnly }) { p7.gestureFamilyOnly = it },
        "PINCH_ZOOM" to VoiceToggle("捏合連續縮放手勢", false, { p7.gesturePinchZoom }) { p7.gesturePinchZoom = it },
        "SWAP_HANDS" to VoiceToggle("手勢左右手對調", false, { p7.gestureSwapHands }) { p7.gestureSwapHands = it },
        "SOUND_LABEL" to VoiceToggle("畫面上顯示聽到的聲音", false, { sound.showLabel }) { sound.showLabel = it },
        "PET_VOICE" to VoiceToggle("寵物叫時唸名字", false, { sound.petVoice }) { sound.petVoice = it },
        "FALL" to VoiceToggle("跌倒、躺在地上偵測", true, { robot.fall }) { robot.fall = it },
        "SCENE" to VoiceToggle("場景辨識（房間、火煙、地上有水）", true, { robot.scene }) { robot.scene = it },
        "FIRE_ALERT" to VoiceToggle("火焰、濃煙警報", true, { robot.fireAlert }) { robot.fireAlert = it },
        "WATER_ALERT" to VoiceToggle("地上有水提醒", false, { robot.waterAlert }) { robot.waterAlert = it },
        "OBSTACLES" to VoiceToggle("地上障礙物偵測", false, { robot.obstacles }) { robot.obstacles = it; customItemsChanged = true },
        "DEPTH" to VoiceToggle("估距離", false, { robot.depth }) { robot.depth = it },
        "VOICEPRINT" to VoiceToggle("聽聲音認出是誰在說話（聲紋）", false, { sound.voicePrint }) { sound.voicePrint = it; if (it) voicePrint.ensureModel() },
    )

    /** 鸚鵡模式「AI 回覆」 */
    /** 商店模式：客人來說歡迎光臨、離開說謝謝光臨（語音播報關著也念） */
    val shop = ShopGreeter()

    // 先生／小姐：用場景辨識的 MobileCLIP 看客人的臉（看不到臉就看上半身），不確定就只說「您好」。
    // 自己開一份模型（場景辨識在另一條執行緒用它的那份），商店模式打開、第一次歡迎時才載入
    private var genderClip: SceneClip? = null
    private var genderVocab: SceneVocab? = null
    private var genderBmp: Bitmap? = null
    private var genderError = false

    private fun genderOf(o: TrackedObject, faces: List<FaceLabel>, bitmap: Bitmap, rotation: Int): String? {
        if (genderError) return null
        return try {
            val clip = genderClip ?: SceneClip(context).also { genderClip = it }
            val vocab = genderVocab ?: SceneVocab(context).also { genderVocab = it }
            val f = faces.firstOrNull { f ->
                val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
                cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom
            }
            val crop = if (f != null) {
                // 臉放大 1.6 倍（含頭髮、脖子），和測試用的 FairFace 照片差不多
                val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
                val hw = (f.right - f.left) * 0.8f; val hh = (f.bottom - f.top) * 0.8f
                SceneClip.cropBox(bitmap, rotation, cx - hw, cy - hh, cx + hw, cy + hh, genderBmp)
            } else {
                SceneClip.cropBox(bitmap, rotation, o.left, o.top, o.right, o.top + (o.bottom - o.top) * 0.45f, genderBmp)
            }
            genderBmp = crop
            vocab.gender(clip.embed(crop))
        } catch (t: Throwable) {
            Log.e(TAG, "分辨先生小姐失敗", t)
            genderError = true
            null
        }
    }

    /** 熟客和來客統計（只存在手機） */
    val customers = Customers(context)
    /** 臉的追蹤 ID → 上次記熟客的時間、是哪位客人（同一張臉 2 秒記一次） */
    private val custSeenAt = HashMap<Int, Long>()
    private val custOf = HashMap<Int, Customers.Customer>()
    private var custSweepAt = 0L

    private fun faceIn(o: TrackedObject, faces: List<FaceLabel>) = faces.firstOrNull { f ->
        val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
        cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom
    }

    /** 商店模式每一幀（分析執行緒，主鏡頭和第二鏡頭各自的 ShopGreeter） */
    private fun shopFrame(sh: ShopGreeter, now: Long, objects: List<TrackedObject>, faces: List<FaceLabel>, bitmap: Bitmap, rotation: Int, pets: Set<Int> = emptySet()) {
        shopHoursTick()
        if (sh === shop) {
            zoneShotTick(bitmap, rotation)
            if (voice.shopZone) zoneCheck(now, objects, faces)     // 打烊後也看（當保全）
        }
        if (voice.shopLoiter) loiterCheck(sh, now, objects, faces) else sh.loiter.reset()
        if (shopClosed()) { sh.reset(); return }     // 打烊了：不歡迎、不算來客
        if (sh === shop && voice.shopHeat) heatFrame(now, objects, faces, bitmap, rotation)
        if (voice.shopPet) petCheck(now, objects, pets)
        if (sh.onArrive == null) sh.onArrive = { n -> customers.arrived(n) }
        if (sh === shop) { extrasTick(now); weeklyTick(); reserveTick() }
        val regulars = voice.shopRegulars
        if (regulars) {
            // 記下看到的客人（陌生人的臉；家人＝店員不記）
            for (f in faces) {
                val e = f.embedding ?: continue
                if (now - (custSeenAt[f.trackId] ?: 0L) < 2_000L) continue
                custSeenAt[f.trackId] = now
                val (c, newVisit) = customers.see(e)
                custOf[f.trackId] = c
                if (newVisit) regularArrived(c)
            }
            // 剛聽到外語、畫面上只有一位客人：記住他說這個語言（下次來直接用這個語言歡迎）
            if (heardLangAt > 0 && now - heardLangAt < 5_000L) {
                val seen = faces.filter { it.embedding != null }
                if (seen.size == 1) custOf[seen[0].trackId]?.let { it.lang = guestLang; heardLangAt = 0L }
            } else heardLangAt = 0L
            if (custSeenAt.size > 300) { custSeenAt.clear(); custOf.clear() }
            // 鏡頭前（10 秒內）的熟客：給 AI 看（名字、備註）
            regularsHere = custOf.entries.filter { now - (custSeenAt[it.key] ?: 0L) < 10_000L && it.value.visits >= Customers.REGULAR_VISITS }
                .map { it.value }.distinct()
            if (now - custSweepAt > 60_000L) { custSweepAt = now; customers.sweep() }
        }
        // 等著看清楚臉再歡迎：認出是店員就不說；看到臉就看是不是熟客；最多等 1.5 秒
        sh.pending?.let { p ->
            val o = objects.firstOrNull { it.id == p.targetId }
            val f = o?.let { faceIn(it, faces) }
            when {
                f?.state == FaceLabel.State.KNOWN -> sh.pending = null
                f?.embedding != null -> { sh.pending = null; welcome(o, faces, bitmap, rotation, custOf[f.trackId]) }
                o == null || now - p.at >= 1_500L -> { sh.pending = null; welcome(o, faces, bitmap, rotation, null) }
            }
        }
        val before = sh.count
        val ev = sh.update(now, objects, faces)
        // 客人都走了：看有沒有忘了東西（有就說「您的手機好像忘了拿喔」代替謝謝光臨）
        val left = if (voice.shopLeftBehind && before > 0 && sh.count == 0) sh.left.left(now) else emptyList()
        ev?.let { (e, who) ->
            if (e == ShopGreeter.Event.WELCOME && regulars && who != null) {
                val f = faceIn(who, faces)
                if (f?.embedding != null) welcome(who, faces, bitmap, rotation, custOf[f.trackId])
                else if (f?.state != FaceLabel.State.KNOWN) sh.pending = ShopGreeter.Pending(now, who.id)
            } else if (!(e == ShopGreeter.Event.THANKS && left.isNotEmpty())) shopSay(e, who, faces, bitmap, rotation)
        }
        if (left.isNotEmpty()) leftBehindAlert(left)
        if (voice.shopLeftBehind) {
            // 拿在人身上的不算（剩下的人是店員）
            val persons = objects.filter { it.cls == Labels.PERSON }
            val items = objects.mapNotNull { o ->
                if (o.cls == Labels.PERSON) return@mapNotNull null
                val n = Labels.name(o.cls)
                if (n !in LeftBehind.BELONGINGS) return@mapNotNull null
                val cx = (o.left + o.right) / 2; val cy = (o.top + o.bottom) / 2
                if (persons.any { p -> cx >= p.left && cx <= p.right && cy >= p.top && cy <= p.bottom }) null else Triple(n, cx, cy)
            }
            sh.left.frame(now, sh.count, items)
        }
        if (before > 0 && sh.count == 0) guestLangAt = 0L      // 客人都走了（謝謝光臨說完）：換回中文
        if (sh === shop) {
            val n = shop.count + (second?.takeIf { secondOn }?.shop?.count ?: 0)
            noStaffTick(now, n)
            announceTick(now, n)
        }
    }

    // ---- 店員打卡 ----
    val staffClock = StaffClock(context)

    /** 認出一位家人（店員）：記上班、下班時間；今天第一次看到可以推播 */
    private fun staffSeen(name: String) {
        if (!voice.shopGreet || !voice.shopClock) return
        val now = System.currentTimeMillis()
        if (!staffClock.see(name, now)) return
        val text = "$name ${StaffClock.hm(now)} 到店"
        listener?.onGesture("🕘 $text（上班打卡）")
        if (voice.shopClockPush && more.pushEnabled && more.pushTopic.isNotBlank()) notifier.push("🕘 上班打卡", text, "clock")
    }

    // ---- 客滿提醒 ----
    private var fullAt = 0L

    /** 客人超過設定的人數：跟新來的客人說客滿（代替歡迎光臨）；回傳 true＝客滿了 */
    private fun shopFull(): Boolean {
        val cap = voice.shopCapacity
        if (cap <= 0) return false
        val n = shop.count + (second?.takeIf { secondOn }?.shop?.count ?: 0)
        if (n <= cap) return false
        val lang = guestLang()
        val text = ShopPhrases.full(lang, voice.shopQueue)
        speaker.say(text, force = true, lang = lang)
        listener?.onGesture("🈵 $text（現在 $n 位，上限 $cap 位）")
        val now = SystemClock.elapsedRealtime()
        if (now - fullAt > 10 * 60_000L && more.pushEnabled && more.pushTopic.isNotBlank())
            notifier.push("🈵 客滿", "店裡現在有 $n 位客人（上限 $cap 位）", "no_entry")
        fullAt = now
        return true
    }

    // ---- 寵物入店提醒 ----
    private var petSince = 0L
    private var petLast = 0L
    private var petDone = false

    /** 看到沒登記的貓狗（店裡自己養的不算）待了 1 秒 → 提醒一次；2 分鐘沒看到才重新算 */
    private fun petCheck(now: Long, objects: List<TrackedObject>, registered: Set<Int>) {
        val pets = objects.filter { (it.cls == Labels.CAT || it.cls == Labels.DOG) && it.id !in registered }
        if (pets.isEmpty()) return
        if (petSince == 0L || now - petLast > 120_000L) { petSince = now; petDone = false }
        petLast = now
        if (petDone || now - petSince < 1_000L) return
        petDone = true
        val dog = pets.any { it.cls == Labels.DOG }
        val lang = guestLang()
        val text = if (voice.shopPetMode == "welcome") ShopPhrases.petWelcome(lang, dog, voice.shopPetText) else ShopPhrases.petRule(lang, voice.shopPetText)
        speaker.say(text, force = true, lang = lang)
        listener?.onGesture("🐾 $text")
        if (voice.shopPetPush && more.pushEnabled && more.pushTopic.isNotBlank()) {
            val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
            notifier.push("🐾 有寵物進店", "看到一隻${if (dog) "狗" else "貓"}（$t）", "dog")
        }
    }

    // ---- 人潮熱區圖（只看主鏡頭） ----
    val heatmap = Heatmap(context)
    private var heatAt = 0L

    private fun heatFrame(now: Long, objects: List<TrackedObject>, faces: List<FaceLabel>, bitmap: Bitmap, rotation: Int) {
        val dt = if (heatAt == 0L) 0L else (now - heatAt).coerceAtMost(1_000L)
        heatAt = now
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }
        val persons = objects.filter { it.cls == Labels.PERSON }
        val pts = persons.filter { o ->
            family.none { f ->
                val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
                cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom
            }
        }.map { (it.left + it.right) / 2 to (it.top + it.bottom) / 2 }
        heatmap.add(pts, dt)
        // 背景：沒有人的時候拍（不會拍到客人），10 分鐘更新一次
        if (persons.isEmpty() && System.currentTimeMillis() - heatmap.bgAt > 10 * 60_000L) heatmap.saveBackground(bitmap, rotation)
    }

    // ---- 徘徊提醒 ----
    private fun loiterCheck(sh: ShopGreeter, now: Long, objects: List<TrackedObject>, faces: List<FaceLabel>) {
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }
        val points = objects.filter { o ->
            o.cls == Labels.PERSON && family.none { f ->
                val cx = (f.left + f.right) / 2; val cy = (f.top + f.bottom) / 2
                cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom
            }
        }.map { (it.left + it.right) / 2 to (it.top + it.bottom) / 2 }
        val stayed = sh.loiter.frame(now, points, voice.shopLoiterMin * 60_000L) ?: return
        val min = (stayed / 60_000L).coerceAtLeast(1)
        val closed = shopClosed()
        val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
        listener?.onGesture("👀 有人在同一個地方待了 $min 分鐘")
        if (!closed && voice.shopLoiterSay) { val lang = guestLang(); speaker.say(ShopPhrases.loiter(lang), force = true, lang = lang) }
        if (more.pushEnabled && more.pushTopic.isNotBlank())
            notifier.push("👀 有人徘徊", "有人在同一個地方待了 $min 分鐘（$t${if (closed) "，已打烊" else ""}）", "eyes")
    }

    // ---- 排隊叫號 ----
    val queue = ShopQueue(context)

    fun queueChanged() = listener?.onQueue(queue.called, queue.waiting)

    /** 客人拿號碼；回傳要對客人說的話 */
    fun queueTake(lang: String = guestLang()): String {
        val (n, ahead) = queue.take(lang)
        queueChanged()
        return ShopPhrases.queueTake(lang, n, ahead)
    }

    /** 叫下一號（店員）：叮咚＋念號碼（外國客人再用他的語言念一次）；回傳給店員看的結果 */
    fun queueNext(): String {
        val n = queue.next() ?: return "目前沒有人在等".also { speaker.say(it, force = true) }
        queueCalled(n)
        return "叫 $n 號（還有 ${queue.waiting} 位在等）"
    }

    /** 再叫一次現在的號碼 */
    fun queueAgain(): String {
        val n = queue.called.takeIf { it > 0 } ?: return "還沒有叫號".also { speaker.say(it, force = true) }
        queueCalled(n)
        return "再叫一次 $n 號"
    }

    private fun queueCalled(n: Int) {
        Chime.play()
        speaker.say(ShopPhrases.queueCall("zh", n), force = true, lang = "zh")
        val l = queue.langOf(n)
        if (l != "zh") speaker.say(ShopPhrases.queueCall(l, n), force = true, lang = l)
        speaker.say(ShopPhrases.queueCall("zh", n), force = true, lang = "zh")      // 叫號念兩次
        queueChanged()
    }

    fun queueStatus(lang: String = guestLang()) = ShopPhrases.queueStatus(lang, queue.called, queue.waiting)

    /** 叫號要店員：鏡頭前（15 秒內）有登記的家人，或沒登記任何家人 */
    private fun staffHere(who: String? = null) = who != null || faceDb.count() == 0 || familyOnCamera(15_000).isNotEmpty()

    /** 客人忘了東西：跟客人說、門口叮咚、推播給店員 */
    private fun leftBehindAlert(items: List<String>) {
        val lang = guestLang()
        val text = ShopPhrases.leftBehind(lang, items)
        speaker.say(text, force = true, lang = lang)
        Chime.play()
        listener?.onGesture("🧳 $text")
        if (more.pushEnabled && more.pushTopic.isNotBlank()) {
            val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
            notifier.push("🧳 客人可能忘了東西", "${items.joinToString("、")}（$t，客人剛離開）", "luggage")
        }
    }

    // ---- 櫃台沒人：有客人、但一段時間沒看到店員（登記的家人） ----
    private var waitSince = 0L
    private var noStaffAt = 0L
    private var noStaffDone = false

    private fun noStaffTick(now: Long, n: Int) {
        if (!voice.shopNoStaff || faceDb.count() == 0) return
        if (n == 0) { waitSince = 0L; noStaffDone = false; return }
        if (waitSince == 0L) waitSince = now
        val staffAt = familySeen.values.maxOrNull() ?: 0L
        if (now - staffAt < 3_000L) { noStaffDone = false; return }     // 店員在：重新算
        val from = maxOf(waitSince, staffAt)
        if (noStaffDone || now - from < voice.shopNoStaffSec * 1000L || now - noStaffAt < 3 * 60_000L) return
        noStaffDone = true; noStaffAt = now
        lastStaffCall = now                      // 客人接著說「找店員」不用再叫一次
        val lang = guestLang()
        val text = ShopPhrases.staffComing(lang)
        Chime.play()
        speaker.say(text, force = true, lang = lang)
        val sec = (now - from) / 1000
        listener?.onGesture("🙋 櫃台沒人：客人等了 $sec 秒")
        if (more.pushEnabled && more.pushTopic.isNotBlank()) {
            val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
            val l = if (lang != "zh") "，說${ShopPhrases.LANGS[lang]}" else ""
            notifier.push("🙋 櫃台沒人", "有 $n 位客人等了 $sec 秒，沒看到店員（$t$l）", "raising_hand")
        }
    }

    // ---- 定時廣播、打烊前提醒（有客人才念） ----
    private var presentSince = 0L
    private var announceAt = 0L
    private var announceIdx = 0
    private var lastCallDay = ""

    private fun announceTick(now: Long, n: Int) {
        if (n == 0) { presentSince = 0L; return }
        if (presentSince == 0L) presentSince = now
        if (shopClosed() || speaker.busy()) return
        if (voice.shopLastCall && voice.shopHours) {
            val cal = java.util.Calendar.getInstance()
            val minute = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
            val close = ShopGreeter.parseHm(voice.shopClose)
            val today = Customers.day(System.currentTimeMillis())
            if (close != null && voice.shopOpen.trim() != voice.shopClose.trim() && lastCallDay != today) {
                val diff = (close - minute + 24 * 60) % (24 * 60)
                if (diff in 1..10) {
                    lastCallDay = today
                    val lang = guestLang()
                    val text = ShopPhrases.lastCall("zh", diff)
                    speaker.say(text, force = true, lang = "zh")
                    if (lang != "zh") speaker.say(ShopPhrases.lastCall(lang, diff), force = true, lang = lang)
                    listener?.onGesture("📢 $text")
                    return
                }
            }
        }
        if (!voice.shopAnnounce || now - presentSince < 20_000L) return
        if (announceAt != 0L && now - announceAt < voice.shopAnnounceMin * 60_000L) return
        val lines = voice.shopAnnounceText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return
        val text = lines[announceIdx % lines.size]
        announceIdx++; announceAt = now
        speaker.say(text, force = true)
        listener?.onGesture("📢 $text")
    }

    /** 現在鏡頭前的熟客（給 AI；分析執行緒更新） */
    @Volatile private var regularsHere: List<Customers.Customer> = emptyList()

    // ---- 營業時間：打烊報告、打烊後變保全 ----
    private var hoursCheckAt = 0L
    @Volatile private var lastStaffCall = 0L

    /** 現在是設定的營業時間以外 */
    fun shopClosed(): Boolean = voice.shopHours && voice.shopHoursState == "closed"

    /** 每 20 秒看一次：營業狀態變了就切換（開店 → 接待；打烊 → 報告、保全） */
    private fun shopHoursTick() {
        if (!voice.shopHours) return
        val now = System.currentTimeMillis()
        if (now - hoursCheckAt < 20_000L) return
        hoursCheckAt = now
        val cal = java.util.Calendar.getInstance()
        val minute = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val open = ShopGreeter.isOpen(voice.shopOpen, voice.shopClose, minute) ?: return
        val state = if (open) "open" else "closed"
        val last = voice.shopHoursState
        if (state == last) return
        voice.shopHoursState = state
        val first = last.isEmpty()            // 剛打開營業時間：只套用狀態，不報告
        val push = more.pushEnabled && more.pushTopic.isNotBlank()
        if (open) {
            if (voice.shopGuard) settings.strangerAlert = false     // 客人都是「陌生人」，營業時間不警報
            if (!first) listener?.onGesture("🏪 開店了：切換成接待模式")
        } else {
            customers.sweep()
            if (!first && voice.shopReport && push) {
                // 營業到隔天（例如 18:00～02:00）：報告的是開店那天
                val o = ShopGreeter.parseHm(voice.shopOpen) ?: 0
                val day = if (minute < o) now - 24 * 3600_000L else now
                val staff = if (voice.shopClock) staffClock.dayText(day).takeIf { it.isNotEmpty() }?.let { "\n店員出勤：$it" } ?: "" else ""
                // 月底最後一天：加上這個月的出勤總計
                val cal2 = java.util.Calendar.getInstance().apply { timeInMillis = day }
                val lastDay = cal2.get(java.util.Calendar.DAY_OF_MONTH) == cal2.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
                val month = if (voice.shopClock && lastDay) "\n" + staffClock.monthText(Customers.day(day).take(7)) else ""
                notifier.push("📊 今日來客報告", customers.report(day) + staff + month, "bar_chart")
            }
            if (voice.shopGuard) {
                settings.strangerAlert = true
                if (!first) {
                    listener?.onGesture("🔒 已打烊：切換成保全模式（陌生人出現會警報）")
                    if (push) notifier.push("🔒 已打烊", "已切換成保全模式：陌生人出現會通知", "lock")
                }
            }
        }
    }

    /** 叫店員：門口叮咚＋推播；30 秒內只叫一次。回傳要對客人說的話 */
    fun callStaff(lang: String = guestLang()): String {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStaffCall < 30_000L) return ShopPhrases.staffCalled(lang, already = true)
        lastStaffCall = now
        Chime.play()
        if (more.pushEnabled && more.pushTopic.isNotBlank()) {
            val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
            val l = if (lang != "zh") "，說${ShopPhrases.LANGS[lang]}" else ""
            notifier.push("🙋 客人找店員", "門口客人需要幫忙（$t$l）", "raising_hand")
        }
        return ShopPhrases.staffCalled(lang, already = false)
    }

    /** 商店模式給助理的說明、店家資料、今天來客（沒開商店模式就空字串） */
    private fun shopContext(): String {
        if (!voice.shopGreet) return ""
        val sb = StringBuilder()
        sb.append("【商店模式】這台裝置現在放在店門口當接待，")
        sb.append(if (shopClosed()) "現在已經打烊。" else "現在營業中。")
        sb.append("客人可能直接問問題、不會叫你的名字：客人問店家的事（營業時間、價格、商品、怎麼走、廁所、Wi-Fi…）也要回，用「您」、有禮貌；" +
            "照下面的店家資料回答，資料裡沒有的就說不確定、請客人問店員，不要編。客人要找店員、要結帳、需要幫忙 → action 給 CALL_STAFF。" +
            "外國客人用英語、日語、韓語問，就用同樣的語言回答（店家資料是中文也要翻成客人的語言）。\n")
        sb.append(customers.summary()).append('\n')
        if (voice.shopRegulars) regularsHere.takeIf { it.isNotEmpty() }?.let { rs ->
            sb.append("鏡頭前的熟客（可以親切地稱呼、參考備註，但不要把備註直接念出來）：")
            sb.append(rs.take(5).joinToString("；") { c -> "${c.label}（第 ${c.visits} 次來${if (c.note.isNotEmpty()) "，備註：${c.note}" else ""}）" })
            sb.append('\n')
        }
        if (voice.shopQueue) sb.append("排隊叫號：客人要排隊、候位、取號 → action 給 QUEUE_TAKE；店員說叫下一號 → QUEUE_NEXT；再叫一次 → QUEUE_AGAIN；問排到哪裡 → QUEUE_STATUS。" +
            "現在叫到 ${queue.called} 號，還有 ${queue.waiting} 位在等。\n")
        if (voice.shopReserve) reservations.contextText().takeIf { it.isNotEmpty() }?.let { sb.append(it).append("\n") }
        holiday()?.let { sb.append("今天是節日：${it.zh}，可以順便祝福客人。\n") }
        voice.shopInfo.trim().takeIf { it.isNotEmpty() }?.let { sb.append("店家資料：\n").append(it) }
        return sb.toString().trimEnd()
    }

    /** 熟客這次來店第一次看到：門口「叮咚」、推播給店員（每次來店一次） */
    private fun regularArrived(c: Customers.Customer) {
        // 訂位、生日、集點：等歡迎光臨說完再說（最多等 3 秒）
        extraRes = if (voice.shopReserve && c.name.isNotEmpty()) reservations.match(c.name) else null
        if (extraRes != null || (voice.shopBirthday && c.birthday.isNotEmpty()) || voice.shopStamp) { extraC = c; extraAt = SystemClock.elapsedRealtime() }
        if (c.visits < voice.shopNotifyVisits && c.name.isEmpty() && c.note.isEmpty()) return
        if (c.visits < Customers.REGULAR_VISITS) return
        if (voice.shopChime) Chime.play()
        val who = if (voice.shopNotifyName) c.label else "客人 #${c.id}"
        val text = regularText(c, who)
        listener?.onGesture("⭐ $text")
        if (voice.shopNotify && more.pushEnabled && more.pushTopic.isNotBlank()) notifier.push("⭐ 熟客到店", text, tags = "star")
    }

    /** 「王先生（第 5 次來，上次 12/3，平均待 15 分鐘）」 */
    private fun regularText(c: Customers.Customer, who: String): String {
        val parts = mutableListOf("第 ${c.visits} 次來")
        if (c.prevSeen > 0) parts += "上次 " + java.text.SimpleDateFormat("M/d", java.util.Locale.TAIWAN).format(java.util.Date(c.prevSeen))
        val done = c.visits - 1                       // 這次還沒結束，平均用之前幾次
        if (done > 0 && c.totalMs > 0) parts += "平均待 ${(c.totalMs / done / 60_000L).coerceAtLeast(1)} 分鐘"
        val note = if (c.note.isNotEmpty() && voice.shopNotifyName) "。備註：${c.note}" else ""
        return "$who 到店（${parts.joinToString("，")}）$note"
    }

    /** 歡迎一位客人：熟客說「歡迎再次光臨」（有取名字就叫名字），好久沒來加「好久不見」 */
    private fun welcome(target: TrackedObject?, faces: List<FaceLabel>, bitmap: Bitmap, rotation: Int, c: Customers.Customer?) {
        if (shopFull()) return
        val back = c != null && c.visits >= 2
        // 熟客上次說外語：這次直接用那個語言歡迎
        val lang = if (voice.shopForeign) c?.lang ?: "zh" else "zh"
        val named = back && c!!.name.isNotEmpty()
        val g = if (!named && voice.shopGender && target != null) (c?.gender ?: genderOf(target, faces, bitmap, rotation)?.also { c?.gender = it }) else null
        val long = back && c!!.prevSeen > 0 && System.currentTimeMillis() - c.prevSeen > 14 * 24 * 3600_000L
        val text = withHoliday(lang, ShopPhrases.welcome(lang, g, back, long, c?.name ?: ""))
        speaker.say(text, force = true, lang = lang)
        if (lang == "zh" && voice.shopWelcomeEn) speaker.say("Welcome!", force = true, lang = "en")
        listener?.onGesture("🛎️ $text" + if (back) "（${c!!.label}，第 ${c.visits} 次來）" else "")
        if (c != null && extraC === c) visitExtras(c)
    }

    // ---- 熟客生日問候、來店集點 ----
    @Volatile private var extraC: Customers.Customer? = null
    private var extraAt = 0L

    private fun extrasTick(now: Long) {
        val c = extraC ?: return
        if (now - extraAt > 3_000L) visitExtras(c)
    }

    /** 這位客人這次來店：生日祝福、集點（每次來店一次） */
    private fun visitExtras(c: Customers.Customer) {
        extraC = null
        val lang = if (voice.shopForeign) c.lang ?: guestLang() else "zh"
        extraRes?.let { extraRes = null; reserveArrived(it, lang, "認出熟客") }
        val push = more.pushEnabled && more.pushTopic.isNotBlank()
        val who = if (voice.shopNotifyName) c.label else "客人 #${c.id}"
        if (voice.shopBirthday && customers.birthdayDue(c)) {
            val text = ShopPhrases.birthday(lang, c.name)
            speaker.say(text, force = true, lang = lang)
            listener?.onGesture("🎂 $text")
            val md = c.birthday.replace('-', '/').trimStart('0')
            if (push) notifier.push("🎂 壽星到店", "$who 生日（$md）到店，可以準備小驚喜", "birthday")
        }
        if (voice.shopStamp) {
            val goal = voice.shopStampGoal.coerceAtLeast(2)
            val st = c.stamps
            if (st >= goal) {
                val text = ShopPhrases.stampFull(lang, goal, voice.shopStampReward)
                speaker.say(text, force = true, lang = lang)
                customers.redeem(c)
                listener?.onGesture("🎁 $text（${c.label}）")
                if (voice.shopChime) Chime.play()
                val reward = voice.shopStampReward.trim().ifEmpty { "集點好禮" }
                if (push) notifier.push("🎁 集點兌換", "$who 集滿 $goal 點，請送上$reward", "gift")
            } else {
                if (st == goal - 1) speaker.say(ShopPhrases.stampAlmost(lang), force = true, lang = lang)
                listener?.onGesture("🎟️ ${c.label} 集點 $st／$goal")
            }
        }
    }

    // ---- 訂位接待 ----
    val reservations = ShopReservations(context)
    @Volatile private var extraRes: ShopReservations.Reservation? = null
    private var reserveAt = 0L

    /** 訂位的客人到了：歡迎、叮咚、推播帶位 */
    fun reserveArrived(r: ShopReservations.Reservation, lang: String, via: String) {
        reservations.setArrived(r.id, true)
        val text = ShopPhrases.reserveWelcome(lang, r.name, r.time, r.size)
        speaker.say(text, force = true, lang = lang)
        Chime.play()
        listener?.onGesture("📅 $text")
        if (more.pushEnabled && more.pushTopic.isNotBlank()) notifier.push("📅 訂位客人到了", "${r.label}，請帶位（$via）", "calendar")
    }

    /** 客人說「我有訂位」：名字對得上就帶位，對不上請店員確認 */
    private fun reserveHeard(t: String, lang: String) {
        val r = reservations.matchText(t) ?: reservations.onlyOne()
        if (r != null) { reserveArrived(r, lang, "客人說的"); return }
        val text = ShopPhrases.reserveUnknown(lang)
        speaker.say(text, force = true, lang = lang)
        Chime.play()
        listener?.onGesture("📅 $text")
        if (more.pushEnabled && more.pushTopic.isNotBlank()) notifier.push("📅 客人說有訂位", "門口客人說：「${t.take(40)}」，請去確認", "calendar")
    }

    /** 每 30 秒：過了 15 分鐘還沒到的訂位，推播提醒一次 */
    private fun reserveTick() {
        val now = System.currentTimeMillis()
        if (now - reserveAt < 30_000L) return
        reserveAt = now
        if (!voice.shopReserve) return
        for (r in reservations.dueNoShows(now)) {
            listener?.onGesture("📅 ${r.label} 還沒到")
            if (more.pushEnabled && more.pushTopic.isNotBlank()) notifier.push("📅 訂位還沒到", "${r.label}，已經過了 15 分鐘", "hourglass")
        }
    }

    // ---- 節日問候 ----
    fun holiday(): Holidays.Holiday? = if (voice.shopHoliday) Holidays.today(customDate = voice.shopHolidayDate, customText = voice.shopHolidayText) else null

    /** 歡迎前面加節日問候（「新年快樂，恭喜發財，早安，歡迎光臨」） */
    private fun withHoliday(lang: String, text: String): String {
        val h = holiday() ?: return text
        return if (lang == "zh") "${h.zh}，$text" else "${h.hello(lang)} $text"
    }

    // ---- 邀請留評論 ----
    private var reviewAt = 0L

    /** 邀請留評論的話（沒開是 null）；有評論網址就在畫面上顯示 QR Code */
    private fun reviewInvite(lang: String): String? {
        if (!voice.shopReview) return null
        reviewAt = SystemClock.elapsedRealtime()
        val qr = voice.shopReviewUrl.isNotBlank()
        if (qr) listener?.onReview(true)
        listener?.onGesture("⭐ 邀請留評論")
        return ShopPhrases.reviewAsk(lang, qr)
    }

    // ---- 櫃台禁區提醒 ----
    @Volatile var zoneShotWanted = false
    private var zoneSince = 0L
    private var zoneLast = 0L
    private var zoneAlertAt = 0L
    private var zoneDone = false

    /** 設定禁區要用的畫面：下一幀轉正、縮小，交給畫面 */
    private fun zoneShotTick(bitmap: Bitmap, rotation: Int) {
        if (!zoneShotWanted) return
        zoneShotWanted = false
        try {
            val scale = 640f / maxOf(bitmap.width, bitmap.height)
            val m = android.graphics.Matrix().apply { postScale(scale, scale); postRotate(rotation.toFloat()) }
            listener?.onZoneShot(Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true))
        } catch (e: Exception) { Log.e(TAG, "禁區畫面失敗", e) }
    }

    /** 不是店員的人（身體中心）在禁區格子裡待了 2 秒 → 提醒；人還在的話每分鐘再提醒 */
    private fun zoneCheck(now: Long, objects: List<TrackedObject>, faces: List<FaceLabel>) {
        val cells = voice.shopZoneCells
        if (cells.length != ZONE_COLS * ZONE_ROWS || '1' !in cells) return
        val inside = objects.any { o ->
            if (o.cls != Labels.PERSON || faceIn(o, faces)?.state == FaceLabel.State.KNOWN) return@any false
            val cx = ((o.left + o.right) / 2).coerceIn(0f, 0.999f); val cy = ((o.top + o.bottom) / 2).coerceIn(0f, 0.999f)
            cells[(cy * ZONE_ROWS).toInt() * ZONE_COLS + (cx * ZONE_COLS).toInt()] == '1'
        }
        if (!inside) return
        if (zoneSince == 0L || now - zoneLast > 5_000L) { zoneSince = now; zoneDone = false }
        zoneLast = now
        if (zoneDone && now - zoneAlertAt > 60_000L) zoneDone = false
        if (zoneDone || now - zoneSince < 2_000L) return
        zoneDone = true; zoneAlertAt = now
        val closed = shopClosed()
        val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
        if (!closed && voice.shopZoneSay) { val lang = guestLang(); speaker.say(ShopPhrases.zoneWarn(lang), force = true, lang = lang) }
        Chime.play()
        listener?.onGesture(if (closed) "🚨 打烊後有人進入員工區" else "🚫 有人進入員工區")
        if (more.pushEnabled && more.pushTopic.isNotBlank()) {
            if (closed) notifier.push("🚨 打烊後有人進入員工區", "$t 有人進入設定的員工區，請確認", "rotating_light")
            else notifier.push("🚫 有人進入員工區", "$t 不是店員的人進入員工區", "no_entry_sign")
        }
    }

    // ---- 滿意度調查 ----
    @Volatile private var surveyUntil = 0L

    fun surveyOpen(): Boolean = SystemClock.elapsedRealtime() < surveyUntil

    /** 客人回答了（score：2 滿意、1 普通、0 不滿意；via：說的、比手勢、點螢幕）。一次只收一個回答 */
    fun surveyAnswer(score: Int, via: String): Boolean {
        if (!voice.shopSurvey) return false
        if (!surveyOpen() && via != "點螢幕") return false
        surveyUntil = 0L
        listener?.onSurvey(false)
        customers.survey(score)
        val lang = guestLang()
        val text = ShopPhrases.surveyReply(lang, score)
        speaker.say(text, force = true, lang = lang)
        if (score == 2) reviewInvite(lang)?.let { speaker.say(it, force = true, lang = lang) }
        val face = when (score) { 2 -> "😊 滿意"; 1 -> "😐 普通"; else -> "😞 不滿意" }
        listener?.onGesture("$face（$via）")
        if (score == 0) {
            Chime.play()
            if (voice.shopSurveyPush && more.pushEnabled && more.pushTopic.isNotBlank()) {
                val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.TAIWAN).format(java.util.Date())
                notifier.push("😞 客人不滿意", "剛離開的客人說不滿意（$t，$via），可以去了解一下", "disappointed")
            }
        }
        return true
    }

    // ---- 每週營業報告 ----
    private var weeklyAt = 0L

    /** 每分鐘看一次：星期一 8 點以後，推播上週報告（每週一次） */
    private fun weeklyTick() {
        val now = System.currentTimeMillis()
        if (now - weeklyAt < 60_000L) return
        weeklyAt = now
        if (!voice.shopWeekly || !more.pushEnabled || more.pushTopic.isBlank()) return
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        // 這週的星期一
        val back = (cal.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7
        val monday = Customers.day(now - back * 24 * 3600_000L)
        if (voice.shopWeeklyLast == monday) return
        if (back == 0 && cal.get(java.util.Calendar.HOUR_OF_DAY) < 8) return
        voice.shopWeeklyLast = monday
        val last = now - (back + 7) * 24 * 3600_000L
        if (customers.week(last).sumOf { it.second.total } == 0) return     // 上週沒資料（剛開始用）
        notifier.push("📈 上週營業報告", weekText(last), "chart_with_upwards_trend")
    }

    /** 上週星期一（當天這個時間） */
    fun lastWeekStart(now: Long = System.currentTimeMillis()): Long {
        val back = (java.util.Calendar.getInstance().apply { timeInMillis = now }.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7
        return now - (back + 7) * 24 * 3600_000L
    }

    /** 週報全文（來客＋店員出勤） */
    fun weekText(startMs: Long): String {
        val days = (0 until 7).map { Customers.day(startMs + it * 24 * 3600_000L) }
        val staff = if (voice.shopClock) staffClock.rangeText(days.first(), days.last()) else null
        return customers.weekReport(startMs) + (staff?.let { "\n$it" } ?: "")
    }

    // ---- 外語接待：聽到客人說英日韓就換那個語言（10 分鐘沒再聽到、或客人都走了就換回中文） ----
    @Volatile private var guestLang = "zh"
    @Volatile private var guestLangAt = 0L
    @Volatile private var heardLangAt = 0L

    /** 現在接待用的語言 */
    fun guestLang(): String =
        if (voice.shopForeign && SystemClock.elapsedRealtime() - guestLangAt < 10 * 60_000L) guestLang else "zh"

    /** 字幕聽到一句（字幕執行緒）：認不出是家人說的外語 → 換成那個語言 */
    private fun heardLang(text: String, who: String?): String {
        val l = Speaker.langOf(text)
        if (who == null && l != "zh" && voice.shopGreet && voice.shopForeign) {
            guestLang = l; guestLangAt = SystemClock.elapsedRealtime(); heardLangAt = guestLangAt
        }
        return l
    }

    /** 商店模式要說的話（分析執行緒）：時段問候＋先生／小姐 */
    private fun shopSay(ev: ShopGreeter.Event, target: TrackedObject?, faces: List<FaceLabel>, bitmap: Bitmap, rotation: Int) {
        val lang = guestLang()
        val text = when (ev) {
            ShopGreeter.Event.WELCOME -> return welcome(target, faces, bitmap, rotation, null)
            ShopGreeter.Event.WELCOME_MANY -> if (shopFull()) return else withHoliday(lang, ShopPhrases.welcomeMany(lang))
            ShopGreeter.Event.THANKS -> if (voice.shopSurvey) {
                surveyUntil = SystemClock.elapsedRealtime() + 30_000L
                listener?.onSurvey(true)
                ShopPhrases.surveyAsk(lang)
            } else {
                // 節日祝福；沒開滿意度調查時，30 分鐘最多邀請一次留評論
                val h = holiday()
                var s = ShopPhrases.thanks(lang) + (h?.let { if (lang == "zh") "，${it.wish}" else " ${it.hello(lang)}" } ?: "")
                if (voice.shopReview && SystemClock.elapsedRealtime() - reviewAt > 30 * 60_000L) reviewInvite(lang)?.let { s += if (lang == "zh") "。$it" else " $it" }
                s
            }
            ShopGreeter.Event.CARE -> if (voice.shopCare) ShopPhrases.care(lang) else return
        }
        speaker.say(text, force = true, lang = lang)
        if (lang == "zh" && ev == ShopGreeter.Event.WELCOME_MANY && voice.shopWelcomeEn) speaker.say("Welcome, everyone!", force = true, lang = "en")
        listener?.onGesture("🛎️ $text")
    }

    /** 助理對每個家人的記憶（只存在手機） */
    val personMemory = PersonMemory(context)
    /** 最近看到的登記家人（名字 → 時間），助理只送鏡頭前那個人的記憶 */
    private val familySeen = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun familyOnCamera(withinMs: Long = 10_000): List<String> {
        val now = SystemClock.elapsedRealtime()
        return familySeen.filter { now - it.value < withinMs }.keys.sorted()
    }
    /** 聲紋：聽聲音認出是哪個家人在說話 */
    val voicePrint = VoicePrint(context)

    /** 這句話是誰說的（字幕執行緒）：先聽聲音認；家人「單獨」在鏡頭前（2 秒內）就學他的聲音 */
    private fun speakerOf(audio: FloatArray): String? {
        if (!sound.voicePrint) return null
        val emb = voicePrint.embed(audio) ?: return null
        val voice = voicePrint.identify(emb)
        val cam = familyOnCamera(2_000)
        if (cam.size == 1 && (voice == null || voice == cam[0]) && voicePrint.learn(cam[0], emb)) return cam[0]
        return voice
    }
    val responder = Responder(sound, { location() }, { t -> speaker.parrot(t) }, { a -> voiceAction = a },
        voiceToggles.mapValues { it.value.label }, personMemory, { familyOnCamera() },
        { shopContext() })
    /** 說話指令（AI 回覆給的），下一幀在分析執行緒做（和手勢一樣） */
    @Volatile private var voiceAction: String? = null
    val places = HomePlaces(context)
    private var sceneMonitor: SceneMonitor? = null
    private var fallDetector: FallDetector? = null
    private var fallError: String? = null
    private var depthEstimator: DepthEstimator? = null
    private val homeTracker = ObjectTracker(startId = 2_000_000)
    private var homeObjects: List<TrackedObject> = emptyList()
    private var userItems: List<Int> = emptyList()
    private var homeItems: List<Int> = emptyList()
    private var customRun = 0L
    private var sumPose = 0f; private var nPose = 0
    private var lastRobotText: String? = null
    private var lastObstacleCast = 0L
    private var lastObstacleKey = ""
    /** 這一幀前方的障礙物（名稱, 距離） */
    @Volatile var obstacles: List<Pair<String, Float?>> = emptyList(); private set

    private var detector: Detector? = null
    private var facePipeline: FacePipeline? = null
    private var petPipeline: PetPipeline? = null
    private var faceError: String? = null
    private var petError: String? = null
    private var customDetector: CustomDetector? = null
    private var customError: String? = null
    private var customObjects: List<TrackedObject> = emptyList()
    private var gesture: GestureControl? = null
    private var gestureError: String? = null
    private var lastGestureShown: String? = null
    private val gestureMap = GestureMap(context)
    private var handSeenAt = 0L
    private var pinchAllowed = false
    private var pinchZoom0 = 1f
    private var pinchShown = 0f
    private var frameNo = 0L
    private var frameBitmap: Bitmap? = null

    // ---- 畫面送來的要求（UI 執行緒寫、分析執行緒讀）----
    @Volatile var requestBenchmark = false
    @Volatile var requestBackend: Backend? = null
    @Volatile var pendingFaceEnroll: String? = null
    @Volatile var pendingPetEnroll: Pair<Int, String>? = null
    @Volatile var pendingCancel = false
    /** 找東西：正在找的類別（null = 沒在找） */
    @Volatile var searchCls: Int? = null
    /** 自訂物品清單改了（畫面設定後設為 true） */
    @Volatile var customItemsChanged = true

    val currentBackend: Backend? get() = detector?.backend

    // ---- 統計 ----
    private var windowStart = 0L
    private var frames = 0
    private var sumPre = 0f; private var sumInfer = 0f; private var sumPost = 0f
    private var sumFace = 0f
    private var sumCustom = 0f; private var nCustom = 0
    private var sumGesture = 0f; private var nGesture = 0
    private var statsText = ""

    init {
        CustomVocab.load(context)
        alerts.onAlert = { msg ->
            val l = listener
            if (l != null) l.onAlert(msg)
            if (voice.alerts) speaker.say(msg, urgent = true)
            // 畫面不在前景（背景執行）才發系統通知；推播到家人手機則不論前景背景
            notifier.alert(msg, localNotification = l == null)
        }
    }

    fun analyze(image: ImageProxy) {
        val arrivedAt = SystemClock.elapsedRealtime()   // 錄影記錄用：這幀進來的時間
        closePendingSecond()
        image.use {
            val det = try {
                ensureDetector(image)
            } catch (e: Throwable) {
                Log.e(TAG, "模型載入失敗", e)
                listener?.onMessage("模型載入失敗：${e.message}")
                return
            }

            val enrolling = pendingFaceEnroll != null || pendingPetEnroll != null ||
                facePipeline?.isEnrolling == true || petPipeline?.isEnrolling == true
            if (!enrolling && !governor.shouldProcess(SystemClock.elapsedRealtime())) return

            val bitmap = toBitmap(image)
            val rotation = image.imageInfo.rotationDegrees
            remoteShare.frame(0, bitmap, rotation)
            val r = det.detect(bitmap, rotation)
            val objects = tracker.update(r.detections)
            frameNo++

            // 自訂物品：共用同一張輸入圖，每隔幾幀跑一次；中間的幀沿用上次結果
            val custom = runCustom(det, r)
            val allObjects = if (custom.isEmpty()) objects else objects + custom

            if (pendingCancel) {
                pendingCancel = false
                facePipeline?.cancelEnroll()
                petPipeline?.cancelEnroll()
            }

            // 人臉：有人（或正在登記人臉）才跑
            val faces = ensureFacePipeline()?.let { fp ->
                pendingFaceEnroll?.let { pendingFaceEnroll = null; fp.startEnroll(it) }
                fp.process(bitmap, rotation, objects.any { it.cls == Labels.PERSON })
            } ?: FaceResult(emptyList(), 0f)

            // 寵物：有貓狗（或正在登記寵物）才跑
            val petNames = ensurePetPipeline()?.let { pp ->
                pendingPetEnroll?.let { (c, n) -> pendingPetEnroll = null; pp.startEnroll(c, n) }
                pp.process(bitmap, rotation, objects, r.frameWidth, r.frameHeight)
            } ?: emptyMap()

            // 手勢：有人在畫面上時每 2 幀辨識一次，沒人時每 6 幀（手很靠近鏡頭時可能認不出人）
            runGesture(bitmap, rotation, objects, faces.faces, allObjects, petNames)
            voiceAction?.let { voiceAction = null; runVoiceAction(it, bitmap, rotation, faces.faces, allObjects, petNames) }

            // 居家機器人：場景（房間、火煙水、檢查點）、距離、跌倒、障礙物
            val distances = runRobot(bitmap, rotation, objects, allObjects, faces.faces)

            // 找東西：記住位置；搜尋中的東西出現就通知
            memory.update(allObjects, bitmap, rotation, location(), System.currentTimeMillis())
            searchCls?.let { c ->
                if (allObjects.any { it.cls == c }) {
                    searchCls = null
                    val where = location().takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
                    alerts.found("🔍 找到了：${Labels.name(c)}$where")
                }
            }

            visiblePets = allObjects.mapNotNull { o -> petNames[o.id]?.let { o.cls to it } }
            alerts.check(objects, faces.faces, bitmap, rotation)
            run {
                val t = SystemClock.elapsedRealtime()
                for (f in faces.faces) if (f.state == FaceLabel.State.KNOWN) f.name?.let { familySeen[it] = t; staffSeen(it) }
            }
            speaker.greet(faces.faces, petNames.values)
            if (voice.shopGreet) shopFrame(shop, SystemClock.elapsedRealtime(), objects, faces.faces, bitmap, rotation, petNames.keys)

            val now = SystemClock.elapsedRealtime()
            if (allObjects.isNotEmpty() || faces.faces.isNotEmpty()) governor.reportActivity(now)
            if (windowStart == 0L) windowStart = now
            frames++
            sumPre += r.preMs; sumInfer += r.inferMs; sumPost += r.postMs; sumFace += faces.ms
            if (now - windowStart >= 1000) {
                val fps = frames * 1000f / (now - windowStart)
                statsText = ("%s\n處理 %.1f fps（%s）\n前處理 %.1f ms\n推論   %.1f ms\n" +
                    "後處理 %.1f ms\n人臉   %.1f ms（已登記 %d 人、%d 隻寵物）\n%s").format(
                    det.backend.label, fps, governor.mode,
                    sumPre / frames, sumInfer / frames, sumPost / frames,
                    sumFace / frames, faceDb.count(), petDb.count(),
                    customStats() +
                        (if (nGesture > 0) "手勢   %.1f ms（%d 次）\n".format(sumGesture / nGesture, nGesture) else "") +
                        (if (alerts.paused) "警報暫停中\n" else "") +
                        (faceError?.let { "人臉模型錯誤：$it\n" } ?: "") +
                        (petError?.let { "寵物模型錯誤：$it\n" } ?: "") +
                        (customError?.let { "自訂物品模型錯誤：$it\n" } ?: "") +
                        (gestureError?.let { "手勢模型錯誤：$it\n" } ?: "") +
                        soundStats() + robotStats() +
                        (if (location().isNotEmpty()) "位置：${location()}\n" else "") +
                        (if (secondOn) "第二鏡頭 %.1f fps\n".format(secondFps) else "") +
                        powerMonitor.read(),
                )
                resetStats()
                windowStart = now
            }
            recordingLog?.let { log ->
                runCatching { log.frame(arrivedAt, allObjects, faces.faces, petNames, r.frameWidth, r.frameHeight) }
            }
            listener?.onFrame(
                Frame(allObjects, faces.faces, petNames, r.frameWidth, r.frameHeight,
                    if (statsText.isEmpty()) det.backend.label else statsText, distances)
            )
        }
    }

    // ---- 模型載入 ----

    private fun ensureDetector(image: ImageProxy): Detector {
        if (requestBenchmark) {
            requestBenchmark = false
            requestBackend = null
            selector.clearDisabled()   // 使用者按「重新測速」：之前停用的也重新試
            detector?.close()
            detector = null
            return runBenchmark(image)
        }
        requestBackend?.let { want ->
            requestBackend = null
            if (want != detector?.backend) {
                detector?.close()
                detector = null
                try {
                    return selector.open(want).also { detector = it; selector.choose(want) }
                } catch (e: Throwable) {
                    Log.w(TAG, "${want.label} 無法使用", e)
                    selector.markBad(want, "手動切換時無法開啟")
                    listener?.onToast("${want.label} 無法使用")
                }
            }
        }
        detector?.let { return it }
        selector.saved()?.let { saved ->
            try {
                return selector.open(saved).also { detector = it }
            } catch (e: Throwable) {
                Log.w(TAG, "${saved.label} 無法使用，重新測速", e)
                selector.markBad(saved, "開啟時失敗")
            }
        }
        return runBenchmark(image)
    }

    private fun runBenchmark(image: ImageProxy): Detector {
        val d = selector.benchmarkAll(toBitmap(image), image.imageInfo.rotationDegrees) { msg ->
            listener?.onMessage(msg)
        }
        detector = d
        resetStats()
        listener?.onToast("測速完成，使用 ${d.backend.label}")
        return d
    }

    private fun ensureFacePipeline(): FacePipeline? {
        facePipeline?.let { return it }
        if (faceError != null) return null
        return try {
            FacePipeline(context, faceDb).also { fp ->
                fp.onEnrollStatus = { msg, done -> listener?.onEnrollStatus(msg, done) }
                facePipeline = fp
            }
        } catch (e: Throwable) {
            Log.e(TAG, "人臉模型載入失敗", e)
            faceError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    private fun ensurePetPipeline(): PetPipeline? {
        petPipeline?.let { return it }
        if (petError != null) return null
        return try {
            PetPipeline(context, petDb).also { pp ->
                pp.onEnrollStatus = { msg, done -> listener?.onEnrollStatus(msg, done) }
                petPipeline = pp
            }
        } catch (e: Throwable) {
            Log.e(TAG, "寵物模型載入失敗", e)
            petError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    private fun resetStats() {
        windowStart = 0L
        frames = 0
        sumPre = 0f; sumInfer = 0f; sumPost = 0f; sumFace = 0f
        sumCustom = 0f; nCustom = 0; sumGesture = 0f; nGesture = 0
        sumPose = 0f; nPose = 0
    }

    private fun customStats(): String {
        val cd = customDetector ?: return ""
        if (nCustom == 0) return ""
        return "自訂   %.1f ms（%s，%d 種，每 %d 幀）\n".format(
            sumCustom / nCustom, if (cd.usesGpu) "GPU" else "CPU", cd.itemCount, customEvery())
    }

    // ---- 自訂物品 ----

    private fun customEvery() = p7.customEvery * if (settings.powerSave) 2 else 1

    private fun runCustom(det: Detector, r: DetectResult): List<TrackedObject> {
        val wantUser = p7.customItems
        val wantHome = robot.obstacles
        if (!wantUser && customObjects.isNotEmpty()) { customObjects = emptyList(); customTracker.clear() }
        if (!wantHome && homeObjects.isNotEmpty()) { homeObjects = emptyList(); homeTracker.clear() }
        if (!wantUser && !wantHome) return emptyList()
        val cd = ensureCustomDetector(det) ?: return emptyList()
        if (customItemsChanged) {
            customItemsChanged = false
            userItems = CustomVocab.selected(context)
            // 居家詞彙裡已經是使用者自訂物品的就不重複
            homeItems = HOME_SET.map { CustomVocab.indexOf(it) }.filter { it >= 0 && it !in userItems }
            customTracker.clear(); homeTracker.clear()
            customObjects = emptyList(); homeObjects = emptyList()
        }
        // 兩組詞彙（使用者的自訂物品、居家障礙物）輪流跑
        val sets = ArrayList<Int>(2)
        if (wantUser && userItems.isNotEmpty()) sets += 0
        if (wantHome && homeItems.isNotEmpty()) sets += 1
        if (sets.isEmpty()) return emptyList()
        if (frameNo % customEvery() != 0L) {
            customObjects = customObjects.map { if (it.isNew) it.copy(isNew = false) else it }
            homeObjects = homeObjects.map { if (it.isNew) it.copy(isNew = false) else it }
            return customObjects + homeObjects
        }
        val which = sets[(customRun++ % sets.size).toInt()]
        cd.setItems(if (which == 0) userItems else homeItems)
        val t = System.nanoTime()
        val dets = try {
            cd.detect(det.input, r.letterbox)
        } catch (e: Throwable) {
            Log.e(TAG, "自訂物品偵測失敗", e)
            customError = e.message ?: e.javaClass.simpleName
            cd.close(); customDetector = null
            return emptyList()
        }
        sumCustom += (System.nanoTime() - t) / 1e6f; nCustom++
        if (which == 0) customObjects = customTracker.update(dets) else homeObjects = homeTracker.update(dets)
        return customObjects + homeObjects
    }

    private fun ensureCustomDetector(det: Detector): CustomDetector? {
        customDetector?.let { return it }
        if (customError != null || CustomVocab.names.isEmpty()) return null   // 自訂物品和障礙物共用
        return try {
            // 自訂物品模型只能用 OpenCL（OpenGL 沒有它需要的 BATCH_MATMUL / TRANSPOSE），其他情況用 CPU
            CustomDetector(context, det.backend.gpu.takeIf { it == GpuDelegateFactory.Options.GpuBackend.OPENCL }).also { customDetector = it; customItemsChanged = true }
        } catch (e: Throwable) {
            Log.e(TAG, "自訂物品模型載入失敗", e)
            customError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    // ---- 手勢 ----

    private fun runGesture(
        bitmap: Bitmap, rotation: Int, objects: List<TrackedObject>, faces: List<FaceLabel>,
        allObjects: List<TrackedObject>, petNames: Map<Int, String>,
    ) {
        // 滿意度調查開著時，手勢控制關著也跑（看 👍 👎）
        val survey = voice.shopGreet && voice.shopSurvey && surveyOpen()
        if ((!p7.gestures && !survey) || gestureError != null) return
        val now = SystemClock.elapsedRealtime()
        // 畫面上有手時每幀都跑（揮手、捏合縮放才跟得上）；有人時每 2 幀；沒人時每 6 幀（手很靠近鏡頭時可能認不出人）
        val every = when {
            now - handSeenAt < 1500 -> 1
            objects.any { it.cls == Labels.PERSON } -> 2
            else -> 6
        }
        if (frameNo % every != 0L) return
        val g = gesture ?: try {
            GestureControl(context).also { gesture = it }
        } catch (e: Throwable) {
            Log.e(TAG, "手勢模型載入失敗", e)
            gestureError = e.message ?: e.javaClass.simpleName
            return
        }
        g.swapHands = p7.gestureSwapHands
        val res = try {
            g.process(bitmap, rotation)
        } catch (e: Throwable) {
            Log.e(TAG, "手勢辨識失敗", e)
            gestureError = e.message ?: e.javaClass.simpleName
            return
        }
        sumGesture += res.ms; nGesture++
        if (res.handVisible) handSeenAt = now
        if (res.current != lastGestureShown) {
            lastGestureShown = res.current
            res.current?.let { listener?.onGesture(it) }
        }
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }.mapNotNull { it.name }
        val blocked = p7.gestureFamilyOnly && family.isEmpty()

        val fired0 = res.triggered
        if (survey && family.isEmpty() && (fired0 == "Thumb_Up" || fired0 == "Thumb_Down")) {
            surveyAnswer(if (fired0 == "Thumb_Up") 2 else 0, "比手勢")
            return
        }
        if (!p7.gestures) return

        // 🤏 捏合連續縮放
        res.pinchScale?.let { sc ->
            if (!p7.gesturePinchZoom) return
            if (res.pinchStarted) {
                pinchAllowed = !blocked
                if (blocked) { listener?.onGesture("手勢只接受登記的家人（設定可改）"); return }
                pinchZoom0 = cameraActions?.currentZoom() ?: 1f
                pinchShown = 0f
            }
            if (!pinchAllowed || sc.isNaN()) return
            // 兩指距離變 2 倍 → 放大約 2.8 倍（比較不用張很開）
            val z = cameraActions?.gestureZoomTo(pinchZoom0 * Math.pow(sc.toDouble(), 1.5).toFloat()) ?: return
            if (kotlin.math.abs(z - pinchShown) >= 0.1f) {
                pinchShown = z
                listener?.onGesture("${GestureControl.PINCH_LABEL} %.1f×".format(z))
            }
            return
        }

        val fired = res.triggered ?: return
        val name = "${GestureControl.handLabel(res.hand)} ${GestureControl.LABELS[fired] ?: fired}"
        if (blocked) {
            listener?.onGesture("手勢只接受登記的家人（設定可改）")
            return
        }
        if (p7.gestureBroadcast) {
            context.sendBroadcast(
                Intent(ACTION_GESTURE).putExtra("gesture", fired)
                    .putExtra("hand", if (res.hand == 'L') "left" else "right")
                    .putExtra("person", family.firstOrNull() ?: "")
            )
        }
        val action = gestureMap.get(fired, res.hand)
        val reply = gestureAction(action, faces, allObjects, petNames, bitmap, rotation, family.firstOrNull())
            ?: return
        listener?.onGesture("$name：$reply")
    }

    /** 說話指令：和手勢的動作相同；錄影分成開始／停止 */
    private fun runVoiceAction(
        cmd: String, bitmap: Bitmap, rotation: Int, faces: List<FaceLabel>,
        allObjects: List<TrackedObject>, petNames: Map<Int, String>,
    ) {
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }.mapNotNull { it.name }
        val recording = cameraActions?.recordingNow() == true
        val target = cmd.substringAfter(':', "")
        val reply = when {
            cmd.startsWith("SET_ON:") || cmd.startsWith("SET_OFF:") -> {
                val t = voiceToggles[target] ?: return
                val on = cmd.startsWith("SET_ON:")
                when {
                    // 關掉保護功能：聲音分不出是誰，設定「只接受家人」時要看得到家人才行（和暫停警報一樣）
                    !on && t.safety && p7.gestureFamilyOnly && family.isEmpty() -> "關掉「${t.label}」要家人在鏡頭前說"
                    t.get() == on -> "「${t.label}」本來就是${if (on) "開" else "關"}的"
                    else -> { t.set(on); "已${if (on) "打開" else "關掉"}「${t.label}」" }
                }.also { speaker.parrot(it) }
            }
            cmd.startsWith("FIND:") -> findByVoice(target).also { speaker.parrot(it) }
            cmd.startsWith("LOCATION:") -> {
                more.location = target
                (if (robot.scene && sceneMonitor?.room != null) "好，位置設成$target（場景辨識認得出房間時會用認到的房間）"
                else "好，現在位置是$target").also { speaker.parrot(it) }
            }
            // 暫停警報很重要：和手勢一樣，設定「只接受家人」時要看得到家人才行（聲音分不出是誰）
            cmd == "PAUSE_ALERTS" && p7.gestureFamilyOnly && family.isEmpty() ->
                "暫停警報要家人在鏡頭前說".also { speaker.parrot(it) }
            cmd == "CALL_STAFF" -> callStaff().also { speaker.parrot(it) }
            cmd.startsWith("QUEUE_") && !voice.shopQueue -> "排隊叫號沒有打開（設定 → 語音播報 → 排隊叫號）".also { speaker.parrot(it) }
            cmd == "QUEUE_TAKE" -> queueTake().also { speaker.say(it, force = true, lang = guestLang()) }
            cmd == "QUEUE_STATUS" -> queueStatus().also { speaker.say(it, force = true, lang = guestLang()) }
            (cmd == "QUEUE_NEXT" || cmd == "QUEUE_AGAIN") && !staffHere() -> "叫號要店員在鏡頭前說".also { speaker.parrot(it) }
            cmd == "QUEUE_NEXT" -> queueNext()
            cmd == "QUEUE_AGAIN" -> queueAgain()
            cmd == "RECORD_START" && recording -> "已經在錄影了".also { speaker.parrot(it) }
            cmd == "RECORD_STOP" && !recording -> "現在沒有在錄影".also { speaker.parrot(it) }
            else -> {
                val a = when (cmd) {
                    "RECORD_START", "RECORD_STOP" -> GestureAction.RECORD
                    else -> runCatching { GestureAction.valueOf(cmd) }.getOrNull() ?: return
                }
                gestureAction(a, faces, allObjects, petNames, bitmap, rotation, family.firstOrNull()) ?: return
            }
        }
        listener?.onGesture("🗣️ $reply")
    }

    /** 說「幫我找○○」：先說上次在哪裡看到，再開始找（看到時提醒） */
    private fun findByVoice(name: String): String {
        val custom = if (p7.customItems) CustomVocab.selected(context).map { CustomVocab.BASE + it } else emptyList()
        val all = custom + ObjectMemory.FINDABLE
        val key = name.trim().removePrefix("我的").removeSuffix("在哪裡").removeSuffix("在哪")
        val cls = all.firstOrNull { Labels.name(it) == key }
            ?: all.firstOrNull { Labels.name(it).contains(key) || key.contains(Labels.name(it)) }
            ?: return "我還不會認「$key」，可以在名單的自訂物品裡加"
        searchCls = cls
        val label = Labels.name(cls)
        val seen = memory.all().firstOrNull { it.cls == cls }
        val last = seen?.let { s ->
            val min = (System.currentTimeMillis() - s.time) / 60_000
            val ago = if (min < 1) "剛剛" else if (min < 60) "${min}分鐘前" else if (min < 48 * 60) "${min / 60}小時前" else "${min / 1440}天前"
            "，上次是${ago}${if (s.location.isNotEmpty()) "在${s.location}" else ""}看到的"
        } ?: ""
        return "好，開始找$label$last。看到時會告訴你"
    }

    private fun gestureAction(
        action: GestureAction, faces: List<FaceLabel>, objects: List<TrackedObject>, petNames: Map<Int, String>,
        bitmap: Bitmap, rotation: Int, person: String?,
    ): String? = when (action) {
        GestureAction.NONE -> null
        GestureAction.DESCRIBE -> describeScene(faces, objects, petNames).also { speaker.say(it) }
        GestureAction.PAUSE_ALERTS -> if (alerts.paused) {
            alerts.pausedUntil = 0L
            "警報恢復".also { speaker.say(it) }
        } else {
            alerts.pausedUntil = SystemClock.elapsedRealtime() + PAUSE_MS
            "警報暫停十分鐘（再比一次恢復）".also { speaker.say("警報暫停十分鐘") }
        }
        GestureAction.PHOTO -> if (cameraActions?.gesturePhoto() == true) {
            "拍照".also { speaker.say("拍照") }   // 高解析度照片，存好後另外顯示
        } else {
            // 背景中或手機不支援同時拍照：存辨識用的畫面（解析度較低）
            (if (alerts.savePhoto(bitmap, rotation, "photo")) "已拍照，存在相簿 Pictures/VisionApp"
            else "拍照失敗").also { speaker.say(it.substringBefore('，')) }
        }
        GestureAction.STOP -> {
            speaker.stop()
            searchCls = null
            "停止語音、取消找東西"
        }
        GestureAction.RECENT -> {
            val now = System.currentTimeMillis()
            val list = memory.all().take(3)
            (if (list.isEmpty()) "還沒有找東西的紀錄"
            else list.joinToString("；") { s ->
                val min = (now - s.time) / 60_000
                val ago = if (min < 1) "剛剛" else if (min < 60) "${min}分鐘前" else "${min / 60}小時前"
                Labels.name(s.cls) + ago + (if (s.location.isNotEmpty()) "在${s.location}" else "") + "看到"
            }).also { speaker.say(it) }
        }
        GestureAction.RECORD -> (cameraActions?.gestureRecord() ?: "無法錄影").also { speaker.say(it) }
        GestureAction.ZOOM_STEP -> (cameraActions?.gestureZoom() ?: "無法縮放").also { speaker.say(it) }
        GestureAction.ZOOM_IN -> (cameraActions?.gestureZoomBy(1) ?: "無法縮放").also { speaker.say(it) }
        GestureAction.ZOOM_OUT -> (cameraActions?.gestureZoomBy(-1) ?: "無法縮放").also { speaker.say(it) }
        GestureAction.ZOOM_RESET -> {
            cameraActions?.gestureZoomTo(1f)
            "回到 1 倍".also { speaker.say(it) }
        }
        GestureAction.FLIP -> (cameraActions?.gestureFlip() ?: "無法切換鏡頭").also { speaker.say(it) }
        GestureAction.BRIGHTER -> (cameraActions?.gestureExposure(1) ?: "無法調整亮度").also { speaker.say(it) }
        GestureAction.DARKER -> (cameraActions?.gestureExposure(-1) ?: "無法調整亮度").also { speaker.say(it) }
        GestureAction.EXPOSURE_RESET -> (cameraActions?.gestureExposure(0) ?: "無法調整亮度").also { speaker.say(it) }
        GestureAction.TIME -> {
            val c = java.util.Calendar.getInstance()
            "現在 ${c.get(java.util.Calendar.HOUR_OF_DAY)} 點 ${c.get(java.util.Calendar.MINUTE)} 分".also { speaker.say(it) }
        }
        GestureAction.BATTERY -> {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ("電量百分之 $pct" + if (bm.isCharging) "，充電中" else "").also { speaker.say(it) }
        }
        GestureAction.CALL_FAMILY -> {
            notifier.alert("🤙 ${person ?: "有人"}比了打電話的手勢，可能需要幫忙")
            (if (more.pushEnabled) "已通知家人" else "已發出通知（推播沒開，只有這支手機）").also { speaker.say("已通知家人") }
        }
        GestureAction.QUEUE_NEXT -> queueNext()
        GestureAction.VOICE_TOGGLE -> if (voice.enabled) {
            speaker.say("語音播報關閉")
            voice.enabled = false
            "語音播報關閉"
        } else {
            voice.enabled = true
            "語音播報開啟".also { speaker.say(it) }
        }
    }

    /** 「我看到：爸爸、咪咪、剪刀」 */
    private fun describeScene(faces: List<FaceLabel>, objects: List<TrackedObject>, petNames: Map<Int, String>): String {
        // 重要的先念：危險物品 → 人（家人名字、陌生人、其他人）→ 寵物 → 其他東西（大的先，最多 5 種）；再說在哪個房間
        val danger = objects.filter { it.cls == Labels.KNIFE || it.cls == Labels.SCISSORS }.map { Labels.name(it.cls) }.distinct()
        val parts = ArrayList<String>()
        val family = faces.filter { it.state == FaceLabel.State.KNOWN }.mapNotNull { it.name }.distinct()
        parts += family
        val strangers = faces.count { it.state == FaceLabel.State.STRANGER }
        if (strangers > 0) parts += "${strangers}位陌生人"
        val others = objects.count { it.cls == Labels.PERSON } - family.size - strangers
        if (others > 0) parts += if (parts.isEmpty()) "${others}個人" else "還有${others}個人"
        parts += petNames.values.distinct()
        val counts = LinkedHashMap<String, Int>()
        for (o in objects.sortedByDescending { (it.right - it.left) * (it.bottom - it.top) }) {
            if (o.cls == Labels.PERSON || o.id in petNames || o.cls == Labels.KNIFE || o.cls == Labels.SCISSORS) continue
            val n = Labels.name(o.cls)
            counts[n] = (counts[n] ?: 0) + 1
        }
        counts.entries.take(5).forEach { (n, c) -> parts += if (c > 1) "${c}個$n" else n }
        if (counts.size > 5) parts[parts.size - 1] = parts.last() + "等"
        val room = location().takeIf { it.isNotEmpty() }?.let { "在$it，" } ?: ""
        val warn = if (danger.isNotEmpty()) "注意，畫面上有${danger.joinToString("和")}。" else ""
        return warn + when {
            parts.isNotEmpty() -> room + "我看到：" + parts.joinToString("、")
            warn.isEmpty() -> room + "畫面上沒有看到東西"
            else -> ""
        }
    }

    /** RGBA 畫面轉 Bitmap，重複使用同一個 Bitmap。 */
    private fun toBitmap(image: ImageProxy, second: Boolean = false): Bitmap {
        val plane = image.planes[0]
        if (plane.rowStride != image.width * 4) return image.toBitmap()
        var bmp = if (second) secondBitmap else frameBitmap
        if (bmp == null || bmp.width != image.width || bmp.height != image.height) {
            bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
            if (second) secondBitmap = bmp else frameBitmap = bmp
        }
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        return bmp
    }

    // ---- 雙鏡頭：第二個鏡頭 ----
    // 和主鏡頭在同一條分析執行緒上輪流跑（共用物體模型）；有自己的追蹤、人臉、寵物、警報（陌生人、危險物品）。
    // 家人打招呼、商店模式、找東西的記憶、搜尋和主鏡頭共用。手勢、自訂物品、居家機器人、錄影只有主鏡頭。

    private inner class Second {
        val tracker = ObjectTracker(startId = 3_000_000)
        var face: FacePipeline? = null
        var pet: PetPipeline? = null
        val alerts = AlertManager(context, settings).also { a -> a.onAlert = { msg -> this@VisionEngine.alerts.onAlert?.invoke(msg) } }
        val shop = ShopGreeter()
        var lastAt = 0L
        var frames = 0; var windowStart = 0L
        fun close() { face?.close(); pet?.close() }
    }
    private var second: Second? = null
    /** 雙鏡頭開著（VisionService 綁好第二個鏡頭時設定）；關掉後晚到的幀不再處理 */
    @Volatile var secondOn = false
    private var secondBitmap: Bitmap? = null
    /** 第二個鏡頭的處理速度（給統計） */
    @Volatile var secondFps = 0f; private set

    /** 第二個鏡頭的一幀（分析執行緒） */
    fun analyzeSecond(image: ImageProxy) {
        image.use {
            closePendingSecond()
            if (!secondOn) return
            val det = detector ?: return            // 主鏡頭載入模型之後才開始
            val now = SystemClock.elapsedRealtime()
            val s = second ?: Second().also { second = it }
            // 和主鏡頭搶同一條執行緒：最多 10 fps，偏熱、省電、閒置時更慢
            val minGap = when {
                governor.mode.contains("熱") -> 500L
                governor.mode != "全速" -> 250L
                else -> 100L
            }
            if (now - s.lastAt < minGap) return
            s.lastAt = now

            val bitmap = toBitmap(image, second = true)
            val rotation = image.imageInfo.rotationDegrees
            remoteShare.frame(1, bitmap, rotation)
            val r = det.detect(bitmap, rotation)
            val objects = s.tracker.update(r.detections)
            val fp = s.face ?: (if (faceError == null) try { FacePipeline(context, faceDb, startTrackId = 3_000_000).also { s.face = it } } catch (e: Throwable) { null } else null)
            val faces = fp?.process(bitmap, rotation, objects.any { it.cls == Labels.PERSON })?.faces ?: emptyList()
            val pp = s.pet ?: (if (petError == null) try { PetPipeline(context, petDb).also { s.pet = it } } catch (e: Throwable) { null } else null)
            val petNames = pp?.process(bitmap, rotation, objects, r.frameWidth, r.frameHeight) ?: emptyMap()

            memory.update(objects, bitmap, rotation, location(), System.currentTimeMillis())
            searchCls?.let { c ->
                if (objects.any { it.cls == c }) {
                    searchCls = null
                    alerts.found("🔍 找到了：${Labels.name(c)}（另一個鏡頭）")
                }
            }
            s.alerts.pausedUntil = alerts.pausedUntil
            s.alerts.check(objects, faces, bitmap, rotation)
            for (f in faces) if (f.state == FaceLabel.State.KNOWN) f.name?.let { familySeen[it] = now; staffSeen(it) }
            speaker.greet(faces, petNames.values)
            if (voice.shopGreet) shopFrame(s.shop, now, objects, faces, bitmap, rotation, petNames.keys)
            if (objects.isNotEmpty() || faces.isNotEmpty()) governor.reportActivity(now)

            if (s.windowStart == 0L) s.windowStart = now
            s.frames++
            if (now - s.windowStart >= 1000) { secondFps = s.frames * 1000f / (now - s.windowStart); s.frames = 0; s.windowStart = now }
            listener?.onSecondFrame(Frame(objects, faces, petNames, r.frameWidth, r.frameHeight, ""))
        }
    }

    /** 第二個鏡頭關掉了（在分析執行緒或主執行緒都可以；模型留到下次用時重開） */
    fun closeSecond() {
        secondOn = false
        val s = second ?: return
        second = null
        secondFps = 0f
        closingSecond = s       // 正在用的模型交給分析執行緒下一幀再關（不能在別的執行緒關）
        listener?.onSecondFrame(null)
    }
    @Volatile private var closingSecond: Second? = null
    private fun closePendingSecond() { closingSecond?.let { closingSecond = null; it.close() } }

    /** 只能在分析執行緒上呼叫 */
    // ---- 聲音辨識 ----

    val soundRunning: Boolean get() = soundMonitor?.isRunning == true
    val soundError: String? get() = soundMonitor?.error

    /** 開始聽（需要麥克風權限）。回傳是否成功開始 */
    @Synchronized fun startSound(): Boolean {
        val m = soundMonitor ?: SoundMonitor(context, soundGroups) { onSound(it) }.also { soundMonitor = it }
        attachCaptions()
        return m.start()
    }

    @Synchronized fun stopSound() {
        soundMonitor?.stop()
        listener?.onSound(null)
        listener?.onCaption(null)
    }

    // ---- 說話字幕 ----
    private var captioner: Captioner? = null
    val captionError: String? get() = captioner?.error

    /** 設定改了（或模型下載好了）時呼叫 */
    @Synchronized fun attachCaptions() {
        val want = sound.captions && Captioner.modelReady(context)
        if (want && sound.voicePrint) voicePrint.ensureModel()
        if (want && captioner == null) {
            captioner = Captioner(context, { t -> listener?.onCaption(t) }, { listener != null },
                onFinal = { t, who ->
                    val ai = sound.parrot && sound.parrotAi
                    val lang = heardLang(t, who)
                    // 沒開 AI 回覆時，商店模式自己聽「店員」「結帳」這些詞（開了交給 AI 判斷）
                    val q = !ai && voice.shopGreet && voice.shopQueue
                    // 滿意度調查開著：客人（不是店員）說「很好」「普通」「不滿意」
                    val sc = if (voice.shopGreet && voice.shopSurvey && who == null && surveyOpen()) ShopPhrases.surveyScore(t) else null
                    val reserve = voice.shopGreet && voice.shopReserve && who == null && !reservations.isEmpty() && ShopGreeter.RESERVE_WORDS.containsMatchIn(t)
                    if (reserve) {
                        reserveHeard(t, lang)
                    } else if (sc != null) {
                        surveyAnswer(sc, "說的")
                    } else if (q && ShopGreeter.QUEUE_NEXT_WORDS.containsMatchIn(t) && staffHere(who)) {
                        listener?.onGesture("🎫 ${queueNext()}")
                    } else if (q && ShopGreeter.QUEUE_AGAIN_WORDS.containsMatchIn(t) && staffHere(who)) {
                        listener?.onGesture("🎫 ${queueAgain()}")
                    } else if (q && who == null && ShopGreeter.QUEUE_STATUS_WORDS.containsMatchIn(t)) {
                        val r = queueStatus(lang); speaker.say(r, force = true, lang = lang); listener?.onGesture("🎫 $r")
                    } else if (q && who == null && ShopGreeter.QUEUE_TAKE_WORDS.containsMatchIn(t)) {
                        val r = queueTake(lang); speaker.say(r, force = true, lang = lang); listener?.onGesture("🎫 $r")
                    } else if (!ai && voice.shopGreet && voice.shopCallStaff && who == null && ShopGreeter.STAFF_WORDS.containsMatchIn(t)) {
                        val r = callStaff(lang); speaker.say(r, force = true, lang = lang); listener?.onGesture("🗣️ $r")
                    } else if (sound.parrot) { if (ai) responder.heard(t, who) else speaker.parrot(t) }
                },
                who = { a -> speakerOf(a) })
        } else if (!want && captioner != null) {
            captioner?.close(); captioner = null
            listener?.onCaption(null)
        }
        soundMonitor?.tap = captioner?.let { c -> { samples: FloatArray -> c.feed(samples, speaker.busy()) } }
    }

    private fun soundStats(): String {
        val m = soundMonitor ?: return ""
        return when {
            m.isRunning -> "聲音   %.1f ms（每 0.5 秒）\n".format(m.lastMs) +
                (captioner?.let { c -> c.error?.let { "字幕錯誤：$it\n" } ?: if (c.lastMs > 0) "字幕   %.0f ms（每句）\n".format(c.lastMs) else "" } ?: "")
            m.error != null -> "聲音辨識錯誤：${m.error}\n"
            else -> ""
        }
    }

    fun recentSounds(): List<Pair<Long, String>> = synchronized(soundLog) { soundLog.toList().reversed() }

    /** 聲音辨識結果（聲音執行緒） */
    private fun onSound(res: List<Pair<SoundGroups.Group, Float>>) {
        val now = SystemClock.elapsedRealtime()
        listener?.onSound(
            if (sound.showLabel && res.isNotEmpty())
                res.take(2).joinToString("　") { "🔊 ${it.first.name} ${(it.second * 100).toInt()}%" }
            else null
        )
        val alertKeys = sound.alertKeys ?: soundGroups.defaultAlertKeys
        val th = soundGroups.alertThreshold
        for ((g, score) in res) {
            val prev = soundSeen[g.key]
            soundSeen[g.key] = now
            if (prev == null || now - prev > 10_000) {
                synchronized(soundLog) {
                    soundLog.addLast(System.currentTimeMillis() to g.name)
                    while (soundLog.size > 50) soundLog.removeFirst()
                }
                governor.reportActivity(now)
            }
            // 警報：連續兩次（1.5 秒內）超過門檻，或一次就很確定，避免誤報
            if (g.key in alertKeys && score >= th) {
                val last = soundHitAt[g.key]
                soundHitAt[g.key] = now
                if (score >= 0.7f || (last != null && now - last <= 1500)) {
                    alerts.sound(g.key, "🔊 聽到${g.name}")
                }
            }
            if ((g.key == "dog" || g.key == "cat") && score >= th && sound.petVoice && voice.greetPets) {
                val cls = if (g.key == "dog") Labels.DOG else Labels.CAT
                val names = visiblePets.filter { it.first == cls }.map { it.second }.distinct()
                if (names.isNotEmpty() && now - lastPetCall > 30_000) {
                    lastPetCall = now
                    speaker.say("${names.joinToString("和")}在叫")
                }
            }
        }
    }

    // ---- 居家機器人 ----

    /** 目前位置：認出的房間優先，否則用設定（或機器人廣播）的位置 */
    fun location(): String = (if (robot.scene) sceneMonitor?.room else null) ?: more.location

    val currentRoom: String? get() = sceneMonitor?.room
    val roomTaught: Boolean get() = sceneMonitor?.roomTaught == true
    val sceneError: String? get() = sceneMonitor?.error
    val depthError: String? get() = depthEstimator?.error
    val fallErrorText: String? get() = fallError
    val lastCheckpoint: Pair<String, String>? get() = sceneMonitor?.lastCheckpoint

    private fun scene(): SceneMonitor = sceneMonitor ?: SceneMonitor(context, places, robot, object : SceneMonitor.Events {
        override fun onAlert(key: String, message: String, cooldownMs: Long) {
            if (alerts.event(key, message, cooldownMs)) robotCast("alert", org.json.JSONObject().put("key", key).put("message", message))
        }
        override fun onRoomChanged(room: String?) {
            robotCast("room", org.json.JSONObject().put("room", room ?: ""))
        }
        override fun onTeach(text: String, done: Boolean) { listener?.onEnrollStatus(text, done) }
        override fun onCheckpoint(cp: HomePlaces.Checkpoint, state: String) {}
    }).also { sceneMonitor = it }

    /** 開始教（房間、檢查點的狀態）；結果用 onEnrollStatus 顯示 */
    fun teach(t: SceneMonitor.Teach) = scene().startTeach(t)
    fun cancelTeach() = sceneMonitor?.cancelTeach()

    private fun runRobot(
        bitmap: Bitmap, rotation: Int, objects: List<TrackedObject>, allObjects: List<TrackedObject>, faces: List<FaceLabel>,
    ): Map<Int, Float> {
        val now = SystemClock.elapsedRealtime()
        val personSeen = objects.any { it.cls == Labels.PERSON }

        // 場景：約每秒一次（教的時候每 0.5 秒）
        if (robot.scene || sceneMonitor?.isTeaching == true) {
            val sm = scene()
            if (personSeen) sm.personSeenAt = now
            sm.offer(bitmap, rotation)
        }

        // 距離：約每秒一次
        var distances: Map<Int, Float> = emptyMap()
        if (robot.depth || robot.obstacles) {
            val de = depthEstimator ?: DepthEstimator(context).also { depthEstimator = it }
            de.offer(bitmap, rotation)
            if (de.map != null) distances = allObjects.mapNotNull { o -> de.distance(o.left, o.top, o.right, o.bottom)?.let { o.id to it } }.toMap()
        }

        // 跌倒：有人時每 3 幀，沒人時每 10 幀（躺著的人主模型常常認不出來）
        if (robot.fall && fallError == null && frameNo % (if (personSeen) 3 else 10) == 0L) runFall(bitmap, rotation, objects, faces)

        // 障礙物：畫面下方、前方，而且 1.5 公尺內（沒有距離時只看位置）
        val obs = if (robot.obstacles) allObjects.filter { o ->
            (o.cls in OBSTACLE_COCO || (CustomVocab.isCustom(o.cls) && CustomVocab.nameOf(o.cls) in HOME_SET)) &&
                o.bottom >= 0.55f && (o.left + o.right) / 2 in 0.15f..0.85f &&
                (distances[o.id]?.let { it <= 1.5f } ?: true)
        }.sortedBy { distances[it.id] ?: (2f - it.bottom) }.map { Labels.name(it.cls) to distances[it.id] } else emptyList()
        obstacles = obs
        if (robot.obstacles) {
            val key = obs.joinToString { it.first }
            if (key != lastObstacleKey || (obs.isNotEmpty() && now - lastObstacleCast > 500)) {
                lastObstacleKey = key; lastObstacleCast = now
                robotCast("obstacles", org.json.JSONObject().put("items", org.json.JSONArray().apply {
                    obs.forEach { (n, d) -> put(org.json.JSONObject().put("name", n).put("distance", d?.toDouble() ?: -1.0)) }
                }))
            }
        }

        // 狀態列：📍 房間、🚧 障礙物
        val parts = ArrayList<String>()
        if (robot.scene) sceneMonitor?.room?.let { parts += "📍 $it" + if (sceneMonitor?.roomTaught == true) "" else "？" }
        if (obs.isNotEmpty()) parts += "🚧 " + obs.take(3).joinToString("、") { (n, d) -> if (d != null) "$n %.1f m".format(d) else n }
        val text = parts.joinToString("　").ifEmpty { null }
        if (text != lastRobotText) { lastRobotText = text; listener?.onRobot(text) }
        return distances
    }

    private fun runFall(bitmap: Bitmap, rotation: Int, objects: List<TrackedObject>, faces: List<FaceLabel>) {
        val fd = fallDetector ?: try {
            FallDetector(context).also { fallDetector = it }
        } catch (e: Throwable) {
            Log.e(TAG, "姿勢模型載入失敗", e)
            fallError = e.message ?: e.javaClass.simpleName
            return
        }
        val r = try { fd.process(bitmap, rotation) } catch (e: Throwable) {
            Log.e(TAG, "姿勢辨識失敗", e)
            fallError = e.message ?: e.javaClass.simpleName
            return
        }
        sumPose += r.ms; nPose++
        val where = location().takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
        fun who(p: FallDetector.Person): String {
            val b = p.box
            val f = faces.firstOrNull { it.state == FaceLabel.State.KNOWN &&
                (it.left + it.right) / 2 in (b.left - 0.05f)..(b.right + 0.05f) && (it.top + it.bottom) / 2 in (b.top - 0.05f)..(b.bottom + 0.05f) }
            return f?.name ?: "有人"
        }
        fun onFurniture(p: FallDetector.Person) = objects.any { o ->
            (o.cls == BED || o.cls == COUCH) && p.hipX in o.left..o.right && p.hipY in o.top..o.bottom
        }
        r.fall?.let { p ->
            if (!onFurniture(p)) {
                val msg = "🆘 ${who(p)}跌倒了$where"
                if (alerts.event("fall", msg, 120_000L)) robotCast("fall", org.json.JSONObject().put("message", msg).put("x", p.hipX).put("y", p.hipY))
            }
        }
        r.lying?.let { p ->
            if (r.lyingMs >= robot.lyingSeconds * 1000L && !onFurniture(p)) {
                val msg = "🆘 ${who(p)}躺在地上超過 ${robot.lyingSeconds} 秒沒有動$where"
                if (alerts.event("lying", msg, 300_000L)) robotCast("fall", org.json.JSONObject().put("message", msg).put("x", p.hipX).put("y", p.hipY))
            }
        }
    }

    private fun robotCast(type: String, json: org.json.JSONObject) {
        if (!robot.broadcast) return
        context.sendBroadcast(Intent(ACTION_ROBOT).putExtra("type", type).putExtra("json", json.toString()))
    }

    private fun robotStats(): String {
        val sb = StringBuilder()
        sceneMonitor?.let { sm ->
            if (sm.error != null) sb.append("場景辨識錯誤：${sm.error}\n")
            else if (robot.scene) sb.append("場景   %.0f ms（每秒，%s）\n".format(sm.lastMs, sm.room ?: "房間不確定"))
        }
        depthEstimator?.let { de ->
            if (de.error != null) sb.append("距離估計錯誤：${de.error}\n")
            else if (robot.depth || robot.obstacles) sb.append("距離   %.0f ms（每秒，CPU）\n".format(de.lastMs))
        }
        if (nPose > 0) sb.append("姿勢   %.1f ms（%d 次）\n".format(sumPose / nPose, nPose))
        fallError?.let { sb.append("姿勢模型錯誤：$it\n") }
        return sb.toString()
    }

    override fun close() {
        closeSecond(); closePendingSecond()
        genderClip?.close(); genderClip = null
        customers.save()
        heatmap.saveIfDirty()
        staffClock.saveIfDirty()
        stopSound()
        captioner?.close(); captioner = null
        voicePrint.close()
        detector?.close(); detector = null
        facePipeline?.close(); facePipeline = null
        petPipeline?.close(); petPipeline = null
        customDetector?.close(); customDetector = null
        gesture?.close(); gesture = null
        sceneMonitor?.close(); sceneMonitor = null
        fallDetector?.close(); fallDetector = null
        depthEstimator?.close(); depthEstimator = null
        speaker.close()
        responder.close()
        alerts.close()
        notifier.close()
        remoteShare.close()
    }
}
