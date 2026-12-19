package com.example.vision

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.media.MediaActionSound
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.widget.Toast
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
 *
 * 縮放（zoom）：相機硬體裁切，預覽、辨識、錄影、拍照一起放大，框自動對準。重新綁定相機後會套用回去。
 * 拍照：畫面開著時用 ImageCapture 拍高解析度照片；不行時（背景、手機不支援）由 VisionEngine 存辨識畫面。
 */
class VisionService : LifecycleService(), VisionEngine.CameraActions {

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

    // ---- 縮放、拍照 ----
    private val main = Handler(Looper.getMainLooper())
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    @Volatile private var imageCaptureBound = false
    private var shutter: MediaActionSound? = null
    /** 目前（想要的）縮放倍數 */
    @Volatile var zoomRatio = 1f
        private set
    /** 縮放改變時通知畫面（主執行緒） */
    var onZoomChanged: ((Float) -> Unit)? = null
    /** 前後鏡頭切換時通知畫面（主執行緒；畫面要改框的左右翻轉） */
    var onCameraChanged: (() -> Unit)? = null

    /** 相機相關的訊息（拍照、錄影結果）要給畫面顯示 */
    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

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
        engine.cameraActions = this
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
        zoomRatio = 1f
        bindCamera()
        onZoomChanged?.invoke(zoomRatio)
        onCameraChanged?.invoke()
    }

    /** 這個鏡頭能縮放的範圍（相機還沒準備好時是 1..1） */
    val zoomRange: ClosedFloatingPointRange<Float>
        get() = camera?.cameraInfo?.zoomState?.value?.let { it.minZoomRatio..it.maxZoomRatio } ?: 1f..1f

    /** 設定縮放倍數（會限制在鏡頭的範圍內），回傳實際倍數。要在主執行緒呼叫。 */
    fun setZoom(ratio: Float): Float {
        val r = zoomRange
        zoomRatio = ratio.coerceIn(r.start, r.endInclusive)
        camera?.cameraControl?.setZoomRatio(zoomRatio)
        onZoomChanged?.invoke(zoomRatio)
        return zoomRatio
    }

    /** 拍高解析度照片，存到相簿 Pictures/VisionApp。畫面沒開或手機不支援時回傳 false。 */
    fun takePhoto(): Boolean {
        val ic = imageCapture?.takeIf { imageCaptureBound } ?: return false
        main.post {
            val name = "photo_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
            val opts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/VisionApp")
                }
                ImageCapture.OutputFileOptions.Builder(
                    contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
                ImageCapture.OutputFileOptions.Builder(File(dir, name)).build()
            }
            if (useFrontCamera) opts.metadata.isReversedHorizontal = true   // 前鏡頭和預覽一樣左右翻轉
            ic.takePicture(opts, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    toast("已拍照，存在相簿 Pictures/VisionApp")
                }
                override fun onError(e: ImageCaptureException) {
                    Log.e(TAG, "拍照失敗", e)
                    toast("拍照失敗：${e.message}")
                }
            })
            (shutter ?: MediaActionSound().also { it.load(MediaActionSound.SHUTTER_CLICK); shutter = it })
                .play(MediaActionSound.SHUTTER_CLICK)
        }
        return true
    }

    // ---- 手勢呼叫（在分析執行緒上，實際動作丟到主執行緒）----

    override fun gesturePhoto(): Boolean = takePhoto()

    override fun gestureRecord(): String {
        if (isRecording) {
            main.post { stopRecording() }
            return "停止錄影"
        }
        if (previewSurface == null) return "畫面開著時才能錄影"
        main.post { startRecording()?.let { toast(it) } }
        return "開始錄影"
    }

    override fun gestureZoomBy(direction: Int): String {
        val r = zoomRange
        val steps = listOf(1f, 1.5f, 2f, 3f, 4f, 6f, 8f, 10f).filter { it >= r.start - 0.01f && it <= r.endInclusive + 0.01f }
        val cur = zoomRatio
        val next = if (direction > 0) steps.firstOrNull { it > cur + 0.05f } else steps.lastOrNull { it < cur - 0.05f }
        if (next == null) return if (direction > 0) "已經放到最大" else "已經是最小"
        main.post { setZoom(next) }
        return (if (direction > 0) "放大到 " else "縮小到 ") + fmtZoom(next) + " 倍"
    }

    override fun gestureZoomTo(ratio: Float): Float {
        val r = zoomRange
        val z = ratio.coerceIn(r.start, r.endInclusive)
        main.post { setZoom(z) }
        return z
    }

    override fun currentZoom(): Float = zoomRatio

    override fun gestureFlip(): String {
        if (isRecording) return "錄影中不能切換鏡頭"
        main.post { flipCamera() }
        return if (useFrontCamera) "切換到後鏡頭" else "切換到前鏡頭"
    }

    private fun fmtZoom(z: Float) = if (z % 1f == 0f) z.toInt().toString() else "%.1f".format(z)

    override fun gestureZoom(): String {
        val max = zoomRange.endInclusive
        val steps = listOf(1f, 2f, 4f).filter { it <= max + 0.01f }
        if (steps.size < 2) return "這個鏡頭不能放大"
        val next = steps.firstOrNull { it > zoomRatio + 0.05f } ?: 1f
        main.post { setZoom(next) }
        return if (next == 1f) "回到 1 倍" else "放大 ${next.toInt()} 倍"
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
        // 拍照：只在畫面開著時接上（背景監看不需要）
        val ic = if (previewSurface != null) imageCapture ?: ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
            )
            .setTargetRotation(Surface.ROTATION_0)   // App 固定直向
            .build()
            .also { imageCapture = it }
        else null
        val selector = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            p.unbindAll()
            imageCaptureBound = false
            val cam = try {
                p.bindToLifecycle(this, selector, *(useCases + listOfNotNull(ic)).toTypedArray())
                    .also { imageCaptureBound = ic != null }
            } catch (e: Exception) {
                if (ic == null) throw e
                // 有些手機不能同時開這麼多（例如錄影中）：拿掉高解析度拍照，拍照改存辨識畫面
                Log.w(TAG, "無法同時接上拍照，改用辨識畫面拍照", e)
                p.unbindAll()
                p.bindToLifecycle(this, selector, *useCases.toTypedArray())
            }
            camera = cam
            if (zoomRatio != 1f) cam.cameraControl.setZoomRatio(zoomRatio)   // 重新綁定後套用回去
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
        engine.cameraActions = null
        shutter?.release()
        unregisterReceiver(locationReceiver)
        provider?.unbindAll()
        executor.execute { engine.close() }
        executor.shutdown()
        super.onDestroy()
    }
}
