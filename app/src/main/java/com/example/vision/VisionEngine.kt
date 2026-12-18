package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import java.io.Closeable

/**
 * 所有辨識工作：物體 → 追蹤 → 人臉 → 寵物 → 找東西 → 警報。
 * 由 VisionService 在背景執行緒上呼叫 analyze()；畫面（MainActivity）只負責顯示結果。
 */
class VisionEngine(private val context: Context) : Closeable {

    companion object { private const val TAG = "VisionEngine" }

    /** 一幀的結果（給畫面顯示） */
    class Frame(
        val objects: List<TrackedObject>,
        val faces: List<FaceLabel>,
        val petNames: Map<Int, String>,
        val frameWidth: Int,
        val frameHeight: Int,
        val stats: String,
    )

    /** 畫面在前景時才會設定；所有回呼都在分析執行緒上 */
    interface Listener {
        fun onFrame(frame: Frame)
        fun onMessage(text: String)                       // 例如「測速中…」
        fun onToast(text: String)
        fun onEnrollStatus(text: String, done: Boolean)
        fun onAlert(text: String)
    }

    @Volatile var listener: Listener? = null

    val settings = Settings(context)
    val more = MoreSettings(context)
    val faceDb = FaceDatabase(context)
    val petDb = FaceDatabase(context, "pets.bin", PetPipeline.THRESHOLD)
    val memory = ObjectMemory(context)
    val selector = BackendSelector(context)
    val notifier = Notifier(context, more)
    private val powerMonitor = PowerMonitor(context)
    private val governor = PowerGovernor(context, settings)
    private val tracker = ObjectTracker()
    private val alerts = AlertManager(context, settings)

    private var detector: Detector? = null
    private var facePipeline: FacePipeline? = null
    private var petPipeline: PetPipeline? = null
    private var faceError: String? = null
    private var petError: String? = null
    private var frameBitmap: Bitmap? = null

    // ---- 畫面送來的要求（UI 執行緒寫、分析執行緒讀）----
    @Volatile var requestBenchmark = false
    @Volatile var requestBackend: Backend? = null
    @Volatile var pendingFaceEnroll: String? = null
    @Volatile var pendingPetEnroll: Pair<Int, String>? = null
    @Volatile var pendingCancel = false
    /** 找東西：正在找的類別（null = 沒在找） */
    @Volatile var searchCls: Int? = null

    val currentBackend: Backend? get() = detector?.backend

    // ---- 統計 ----
    private var windowStart = 0L
    private var frames = 0
    private var sumPre = 0f; private var sumInfer = 0f; private var sumPost = 0f
    private var sumFace = 0f
    private var statsText = ""

    init {
        alerts.onAlert = { msg ->
            val l = listener
            if (l != null) l.onAlert(msg)
            // 畫面不在前景（背景執行）才發系統通知；推播到家人手機則不論前景背景
            notifier.alert(msg, localNotification = l == null)
        }
    }

    fun analyze(image: ImageProxy) {
        image.use {
            val det = try {
                ensureDetector()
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
            val r = det.detect(bitmap, rotation)
            val objects = tracker.update(r.detections)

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

            // 找東西：記住位置；搜尋中的東西出現就通知
            memory.update(objects, bitmap, rotation, more.location, System.currentTimeMillis())
            searchCls?.let { c ->
                if (objects.any { it.cls == c }) {
                    searchCls = null
                    val where = more.location.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
                    alerts.found("🔍 找到了：${Labels.NAMES[c]}$where")
                }
            }

            alerts.check(objects, faces.faces, bitmap, rotation)

            val now = SystemClock.elapsedRealtime()
            if (objects.isNotEmpty() || faces.faces.isNotEmpty()) governor.reportActivity(now)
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
                    (faceError?.let { "人臉模型錯誤：$it\n" } ?: "") +
                        (petError?.let { "寵物模型錯誤：$it\n" } ?: "") +
                        (if (more.location.isNotEmpty()) "位置：${more.location}\n" else "") +
                        powerMonitor.read(),
                )
                resetStats()
                windowStart = now
            }
            listener?.onFrame(
                Frame(objects, faces.faces, petNames, r.frameWidth, r.frameHeight,
                    if (statsText.isEmpty()) det.backend.label else statsText)
            )
        }
    }

    // ---- 模型載入 ----

    private fun ensureDetector(): Detector {
        if (requestBenchmark) {
            requestBenchmark = false
            requestBackend = null
            detector?.close()
            detector = null
            return runBenchmark()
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
                    selector.markBad(want)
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
                selector.markBad(saved)
            }
        }
        return runBenchmark()
    }

    private fun runBenchmark(): Detector {
        val d = selector.benchmarkAll { msg -> listener?.onMessage(msg) }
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
    }

    /** RGBA 畫面轉 Bitmap，重複使用同一個 Bitmap。 */
    private fun toBitmap(image: ImageProxy): Bitmap {
        val plane = image.planes[0]
        if (plane.rowStride != image.width * 4) return image.toBitmap()
        var bmp = frameBitmap
        if (bmp == null || bmp.width != image.width || bmp.height != image.height) {
            bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
            frameBitmap = bmp
        }
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        return bmp
    }

    /** 只能在分析執行緒上呼叫 */
    override fun close() {
        detector?.close(); detector = null
        facePipeline?.close(); facePipeline = null
        petPipeline?.close(); petPipeline = null
        alerts.close()
        notifier.close()
    }
}
