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
import android.hardware.camera2.CameraCharacteristics
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ConcurrentCamera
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

    // ---- 雙鏡頭（同時開前後鏡頭，部分手機才支援）----
    private var analysis2: ImageAnalysis? = null
    private var secondSurface: Preview.SurfaceProvider? = null
    /** 第二個鏡頭開著（畫面要顯示小視窗） */
    @Volatile var dualActive = false
        private set
    /** 想開雙鏡頭但開不起來的原因 */
    var dualError: String? = null
        private set
    /** 雙鏡頭開了或關了（主執行緒） */
    var onDualChanged: (() -> Unit)? = null

    /** 這支手機能同時開的一組前後鏡頭（後, 前）；不支援回傳 null */
    private fun concurrentPair(): Pair<CameraSelector, CameraSelector>? {
        val p = provider ?: return null
        if (!packageManager.hasSystemFeature("android.hardware.camera.concurrent")) return null
        return try {
            p.availableConcurrentCameraInfos.firstNotNullOfOrNull { combo ->
                val back = combo.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                val front = combo.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
                if (back != null && front != null) back.cameraSelector to front.cameraSelector else null
            }
        } catch (e: Exception) { Log.w(TAG, "查詢雙鏡頭失敗", e); null }
    }

    /** 這支手機能不能同時開前後鏡頭（相機還沒準備好時是 null） */
    fun dualSupported(): Boolean? = if (provider == null) null else concurrentPair() != null

    /** 雙鏡頭設定改了：重新接上相機 */
    fun refreshCamera() { main.post { bindCamera() } }

    /** 畫面上的小視窗（第二個鏡頭的預覽） */
    fun attachSecondPreview(surface: Preview.SurfaceProvider) { secondSurface = surface; if (dualActive) bindCamera() }
    fun detachSecondPreview() { secondSurface = null }

    private fun newPreview(surface: Preview.SurfaceProvider) = Preview.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
        )
        .build()
        .also { it.setSurfaceProvider(surface) }

    private fun newAnalysis(analyzer: (androidx.camera.core.ImageProxy) -> Unit) = ImageAnalysis.Builder()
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
        .also { it.setAnalyzer(executor) { img -> analyzer(img) } }

    /** 同時接上前後鏡頭：主鏡頭（辨識＋預覽）和第二個鏡頭（辨識＋小視窗）。錄影、高解析度拍照、超廣角這時不用 */
    private fun bindDual(p: ProcessCameraProvider, a: ImageAnalysis): Boolean {
        val pair = concurrentPair() ?: run { dualError = "這支手機不支援同時開前後鏡頭"; return false }
        val (mainSel, secSel) = if (useFrontCamera) pair.second to pair.first else pair
        val a2 = analysis2 ?: newAnalysis { img -> engine.analyzeSecond(img) }.also { analysis2 = it }
        val g1 = UseCaseGroup.Builder().addUseCase(a).apply { previewSurface?.let { addUseCase(newPreview(it)) } }.build()
        val g2 = UseCaseGroup.Builder().addUseCase(a2).apply { secondSurface?.let { addUseCase(newPreview(it)) } }.build()
        return try {
            p.unbindAll()
            imageCaptureBound = false
            useUltraWide = false
            engine.secondOn = true
            val cc = p.bindToLifecycle(listOf(
                ConcurrentCamera.SingleCameraConfig(mainSel, g1, this),
                ConcurrentCamera.SingleCameraConfig(secSel, g2, this),
            ))
            val cam = cc.cameras[0]
            camera = cam
            if (zoomRatio != 1f) {
                val r = cam.cameraInfo.zoomState.value
                zoomRatio = r?.let { zoomRatio.coerceIn(it.minZoomRatio, it.maxZoomRatio) } ?: 1f
                cam.cameraControl.setZoomRatio(zoomRatio)
                onZoomChanged?.invoke(zoomRatio)
            }
            if (exposureIndex != 0) cam.cameraControl.setExposureCompensationIndex(exposureIndex)
            if (!dualActive) { dualActive = true; onDualChanged?.invoke() }
            dualError = null
            cameraError = null
            true
        } catch (e: Exception) {
            Log.w(TAG, "雙鏡頭無法啟動，改用單鏡頭", e)
            dualError = "雙鏡頭無法啟動：${e.message ?: e.javaClass.simpleName}"
            engine.closeSecond()
            try { p.unbindAll() } catch (_: Exception) {}
            false
        }
    }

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
        engine.remoteShare.labels = { if (useFrontCamera) listOf("前鏡頭", "後鏡頭") else listOf("後鏡頭", "前鏡頭") }
        engine.syncRemoteShare()
        if (engine.sound.enabled) engine.startSound()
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
        useUltraWide = false
        zoomRatio = 1f
        bindCamera()
        onZoomChanged?.invoke(zoomRatio)
        onCameraChanged?.invoke()
    }

    /** 這個鏡頭能縮放的範圍（相機還沒準備好時是 1..1） */
    val zoomRange: ClosedFloatingPointRange<Float>
        get() = camera?.cameraInfo?.zoomState?.value?.let { it.minZoomRatio..it.maxZoomRatio } ?: 1f..1f

    // ---- 比 1× 更廣 ----
    // 1. 主鏡頭的縮放範圍本身就小於 1（很多 Android 11 以上的手機會把超廣角併進主鏡頭，例如 0.6～10）：直接縮放
    // 2. 否則如果有獨立的超廣角鏡頭：縮小到 1× 以下時切換過去，放大回 1× 以上再切回主鏡頭

    /** 正在用獨立的超廣角鏡頭 */
    @Volatile var useUltraWide = false
        private set
    private var ultraSearched = false
    /** 超廣角鏡頭的 id 和相對主鏡頭的倍數（例如 0.5）；沒有就是 null */
    private var ultra: Pair<String, Float>? = null

    private fun ultraWide(): Pair<String, Float>? {
        val p = provider ?: return null
        if (!ultraSearched) { ultraSearched = true; ultra = findUltraWide(p) }
        return ultra
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun findUltraWide(p: ProcessCameraProvider): Pair<String, Float>? = try {
        // 視角（水平）：由焦距和感光元件寬度算
        fun fov(info: CameraInfo): Float? {
            val c = Camera2CameraInfo.from(info)
            val f = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
            val w = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
            if (f <= 0f || w <= 0f) return null
            return 2f * kotlin.math.atan(w / (2f * f))
        }
        val backs = p.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
        val main = CameraSelector.DEFAULT_BACK_CAMERA.filter(backs).firstOrNull()
        val mainFov = main?.let { fov(it) }
        val best = backs.filter { it != main }.mapNotNull { i -> fov(i)?.let { i to it } }.maxByOrNull { it.second }
        if (main == null || mainFov == null || best == null || best.second < mainFov * 1.2f) null
        else {
            val ratio = kotlin.math.tan(mainFov / 2f) / kotlin.math.tan(best.second / 2f)
            Log.i(TAG, "找到超廣角鏡頭 ${Camera2CameraInfo.from(best.first).cameraId}，約 ${"%.2f".format(ratio)}×")
            Camera2CameraInfo.from(best.first).cameraId to (Math.round(ratio * 10f) / 10f).coerceIn(0.3f, 0.9f)
        }
    } catch (e: Exception) {
        Log.w(TAG, "找超廣角鏡頭失敗", e)
        null
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun ultraSelector(id: String) = CameraSelector.Builder()
        .addCameraFilter { list -> list.filter { Camera2CameraInfo.from(it).cameraId == id } }
        .build()

    /** 能縮小到多少：主鏡頭本身的下限，或超廣角的倍數 */
    val zoomMin: Float
        get() {
            if (useUltraWide) return ultra?.second ?: 1f
            val r = zoomRange.start
            if (useFrontCamera || r < 0.95f) return r
            return ultraWide()?.second ?: r
        }

    private fun switchLens(toUltra: Boolean): Boolean {
        if (isRecording || useUltraWide == toUltra) return false
        useUltraWide = toUltra
        zoomRatio = if (toUltra) ultra?.second ?: 1f else 1f
        bindCamera()
        onCameraChanged?.invoke()
        return true
    }

    /** 設定縮放倍數（會限制在鏡頭的範圍內），回傳實際倍數。要在主執行緒呼叫。 */
    fun setZoom(ratio: Float): Float {
        if (useUltraWide) {
            // 超廣角：拉回 1× 以上就切回主鏡頭
            if (ratio < 1f || !switchLens(false)) { onZoomChanged?.invoke(zoomRatio); return zoomRatio }
        } else if (ratio < 0.9f && !useFrontCamera && !dualActive && zoomRange.start > 0.95f && ultraWide() != null) {
            if (switchLens(true)) { onZoomChanged?.invoke(zoomRatio); return zoomRatio }
        }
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

    override fun recordingNow() = isRecording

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
        if (useUltraWide) {
            if (direction < 0) return "已經是最廣"
            main.post { setZoom(1f) }
            return "回到 1 倍"
        }
        val min = zoomMin
        val steps = (listOfNotNull(min.takeIf { it < 0.95f }) + listOf(1f, 1.5f, 2f, 3f, 4f, 6f, 8f, 10f))
            .filter { it >= min - 0.01f && it <= r.endInclusive + 0.01f }
        val cur = zoomRatio
        val next = if (direction > 0) steps.firstOrNull { it > cur + 0.05f } else steps.lastOrNull { it < cur - 0.05f }
        if (next == null) return if (direction > 0) "已經放到最大" else "已經是最小"
        main.post { setZoom(next) }
        return (if (next >= cur) "放大到 " else "縮小到 ") + fmtZoom(next) + " 倍" + if (next < 0.95f) "（廣角）" else ""
    }

    override fun gestureZoomTo(ratio: Float): Float {
        val z = ratio.coerceIn(zoomMin, maxOf(zoomMin, zoomRange.endInclusive))
        main.post { setZoom(z) }
        return z
    }

    override fun currentZoom(): Float = zoomRatio

    /** 曝光補償（index，單位是鏡頭的 step，通常 1/3 EV）；重新綁定相機後套用回去 */
    @Volatile private var exposureIndex = 0

    override fun gestureExposure(direction: Int): String {
        val st = camera?.cameraInfo?.exposureState ?: return "相機還沒準備好"
        if (!st.isExposureCompensationSupported) return "這個鏡頭不能調整曝光"
        val range = st.exposureCompensationRange
        val stepEv = st.exposureCompensationStep.toFloat().takeIf { it > 0f } ?: return "這個鏡頭不能調整曝光"
        val perEv = maxOf(1, Math.round(1f / stepEv))            // 一次調約 1 EV
        val target = if (direction == 0) 0 else (exposureIndex + direction * perEv).coerceIn(range.lower, range.upper)
        if (direction != 0 && target == exposureIndex) return if (direction > 0) "已經最亮了" else "已經最暗了"
        exposureIndex = target
        main.post { camera?.cameraControl?.setExposureCompensationIndex(target) }
        val ev = target * stepEv
        return when {
            target == 0 -> "亮度回到自動"
            direction > 0 -> "調亮了，曝光 %+.1f".format(ev)
            else -> "調暗了，曝光 %+.1f".format(ev)
        }
    }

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

        // 雙鏡頭：設定打開、沒在錄影時試試看；開不起來就用單鏡頭
        if (MoreSettings(this).dualCamera && videoCapture == null && bindDual(p, a)) return true
        if (dualActive) { dualActive = false; engine.closeSecond(); onDualChanged?.invoke() }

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
        val ultraId = ultra?.first
        val selector = when {
            useFrontCamera -> CameraSelector.DEFAULT_FRONT_CAMERA
            useUltraWide && ultraId != null -> ultraSelector(ultraId)
            else -> CameraSelector.DEFAULT_BACK_CAMERA
        }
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
            if (zoomRatio != 1f && !useUltraWide) cam.cameraControl.setZoomRatio(zoomRatio)   // 重新綁定後套用回去
            if (exposureIndex != 0) cam.cameraInfo.exposureState.exposureCompensationRange.let { r ->
                exposureIndex = exposureIndex.coerceIn(r.lower, r.upper)
                cam.cameraControl.setExposureCompensationIndex(exposureIndex)
            }
            cameraError = null
            return true
        } catch (e: Exception) {
            if (useUltraWide) {
                // 超廣角鏡頭開不起來：以後不再用，回到主鏡頭
                Log.w(TAG, "超廣角鏡頭無法使用", e)
                useUltraWide = false
                ultra = null
                zoomRatio = 1f
                onZoomChanged?.invoke(zoomRatio)
                return bindCamera()
            }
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
        val listening = engine.soundRunning
        val n = NotificationCompat.Builder(this, Notifier.CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("VisionApp 監看中")
            .setContentText(if (listening) "正在辨識物體、人臉、寵物，並聆聽聲音（不錄音）" else "正在辨識物體、人臉和寵物")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .build()
        val camType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        // 聲音辨識開著：加上麥克風類型，離開 App（背景監看）時才能繼續聽
        val micType = if (listening && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, n, camType or micType)
        } catch (e: Exception) {
            if (micType == 0) throw e
            Log.w(TAG, "無法用麥克風類型啟動前景服務，改成只有相機", e)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, n, camType)
        }
    }

    /** 設定裡打開／關掉聲音辨識（主執行緒）。回傳是否正在聽 */
    fun setSoundEnabled(on: Boolean): Boolean {
        engine.sound.enabled = on
        if (on) engine.startSound() else engine.stopSound()
        startInForeground()   // 更新通知文字和前景服務類型
        return engine.soundRunning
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
