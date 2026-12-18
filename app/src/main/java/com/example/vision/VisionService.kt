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
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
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

    /** 畫面關掉時，拿掉預覽（辨識繼續） */
    fun detachPreview() {
        previewSurface = null
        bindCamera()
    }

    fun flipCamera() {
        useFrontCamera = !useFrontCamera
        bindCamera()
    }

    private fun bindCamera() {
        val p = provider ?: return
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
        val camera = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            p.unbindAll()
            p.bindToLifecycle(this, camera, *useCases.toTypedArray())
            cameraError = null
        } catch (e: Exception) {
            Log.e(TAG, "相機啟動失敗", e)
            cameraError = e.message ?: e.javaClass.simpleName
            engine.listener?.onMessage("相機啟動失敗：$cameraError")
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
        unregisterReceiver(locationReceiver)
        provider?.unbindAll()
        executor.execute { engine.close() }
        executor.shutdown()
        super.onDestroy()
    }
}
