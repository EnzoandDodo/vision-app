package com.example.vision

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 背景監看服務：擁有相機和 VisionEngine。
 *
 * - 畫面開著時：同時顯示預覽
 * - 離開 App 或關螢幕：如果設定了「背景監看」，繼續辨識、警報、推播；狀態列有常駐通知可以停止
 *
 * 給機器人用的介面（廣播）：
 *   adb shell am broadcast -a com.example.vision.SET_LOCATION --es location "客廳"
 *   機器人的導航程式到了某個房間就送這個廣播，找東西時就會記錄「在哪個房間看到」。
 *
 * 錄影：影片是乾淨的相機畫面（720p、4:3、不錄聲音），辨識結果另外記在同名的 .log，回放時再疊框。
 * 只在畫面開著時錄；離開 App 會自動停止並存檔。
 */
class VisionService : LifecycleService() {

    companion object {
        private const val TAG = "VisionService"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.example.vision.STOP"
        const val ACTION_SET_LOCATION = "com.example.vision.SET_LOCATION"
        const val EXTRA_LOCATION = "location"
    }

    inner class LocalBinder : Binder() {
        val service: VisionService get() = this@VisionService
    }

    private val binder = LocalBinder()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    lateinit var engine: VisionEngine
        private set
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var previewSurface: Preview.SurfaceProvider? = null

    var useFrontCamera = false
        private set

    // ---- 錄影 ----
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    val isRecording: Boolean get() = recording != null
    /** 開始錄的時間（elapsedRealtime），給畫面顯示錄了多久；還沒真正開始是 0 */
    var recordingStartedAt = 0L
        private set
    /** 錄影狀態改變（開始、結束）時通知畫面 */
    var onRecordingChanged: (() -> Unit)? = null

    /** 相機啟動失敗時的訊息（給畫面顯示） */
    var cameraError: String? = null
        private set

    private val locationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val loc = intent.getStringExtra(EXTRA_LOCATION) ?: return
            engine.more.location = loc
            Log.i(TAG, "位置：$loc")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Notifier.createChannels(this)
        engine = VisionEngine(applicationContext)
        startInForeground()
        ContextCompat.registerReceiver(
            this, locationReceiver, IntentFilter(ACTION_SET_LOCATION), ContextCompat.RECEIVER_EXPORTED,
        )
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            engine.listener?.onToast("已停止背景監看")
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    /** 畫面開著時，把預覽接上 */
    fun attachPreview(surface: Preview.SurfaceProvider) {
        previewSurface = surface
        bindCamera()
    }

    /** 畫面關掉時，拿掉預覽（辨識繼續）。錄影中會先停止並存檔。 */
    fun detachPreview() {
        stopRecording()
        previewSurface = null
        bindCamera()
    }

    fun flipCamera() {
        useFrontCamera = !useFrontCamera
        bindCamera()
    }

    /** 開始錄影。成功回傳 null，失敗回傳原因。 */
    fun startRecording(): String? {
        if (recording != null) return null
        if (provider == null) return "相機還沒準備好"
        if (previewSurface == null) return "畫面開著時才能錄影"
        if (RecordingStore.freeBytes(this) < RecordingStore.MIN_FREE_BYTES) return "手機空間不足（剩不到 500 MB）"
        val recorder = Recorder.Builder()
            .setAspectRatio(AspectRatio.RATIO_4_3)   // 和辨識用的畫面同比例，框才對得準
            .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
            .build()
        val vc = VideoCapture.withOutput(recorder)
        videoCapture = vc
        if (!bindCamera()) {
            val why = cameraError
            videoCapture = null
            bindCamera()
            return "這支手機不能同時錄影和辨識（$why）"
        }
        val base = RecordingStore.newBase(this)
        val video = File(base.path + ".mp4")
        val log = RecordingLog(File(base.path + ".log"))
        val opts = FileOutputOptions.Builder(video).setDurationLimitMillis(RecordingStore.MAX_DURATION_MS).build()
        engine.recordingLog = log
        recording = recorder.prepareRecording(this, opts)
            .start(ContextCompat.getMainExecutor(this)) { ev -> onVideoEvent(ev, video, log) }
        onRecordingChanged?.invoke()
        return null
    }

    fun stopRecording() {
        recording?.stop()
    }

    private fun onVideoEvent(ev: VideoRecordEvent, video: File, log: RecordingLog) {
        when (ev) {
            is VideoRecordEvent.Start -> {
                recordingStartedAt = SystemClock.elapsedRealtime()
                log.begin(recordingStartedAt)
                onRecordingChanged?.invoke()
            }
            is VideoRecordEvent.Status ->
                log.sync(SystemClock.elapsedRealtime(), ev.recordingStats.recordedDurationNanos / 1_000_000)
            is VideoRecordEvent.Finalize -> {
                engine.recordingLog = null
                val ms = ev.recordingStats.recordedDurationNanos / 1_000_000
                log.close(ms)
                recording = null
                recordingStartedAt = 0L
                videoCapture = null
                if (previewSurface != null) bindCamera()   // 拿掉錄影，辨識回到原本的設定
                // 這幾種「錯誤」影片檔仍然完整可用
                val usable = !ev.hasError() || ev.error in setOf(
                    VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
                    VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                    VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
                    VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                )
                val msg = if (usable && video.exists() && ms > 0) {
                    "已儲存錄影（${RecordingStore.formatTime(ms)}）" + when (ev.error) {
                        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> "，每段最長 30 分鐘"
                        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "，手機空間不足"
                        else -> ""
                    }
                } else {
                    video.delete()
                    File(video.parentFile, video.nameWithoutExtension + ".log").delete()
                    "錄影失敗（代碼 ${ev.error}）"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                onRecordingChanged?.invoke()
            }
            else -> {}
        }
    }

    private fun bindCamera(): Boolean {
        val p = provider ?: return false
        val a = analysis ?: ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
            )
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(executor) { img -> engine.analyze(img) }; analysis = it }

        val useCases = ArrayList<UseCase>()
        useCases.add(a)
        previewSurface?.let { surface ->
            useCases.add(
                Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .build()
                    )
                    .build()
                    .also { it.setSurfaceProvider(surface) }
            )
        }
        videoCapture?.let { useCases.add(it) }
        val camera = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            p.unbindAll()
            p.bindToLifecycle(this, camera, *useCases.toTypedArray())
            cameraError = null
            return true
        } catch (e: Exception) {
            Log.e(TAG, "相機啟動失敗", e)
            cameraError = e.message ?: e.javaClass.simpleName
            engine.listener?.onMessage("相機啟動失敗：$cameraError")
            return false
        }
    }

    private fun startInForeground() {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, VisionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, Notifier.CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("VisionApp 監看中")
            .setContentText("正在辨識物體、人臉和寵物")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .build()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, n,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0,
        )
    }

    override fun onDestroy() {
        recording?.stop()
        engine.recordingLog = null
        unregisterReceiver(locationReceiver)
        provider?.unbindAll()
        executor.execute { engine.close() }
        executor.shutdown()
        super.onDestroy()
    }
}
