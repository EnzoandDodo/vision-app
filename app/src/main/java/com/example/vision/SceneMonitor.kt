package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * 場景辨識（約每秒一次，在自己的背景執行緒跑，不拖慢主畫面）：
 *  - 認房間：先比對教過的房間（最準），沒教過就用內建的房間種類（客廳、廚房、臥室…）
 *  - 危險：火焰／濃煙、地上有水（連續 4 次裡有 3 次超過門檻才算，減少誤報）
 *  - 檢查點：教過的門、窗、燈、爐火等，看到時判斷是哪個狀態；晚上或沒人時提醒
 *  - 教學：收集目前畫面的特徵（房間轉一圈、檢查點的每個狀態看幾秒）
 */
class SceneMonitor(
    context: Context,
    private val places: HomePlaces,
    private val robot: RobotSettings,
    private val events: Events,
) {
    interface Events {
        fun onAlert(key: String, message: String, cooldownMs: Long)
        fun onRoomChanged(room: String?)
        fun onTeach(text: String, done: Boolean)
        fun onCheckpoint(cp: HomePlaces.Checkpoint, state: String)
    }

    companion object {
        private const val TAG = "SceneMonitor"
        const val EVERY_MS = 1000L
        private const val TEACH_EVERY_MS = 500L
        const val ROOM_MIN = 0.75f          // 教過的房間：前 3 個最像樣本的平均相似度
        const val ROOM_MARGIN = 0.02f
        const val ZERO_SHOT_MIN = 0.6f      // 內建房間種類的機率
        const val CHECK_MIN = 0.82f         // 檢查點
        const val HAZARD_MIN = 0.6f
        const val ROOM_SAMPLES = 20
        const val STATE_SAMPLES = 10
    }

    /** 教學目標 */
    sealed class Teach {
        data class Room(val name: String) : Teach()
        data class State(val checkpoint: String, val room: String, val state: String) : Teach()
    }

    private val appContext = context.applicationContext
    private val vocab by lazy { SceneVocab(appContext) }
    private var clip: SceneClip? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "scene").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile private var busy = false
    private var lastRun = 0L
    private var square: Bitmap? = null

    @Volatile var error: String? = null; private set
    @Volatile var lastMs = 0f; private set
    /** 目前房間（null = 不確定） */
    @Volatile var room: String? = null; private set
    @Volatile var roomTaught = false; private set
    /** 最近一次的危險機率（顯示用） */
    @Volatile var hazards: Map<String, Float> = emptyMap(); private set
    /** 最近看到的檢查點和狀態（顯示用） */
    @Volatile var lastCheckpoint: Pair<String, String>? = null; private set
    /** 最後看到人的時間（engine 設定，elapsedRealtime） */
    @Volatile var personSeenAt = 0L

    @Volatile private var teach: Teach? = null
    private var teachCount = 0
    private val recentRooms = ArrayDeque<Pair<String, Boolean>?>()
    private val hazardHist = HashMap<String, ArrayDeque<Float>>()
    private val stateSince = HashMap<String, Long>()

    val isTeaching get() = teach != null

    fun startTeach(t: Teach) { teachCount = 0; teach = t }
    fun cancelTeach() { if (teach != null) { teach = null; events.onTeach("已取消", true) } }

    /** 分析執行緒每幀呼叫：時間到、背景沒在忙，就取一張小圖交給背景執行緒 */
    fun offer(frame: Bitmap, rotation: Int) {
        if (error != null) return
        val now = SystemClock.elapsedRealtime()
        val every = if (teach != null) TEACH_EVERY_MS else EVERY_MS
        if (busy || now - lastRun < every) return
        lastRun = now
        busy = true
        val base = SceneClip.crop(frame, rotation, square).also { square = it }
        val sq = base.copy(Bitmap.Config.ARGB_8888, false)   // 背景執行緒用自己的一份
        executor.execute {
            try {
                val c = clip ?: SceneClip(appContext).also { clip = it }
                val t0 = System.nanoTime()
                val e = c.embed(sq)
                lastMs = (System.nanoTime() - t0) / 1e6f
                handle(e, SystemClock.elapsedRealtime())
            } catch (t: Throwable) {
                Log.e(TAG, "場景辨識失敗", t)
                error = t.message ?: t.javaClass.simpleName
            } finally {
                sq.recycle()
                busy = false
            }
        }
    }

    private fun handle(e: FloatArray, now: Long) {
        teach?.let { t -> doTeach(t, e); return }

        // ---- 房間 ----
        val best = places.bestRoom(e)
        val raw: Pair<String, Boolean>? = if (best != null && best.second >= ROOM_MIN && best.third >= ROOM_MARGIN) best.first to true
        else vocab.room(e)?.takeIf { it.second >= ZERO_SHOT_MIN }?.let { it.first to false }
        recentRooms.addLast(raw)
        while (recentRooms.size > 5) recentRooms.removeFirst()
        val counts = recentRooms.filterNotNull().groupingBy { it }.eachCount()
        val top = counts.maxByOrNull { it.value }
        val newRoom = when {
            top != null && top.value >= 3 -> top.key
            room != null && counts.any { it.key.first == room && it.value >= 2 } -> room!! to roomTaught
            recentRooms.size >= 5 && counts.isEmpty() -> null
            else -> room?.let { it to roomTaught }
        }
        if (newRoom?.first != room) {
            room = newRoom?.first
            roomTaught = newRoom?.second ?: false
            events.onRoomChanged(room)
        }

        // ---- 危險：火焰／濃煙、地上有水 ----
        val h = vocab.hazards(vocab.probs(e))
        hazards = h
        for ((key, p) in h) {
            val hist = hazardHist.getOrPut(key) { ArrayDeque() }
            hist.addLast(p)
            while (hist.size > 4) hist.removeFirst()
            if (hist.count { it >= HAZARD_MIN } < 3) continue
            val where = room?.let { "（$it）" } ?: ""
            when (key) {
                "fire" -> if (robot.fireAlert) events.onAlert("scene_fire", "🔥 可能有火焰或濃煙$where", 120_000L)
                "water" -> if (robot.waterAlert) events.onAlert("scene_water", "💧 地上可能有水$where", 600_000L)
            }
        }

        // ---- 檢查點 ----
        val m = places.matchCheckpoint(e, CHECK_MIN) ?: return
        val (cp, state, _) = m
        lastCheckpoint = cp.name to state
        val wall = System.currentTimeMillis()
        val changed = cp.lastState != state
        if (changed) stateSince[cp.name] = now
        if (changed || wall - cp.lastSeen > 60_000L) {
            cp.lastState = state
            cp.lastSeen = wall
            if (room != null && cp.room.isEmpty()) cp.room = room!!
            places.save()
        } else cp.lastSeen = wall
        events.onCheckpoint(cp, state)
        if (state != cp.remindState) return
        val label = "🏠 ${cp.name}：$state" + (cp.room.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: "")
        when (cp.remindMode) {
            HomePlaces.REMIND_NIGHT -> if (isNight()) events.onAlert("cp_${cp.name}", label, 6 * 3_600_000L)
            HomePlaces.REMIND_UNATTENDED -> {
                val limit = robot.unattendedMinutes * 60_000L
                val since = stateSince[cp.name] ?: now.also { stateSince[cp.name] = it }
                if (now - since >= limit && now - personSeenAt >= limit) {
                    events.onAlert("cp_${cp.name}", "$label，但 ${robot.unattendedMinutes} 分鐘沒看到人", 600_000L)
                }
            }
        }
    }

    private fun isNight(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val start = robot.nightHour
        return if (start > 6) h >= start || h < 6 else h in start until 6
    }

    private fun doTeach(t: Teach, e: FloatArray) {
        when (t) {
            is Teach.Room -> {
                places.add(places.roomFor(t.name), e)
                teachCount++
                if (teachCount >= ROOM_SAMPLES) {
                    teach = null
                    places.save()
                    recentRooms.clear()
                    events.onTeach("✅ 記住了「${t.name}」（教得越多個角度越準）", true)
                } else events.onTeach("📍 教房間「${t.name}」：$teachCount/$ROOM_SAMPLES\n請慢慢轉一圈，讓鏡頭看到房間各個方向", false)
            }
            is Teach.State -> {
                val cp = places.checkpointFor(t.checkpoint, t.room)
                places.add(places.stateFor(cp, t.state), e)
                teachCount++
                if (teachCount >= STATE_SAMPLES) {
                    teach = null
                    places.save()
                    events.onTeach("✅ 記住了「${t.checkpoint}：${t.state}」", true)
                } else events.onTeach("🏠 教「${t.checkpoint}：${t.state}」：$teachCount/$STATE_SAMPLES\n鏡頭對著它，稍微移動一點角度", false)
            }
        }
    }

    fun close() {
        executor.execute { clip?.close(); clip = null }
        executor.shutdown()
    }
}
