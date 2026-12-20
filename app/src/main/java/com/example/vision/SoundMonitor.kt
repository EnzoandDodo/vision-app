package com.example.vision

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.tensorflow.lite.Interpreter

/** 聲音類別（多個 YAMNet 類別合併；對照表 shared/sound_groups.json，和網頁版共用） */
class SoundGroups(context: Context) {
    data class Group(val key: String, val name: String, val alertDefault: Boolean, val classes: IntArray)

    val groups: List<Group>
    val threshold: Float
    val alertThreshold: Float

    init {
        val js = JSONObject(context.assets.open("sound_groups.json").bufferedReader().use { it.readText() })
        threshold = js.getDouble("threshold").toFloat()
        alertThreshold = js.getDouble("alertThreshold").toFloat()
        val arr = js.getJSONArray("groups")
        groups = (0 until arr.length()).map { i ->
            val g = arr.getJSONObject(i)
            val c = g.getJSONArray("classes")
            Group(g.getString("key"), g.getString("name"), g.getBoolean("alert"), IntArray(c.length()) { c.getInt(it) })
        }
    }

    fun byKey(key: String) = groups.firstOrNull { it.key == key }
    val defaultAlertKeys: Set<String> get() = groups.filter { it.alertDefault }.map { it.key }.toSet()
}

/**
 * 聽麥克風、用 YAMNet 判斷聲音類別。
 *
 * - 16 kHz 單聲道；每 0.5 秒分析最近 0.975 秒（15600 個樣本）
 * - 聲音只在記憶體裡：不錄音、不存檔、不上傳；這裡不辨識說話內容（只知道「有人說話」）。
 *   使用者打開「說話字幕」時，同一段聲音另外交給 Captioner（也在手機上，文字只顯示在畫面）
 * - 結果在背景執行緒回呼：每個類別的分數（只回傳超過門檻的，由高到低）
 */
class SoundMonitor(
    private val context: Context,
    val groups: SoundGroups,
    private val onResult: (List<Pair<SoundGroups.Group, Float>>) -> Unit,
) {
    companion object {
        private const val TAG = "SoundMonitor"
        const val RATE = 16000
        const val WINDOW = 15600
        const val HOP = 8000
        const val CLASSES = 521
    }

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var error: String? = null
        private set
    /** 每次分析花的時間（毫秒），給速度統計 */
    @Volatile var lastMs = 0f
        private set

    val isRunning: Boolean get() = running

    /** 每 0.5 秒的聲音也交給這裡（說話字幕用；只在記憶體） */
    @Volatile var tap: ((FloatArray) -> Unit)? = null

    fun hasPermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    /** 開始聽。沒有麥克風權限時回傳 false */
    fun start(): Boolean {
        if (running) return true
        if (!hasPermission()) return false
        running = true
        error = null
        thread = Thread({ loop() }, "SoundMonitor").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    @SuppressLint("MissingPermission")   // start() 已檢查權限
    private fun loop() {
        var rec: AudioRecord? = null
        var interp: Interpreter? = null
        try {
            interp = Interpreter(loadModelAsset(context, "yamnet.tflite"), Interpreter.Options().setNumThreads(1))
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
                maxOf(minBuf, HOP * 4 * 2),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("麥克風無法開啟（可能被其他 App 使用中）")
            rec.startRecording()
            val window = FloatArray(WINDOW)
            val chunk = FloatArray(HOP)
            val out = Array(1) { FloatArray(CLASSES) }
            var filled = 0
            while (running) {
                // 讀滿 0.5 秒
                var got = 0
                while (got < HOP && running) {
                    val n = rec.read(chunk, got, HOP - got, AudioRecord.READ_BLOCKING)
                    if (n < 0) throw IllegalStateException("讀取麥克風失敗（$n）")
                    got += n
                }
                if (!running) break
                tap?.invoke(chunk.copyOf())
                // 視窗往前移 0.5 秒，新的放後面
                System.arraycopy(window, HOP, window, 0, WINDOW - HOP)
                System.arraycopy(chunk, 0, window, WINDOW - HOP, HOP)
                filled = minOf(WINDOW, filled + HOP)
                if (filled < WINDOW) continue
                val t0 = SystemClock.elapsedRealtimeNanos()
                interp.run(window, out)
                lastMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
                val s = out[0]
                val res = groups.groups.mapNotNull { g ->
                    var m = 0f
                    for (c in g.classes) if (s[c] > m) m = s[c]
                    if (m >= groups.threshold) g to m else null
                }.sortedByDescending { it.second }
                onResult(res)
            }
        } catch (e: Exception) {
            Log.e(TAG, "聲音辨識停止", e)
            error = e.message ?: e.javaClass.simpleName
            running = false
            onResult(emptyList())
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            interp?.close()
        }
    }
}
