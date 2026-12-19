package com.example.vision

import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.min

/**
 * 回放錄影：影片是乾淨的，框和名字從辨識記錄（.log）疊上去。
 * 「辨識記錄」列出每個人／寵物／東西出現的時間，點一下跳過去。
 */
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_VIDEO = "video"
        const val EXTRA_START_MS = "start_ms"
        /** 記錄和影片時間差超過這個就不畫（那段時間沒有辨識結果） */
        private const val MAX_GAP_MS = 500L
    }

    private lateinit var video: VideoView
    private lateinit var overlay: OverlayView
    private lateinit var info: TextView
    private lateinit var videoBox: FrameLayout
    private var frames: List<LoggedFrame> = emptyList()
    private var times = LongArray(0)
    private var showBoxes = true
    private var videoW = 3
    private var videoH = 4
    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            updateOverlay()
            handler.postDelayed(this, 33)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        video = findViewById(R.id.video)
        overlay = findViewById(R.id.overlay)
        info = findViewById(R.id.info)
        videoBox = findViewById(R.id.videoBox)

        val file = File(intent.getStringExtra(EXTRA_VIDEO) ?: run { finish(); return })
        val log = File(file.parentFile, file.nameWithoutExtension + ".log")
        val startMs = intent.getLongExtra(EXTRA_START_MS, 0L)
        info.text = "讀取辨識記錄…"

        readVideoSize(file)
        findViewById<View>(R.id.root).addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> fitVideoBox(v) }

        val controller = MediaController(this)
        controller.setAnchorView(videoBox)
        video.setMediaController(controller)
        video.setVideoPath(file.path)
        video.setOnPreparedListener {
            if (startMs > 0) video.seekTo(startMs.toInt())
            video.start()
        }
        video.setOnErrorListener { _, what, _ -> info.text = "無法播放這段影片（$what）"; true }

        findViewById<Button>(R.id.btnBoxes).setOnClickListener { b ->
            showBoxes = !showBoxes
            (b as Button).text = if (showBoxes) "隱藏框" else "顯示框"
            updateOverlay()
        }
        findViewById<Button>(R.id.btnTimeline).setOnClickListener { showTimeline() }

        thread {
            val loaded = RecordingStore.load(log)
            runOnUiThread {
                frames = loaded
                times = LongArray(loaded.size) { loaded[it].videoMs }
                info.text = if (loaded.isEmpty()) "這段影片沒有辨識記錄" else "辨識記錄 ${loaded.size} 筆"
                info.postDelayed({ info.visibility = View.GONE }, 3000)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    /** 影片的顯示寬高（已套用旋轉） */
    private fun readVideoSize(file: File) {
        runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(file.path)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: return
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: return
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
                if (rot % 180 != 0) { videoW = h; videoH = w } else { videoW = w; videoH = h }
            } finally {
                r.release()
            }
        }
    }

    /** 把影片框設成和影片同比例、置中，框的座標換算才會準 */
    private fun fitVideoBox(root: View) {
        if (root.width == 0 || root.height == 0) return
        val scale = min(root.width / videoW.toFloat(), root.height / videoH.toFloat())
        val w = (videoW * scale).toInt()
        val h = (videoH * scale).toInt()
        val lp = videoBox.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            videoBox.post { videoBox.layoutParams = lp }
        }
    }

    private fun updateOverlay() {
        if (!showBoxes || times.isEmpty()) {
            overlay.setResults(emptyList(), emptyList(), emptyMap(), 1, 1)
            return
        }
        val pos = video.currentPosition.toLong()
        var i = times.binarySearch(pos)
        if (i < 0) i = -i - 2          // 最後一筆 ≤ pos
        val f = frames.getOrNull(i)
        if (f == null || pos - f.videoMs > MAX_GAP_MS) {
            overlay.setResults(emptyList(), emptyList(), emptyMap(), 1, 1)
        } else {
            overlay.setResults(f.objects, f.faces, f.petNames, f.frameW, f.frameH)
        }
    }

    private fun showTimeline() {
        val events = RecordingStore.timeline(frames)
        if (events.isEmpty()) {
            AlertDialog.Builder(this).setTitle("辨識記錄").setMessage("這段影片沒有辨識到東西")
                .setPositiveButton("關閉", null).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("辨識記錄（點一下跳過去）")
            .setItems(events.map { "${RecordingStore.formatTime(it.videoMs)}　${it.label}" }.toTypedArray()) { _, which ->
                video.seekTo(maxOf(0L, events[which].videoMs - 1000).toInt())   // 早 1 秒，看得到出現的過程
                video.start()
            }
            .setNegativeButton("關閉", null)
            .show()
    }
}
