package com.example.vision

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat

/**
 * 畫面：顯示相機預覽和辨識結果、名單、找東西、設定。
 * 辨識本身在 VisionService（背景服務）裡，所以關掉畫面也能繼續（需開啟「背景監看」）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var secondBox: View
    private lateinit var secondPreview: PreviewView
    private lateinit var secondOverlay: OverlayView
    private lateinit var stats: TextView
    private lateinit var alertBanner: TextView
    private lateinit var updateBanner: TextView
    private lateinit var soundStatus: TextView
    private lateinit var captionText: TextView
    private lateinit var robotStatus: TextView
    private lateinit var enrollStatus: TextView
    private lateinit var searchStatus: TextView
    private lateinit var gestureStatus: TextView
    private lateinit var recIndicator: TextView
    private lateinit var remoteIndicator: TextView
    private lateinit var queueIndicator: TextView
    private lateinit var btnRecord: Button
    private lateinit var zoomLabel: TextView

    private var service: VisionService? = null
    private val engine: VisionEngine? get() = service?.engine
    private var bound = false
    private val hideBanner = Runnable { alertBanner.visibility = View.GONE }
    private val hideGesture = Runnable { gestureStatus.visibility = View.GONE }
    private val recTick = object : Runnable {
        override fun run() {
            updateRecordingUi()
            if (service?.isRecording == true) recIndicator.postDelayed(this, 1000)
        }
    }
    /** 等使用者允許「儲存空間」權限後要存到相簿的錄影（Android 9 以下） */
    private var pendingExport: RecordingStore.Item? = null
    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            val item = pendingExport
            pendingExport = null
            if (ok && item != null) exportRecording(item)
            else if (!ok) Toast.makeText(this, "需要儲存空間權限才能存到相簿", Toast.LENGTH_LONG).show()
        }

    /** 打開聲音辨識時要麥克風權限；拒絕就保持關閉 */
    private var onMicResult: ((Boolean) -> Unit)? = null
    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            onMicResult?.invoke(ok); onMicResult = null
        }

    // 設定在服務還沒連上時也要能讀
    private lateinit var settings: Settings
    private lateinit var more: MoreSettings
    private lateinit var voice: VoiceSettings
    private var remoteViewers = 0
    private var remoteTalking = false
    private fun updateRemoteIndicator() {
        remoteIndicator.text = if (remoteTalking) "🎙️ 遠端說話中" else "👁️ 遠端觀看中（$remoteViewers）"
        remoteIndicator.visibility = if (remoteViewers > 0 || remoteTalking) View.VISIBLE else View.GONE
    }
    /** 迎賓看板（整個畫面變成店門口看板） */
    private val sign by lazy { SignBoard(this, voice) { engine } }
    private lateinit var p7: P7Settings
    private lateinit var updater: Updater
    /** 等使用者允許「安裝 App」權限後要繼續的更新 */
    private var pendingUpdate: Updater.Release? = null

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true || hasCamera()) startAndBind()
            else Toast.makeText(this, "需要相機權限才能辨識", Toast.LENGTH_LONG).show()
        }

    private val uiListener = object : VisionEngine.Listener {
        override fun onRemoteViewers(count: Int) = runOnUiThread { remoteViewers = count; updateRemoteIndicator() }
        override fun onRemoteTalk(talking: Boolean) = runOnUiThread { remoteTalking = talking; updateRemoteIndicator() }
        override fun onSurvey(open: Boolean) = runOnUiThread { showSurveyBar(open) }
        override fun onReview(show: Boolean) = runOnUiThread { showReviewQr(show) }
        override fun onZoneShot(bitmap: Bitmap) = runOnUiThread { zoneShotCb?.let { zoneShotCb = null; it(bitmap) } ?: Unit }
        override fun onQueue(called: Int, waiting: Int) = runOnUiThread { showQueue(called, waiting) }
        override fun onSecondFrame(frame: VisionEngine.Frame?) = runOnUiThread {
            if (frame == null) secondOverlay.setResults(emptyList(), emptyList(), emptyMap(), 1, 1, emptyMap())
            else secondOverlay.setResults(frame.objects, frame.faces, frame.petNames, frame.frameWidth, frame.frameHeight, frame.distances)
        }
        override fun onFrame(frame: VisionEngine.Frame) = runOnUiThread {
            overlay.setResults(frame.objects, frame.faces, frame.petNames, frame.frameWidth, frame.frameHeight, frame.distances)
            if (sign.showing) sign.onFrame(frame.objects)
            stats.text = frame.stats
            val s = engine?.searchCls
            if (s == null) searchStatus.visibility = View.GONE
            else if (searchStatus.visibility != View.VISIBLE) updateSearchStatus()   // 用說的開始找
        }
        override fun onMessage(text: String) = runOnUiThread { stats.text = text }
        override fun onToast(text: String) = runOnUiThread {
            Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
        }
        override fun onEnrollStatus(text: String, done: Boolean) = runOnUiThread { showEnrollStatus(text, done) }
        override fun onAlert(text: String) = runOnUiThread { showAlert(text) }
        override fun onSound(text: String?) = runOnUiThread {
            soundStatus.text = text ?: ""
            soundStatus.visibility = if (text == null) View.GONE else View.VISIBLE
        }
        override fun onCaption(text: String?) = runOnUiThread {
            captionText.text = text ?: ""
            captionText.visibility = if (text == null) View.GONE else View.VISIBLE
        }
        override fun onRobot(text: String?) = runOnUiThread {
            robotStatus.text = text ?: ""
            robotStatus.visibility = if (text == null) View.GONE else View.VISIBLE
        }
        override fun onGesture(text: String) = runOnUiThread {
            gestureStatus.text = text
            gestureStatus.visibility = View.VISIBLE
            gestureStatus.removeCallbacks(hideGesture)
            gestureStatus.postDelayed(hideGesture, 2500)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as VisionService.LocalBinder).service
            service = s
            s.engine.listener = uiListener
            s.engine.queueChanged()
            s.onRecordingChanged = { runOnUiThread { updateRecordingUi() } }
            s.onZoomChanged = { runOnUiThread { updateZoomLabel(it) } }
            s.onCameraChanged = { runOnUiThread { overlay.mirror = s.useFrontCamera; secondOverlay.mirror = !s.useFrontCamera } }
            s.onDualChanged = { runOnUiThread { updateDualUi() } }
            s.attachSecondPreview(secondPreview.surfaceProvider)
            updateZoomLabel(s.zoomRatio)
            s.attachPreview(previewView.surfaceProvider)
            updateRecordingUi()
            overlay.mirror = s.useFrontCamera
            updateDualUi()
            s.cameraError?.let { stats.text = "相機啟動失敗：$it" }
            updateSearchStatus()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 返回鍵：迎賓看板開著時先關看板
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sign.showing) { sign.hide(); return }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        secondBox = findViewById(R.id.secondBox)
        secondPreview = findViewById<PreviewView>(R.id.secondPreview).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE   // 疊在主畫面上要用 TextureView
        }
        secondOverlay = findViewById(R.id.secondOverlay)
        // 點小視窗：前後鏡頭交換（主畫面換成另一個）
        secondBox.setOnClickListener { findViewById<Button>(R.id.btnFlip).performClick() }
        stats = findViewById(R.id.stats)
        alertBanner = findViewById(R.id.alertBanner)
        updateBanner = findViewById(R.id.updateBanner)
        soundStatus = findViewById(R.id.soundStatus)
        captionText = findViewById(R.id.captionText)
        robotStatus = findViewById(R.id.robotStatus)
        updateBanner.setOnClickListener { updater.known?.let { showUpdate(it) } }
        enrollStatus = findViewById(R.id.enrollStatus)
        searchStatus = findViewById(R.id.searchStatus)
        gestureStatus = findViewById(R.id.gestureStatus)
        recIndicator = findViewById(R.id.recIndicator)
        remoteIndicator = findViewById(R.id.remoteIndicator)
        queueIndicator = findViewById(R.id.queueIndicator)
        btnRecord = findViewById(R.id.btnRecord)
        zoomLabel = findViewById(R.id.zoomLabel)
        setupZoomTouch()
        stats.text = "載入模型中…"

        settings = Settings(this)
        more = MoreSettings(this)
        voice = VoiceSettings(this)
        p7 = P7Settings(this)
        updater = Updater(this)
        CustomVocab.load(this)
        stats.visibility = if (settings.showStats) View.VISIBLE else View.GONE

        enrollStatus.setOnClickListener { engine?.pendingCancel = true; engine?.cancelTeach() }   // 點一下取消登記／教學
        searchStatus.setOnClickListener { engine?.searchCls = null; updateSearchStatus() }
        findViewById<Button>(R.id.btnLists).setOnClickListener { showLists() }
        findViewById<Button>(R.id.btnFind).setOnClickListener { showFind() }
        findViewById<Button>(R.id.btnFlip).setOnClickListener {
            service?.let {
                if (it.isRecording) {
                    Toast.makeText(this, "錄影中不能翻轉鏡頭，請先停止錄影", Toast.LENGTH_SHORT).show()
                } else {
                    it.flipCamera(); overlay.mirror = it.useFrontCamera; secondOverlay.mirror = !it.useFrontCamera
                }
            }
        }
        btnRecord.setOnClickListener { onRecordButton() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
    }

    override fun onStart() {
        super.onStart()
        val need = ArrayList<String>()
        if (!hasCamera()) need.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isEmpty()) startAndBind() else permissions.launch(need.toTypedArray())
        refreshUpdateBanner()
        if (updater.shouldAutoCheck()) {
            updater.check { r, _ ->
                refreshUpdateBanner()
                // 新版本第一次發現時跳出說明；之後只留橫幅，不會每次開 App 都跳
                if (r != null && r.versionCode != updater.skipped && r.versionCode != updater.prompted) {
                    updater.prompted = r.versionCode
                    showUpdate(r)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 從「允許安裝 App」設定頁回來
        pendingUpdate?.let { r ->
            if (updater.canInstall()) { pendingUpdate = null; downloadUpdate(r) }
        }
    }

    override fun onStop() {
        sign.hide()
        service?.let {
            it.onRecordingChanged = null
            it.onZoomChanged = null
            it.onCameraChanged = null
            it.onDualChanged = null
            it.engine.listener = null
            it.detachSecondPreview()
            it.detachPreview()
        }
        if (bound) { unbindService(connection); bound = false }
        service = null
        // 沒開「背景監看」：離開畫面就停止
        if (!more.background) stopService(Intent(this, VisionService::class.java))
        super.onStop()
    }

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startAndBind() {
        if (bound) return
        val intent = Intent(this, VisionService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bound = bindService(intent, connection, BIND_AUTO_CREATE)
    }

    // ---- 警報、狀態 ----

    private fun showAlert(msg: String) {
        alertBanner.text = msg
        alertBanner.visibility = View.VISIBLE
        alertBanner.removeCallbacks(hideBanner)
        alertBanner.postDelayed(hideBanner, 3000)
    }

    private fun showEnrollStatus(msg: String, done: Boolean) {
        if (done) {
            enrollStatus.visibility = View.GONE
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } else {
            enrollStatus.text = "$msg\n（點這裡取消）"
            enrollStatus.visibility = View.VISIBLE
        }
    }

    private fun updateSearchStatus() {
        val c = engine?.searchCls
        if (c == null) {
            searchStatus.visibility = View.GONE
        } else {
            searchStatus.text = "🔍 正在找：${Labels.name(c)}（點這裡取消）"
            searchStatus.visibility = View.VISIBLE
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---- 縮放 ----

    /** 兩指捏合縮放、點兩下回到 1×（手勢 👎 也可以縮放） */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupZoomTouch() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                service?.let { it.setZoom(it.zoomRatio * d.scaleFactor) }
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                service?.setZoom(1f)
                return true
            }
        })
        overlay.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            taps.onTouchEvent(ev)
            true
        }
    }

    private fun updateZoomLabel(ratio: Float) {
        if (kotlin.math.abs(ratio - 1f) < 0.05f) {
            zoomLabel.visibility = View.GONE
        } else {
            zoomLabel.text = "%.1f×".format(ratio) + when {
                service?.useUltraWide == true -> "（超廣角）"
                ratio < 0.95f -> "（廣角）"
                else -> ""
            }
            zoomLabel.visibility = View.VISIBLE
        }
    }

    // ---- 手勢動作設定 ----

    private fun toast(msg: String, long: Boolean = false) =
        Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    private fun showGestureMap() {
        val map = GestureMap(this)
        val ui = SheetUi(this)
        ui.title("手勢動作")
        ui.note("點一下手勢就可以修改它要做的事。")
        for (g in GestureControl.LABELS.keys) {
            val r = map.get(g, 'R'); val l = map.get(g, 'L')
            ui.item(GestureControl.LABELS[g] ?: g,
                if (r == l) "左右手：${r.label}" else "右手：${r.label}　左手：${l.label}") { chooseGestureHand(g) }
        }
        ui.show(
            SheetUi.Btn("恢復預設") { map.reset(); toast("已恢復預設"); showGestureMap() },
            SheetUi.Btn("關閉"),
        )
    }

    private fun chooseGestureHand(gesture: String) {
        val ui = SheetUi(this)
        ui.title(GestureControl.LABELS[gesture] ?: gesture)
        ui.item("右手") { chooseGestureAction(gesture, "R") }
        ui.item("左手") { chooseGestureAction(gesture, "L") }
        ui.item("左右手一起設") { chooseGestureAction(gesture, "RL") }
        ui.show(SheetUi.Btn("返回") { showGestureMap() })
    }

    private fun chooseGestureAction(gesture: String, hands: String) {
        val map = GestureMap(this)
        val current = map.get(gesture, hands[0])
        val handText = when (hands) { "R" -> "右手"; "L" -> "左手"; else -> "左右手" }
        val ui = SheetUi(this)
        ui.title("$handText ${GestureControl.LABELS[gesture]}")
        for (a in GestureAction.values()) {
            ui.item(if (a == current) "✓ ${a.label}" else a.label) {
                for (h in hands) map.set(gesture, h, a)
                showGestureMap()
            }
        }
        ui.show(SheetUi.Btn("返回") { showGestureMap() })
    }

    // ---- 錄影 ----

    private fun onRecordButton() {
        val s = service ?: run { requireEngine(); return }
        if (s.isRecording) {
            s.stopRecording()
            return
        }
        val count = RecordingStore.list(this).size
        val ui = SheetUi(this)
        ui.title("錄影")
        ui.item("開始錄影", "連辨識結果一起記錄，不錄聲音") { startRecording() }
        ui.item("拍照") { if (!s.takePhoto()) toast("相機還沒準備好，請稍候") }
        ui.item("查看錄影（$count 段）") { showRecordings() }
        ui.show(SheetUi.Btn("關閉"))
    }

    private fun startRecording() {
        val s = service ?: return
        val err = s.startRecording()
        if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show()
        else Toast.makeText(this, "開始錄影（不錄聲音；離開畫面會自動停止並存檔）", Toast.LENGTH_SHORT).show()
        updateRecordingUi()
    }

    private fun updateRecordingUi() {
        val s = service
        val rec = s?.isRecording == true
        btnRecord.text = if (rec) "■ 停止" else "錄影"
        if (rec) {
            val started = s!!.recordingStartedAt
            recIndicator.text = if (started == 0L) "● 準備錄影…"
            else "● 錄影中 " + RecordingStore.formatTime(SystemClock.elapsedRealtime() - started)
            recIndicator.visibility = View.VISIBLE
            recIndicator.removeCallbacks(recTick)
            recIndicator.postDelayed(recTick, 1000)
        } else {
            recIndicator.visibility = View.GONE
            recIndicator.removeCallbacks(recTick)
        }
    }

    private fun showRecordings() {
        val items = RecordingStore.list(this)
        val ui = SheetUi(this)
        if (items.isEmpty()) {
            ui.title("錄影")
            ui.note("還沒有錄影。按「錄影 → 開始錄影」就可以錄。")
            ui.show(SheetUi.Btn("關閉"))
            return
        }
        val total = items.sumOf { it.video.length() + it.log.length() } / 1048576f
        ui.title("錄影（%d 段，%.0f MB）".format(items.size, total))
        for (it in items) {
            ui.item(DateUtils.formatDateTime(this, it.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or
                    DateUtils.FORMAT_NUMERIC_DATE),
                RecordingStore.formatTime(it.durationMs) + "　%.1f MB".format(it.video.length() / 1048576f)) {
                showRecordingActions(it)
            }
        }
        ui.show(
            SheetUi.Btn("全部刪除", SheetUi.Kind.DANGER) {
                confirmDelete("全部 ${items.size} 段錄影") { items.forEach { RecordingStore.delete(it) } }
            },
            SheetUi.Btn("關閉"),
        )
    }

    private fun showRecordingActions(item: RecordingStore.Item) {
        val ui = SheetUi(this)
        ui.title(RecordingStore.formatTime(item.durationMs) + " 的錄影")
        ui.item("播放", "顯示辨識框和時間軸") {
            startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_VIDEO, item.video.path))
        }
        ui.item("存到相簿", "只有影片，沒有框") { exportRecording(item) }
        ui.item("刪除") { confirmDelete("這段錄影") { RecordingStore.delete(item) } }
        ui.show(SheetUi.Btn("返回") { showRecordings() })
    }

    private fun exportRecording(item: RecordingStore.Item) {
        if (RecordingStore.exportNeedsPermission && ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingExport = item
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        Toast.makeText(this, "存到相簿中…", Toast.LENGTH_SHORT).show()
        Thread {
            val err = RecordingStore.exportToGallery(applicationContext, item)
            runOnUiThread {
                Toast.makeText(this, err?.let { "存到相簿失敗：$it" } ?: "已存到相簿（影片 / 即時辨識）",
                    Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    // ---- 滿意度調查：客人離開時畫面下方出現 😊 😐 😞（30 秒） ----
    private var surveyBar: android.widget.LinearLayout? = null
    private val hideSurvey = Runnable { surveyBar?.visibility = View.GONE }

    private fun showSurveyBar(open: Boolean) {
        // 加在最上層（迎賓看板開著也看得到）
        val root = window.decorView as android.view.ViewGroup
        val bar = surveyBar ?: android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xE6101420.toInt())
            setPadding(dp(8), dp(10), dp(8), dp(10))
            addView(TextView(this@MainActivity).apply {
                text = "今天還滿意嗎？"; setTextColor(0xFFFFFFFF.toInt()); textSize = 18f; setPadding(dp(4), 0, dp(10), 0)
            })
            for ((score, label) in listOf(2 to "😊\n滿意", 1 to "😐\n普通", 0 to "😞\n不滿意")) addView(TextView(this@MainActivity).apply {
                text = label; textSize = 22f; gravity = android.view.Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(when (score) { 2 -> 0xFF1F8A4C.toInt(); 1 -> 0xFF8A7A1F.toInt(); else -> 0xFFB03A2E.toInt() })
                setPadding(dp(16), dp(8), dp(16), dp(8))
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(5), 0, dp(5), 0) }
                setOnClickListener { engine?.surveyAnswer(score, "點螢幕"); showSurveyBar(false) }
            })
            root.addView(this, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM))
            surveyBar = this
        }
        root.removeCallbacks(hideSurvey)
        if (open) {
            @Suppress("DEPRECATION")
            val navH = root.rootWindowInsets?.systemWindowInsetBottom ?: 0
            bar.setPadding(dp(8), dp(10), dp(8), dp(10) + navH)
            bar.visibility = View.VISIBLE
            bar.bringToFront()
            root.postDelayed(hideSurvey, 30_000L)
        } else bar.visibility = View.GONE
    }

    /** 滿意度調查設定 */
    private fun showShopSurvey() {
        val e = engine
        val ui = SheetUi(this)
        ui.title("😊 滿意度調查")
        ui.note("客人離開時（說謝謝光臨的時候）改說「謝謝光臨，今天還滿意嗎？」，接下來 30 秒：\n" +
            "• 客人說「很好」「不錯」「普通」「不滿意」「太慢了」（要打開字幕；英日韓也聽得懂）\n" +
            "• 或比 👍／👎（手勢控制沒開也會看，只看這 30 秒）\n" +
            "• 或點畫面下方的 😊 😐 😞（平板放門口最方便）\n" +
            "一次只收一個回答。客人不滿意會說「很抱歉，已經請店員過來了解」，門口叮咚、推播給店員。每天的滿意度會寫在來客統計和打烊報告裡。")
        ui.toggle("滿意度調查", null, { voice.shopSurvey }) { voice.shopSurvey = it }
        ui.toggle("客人不滿意時推播給店員", null, { voice.shopSurveyPush }) { voice.shopSurveyPush = it }
        e?.customers?.today()?.let { d -> e.customers.satText(d.good, d.ok, d.bad)?.let { ui.info("今天：$it") } }
        ui.show(SheetUi.Btn("關閉"))
    }

    /** 熟客生日問候、來店集點設定 */
    private fun showShopStamp() {
        var reward = voice.shopStampReward
        val ui = SheetUi(this)
        ui.title("🎂 生日問候・🎁 來店集點")
        ui.section("🎂 熟客生日問候")
        ui.toggle("熟客生日問候", "在「熟客名單」點客人填生日；生日當天或之後 7 天內來店，歡迎之後說「王先生，祝您生日快樂！」（一年一次），並推播給店員準備小驚喜",
            { voice.shopBirthday }) { voice.shopBirthday = it }
        ui.section("🎁 來店集點")
        ui.toggle("來店集點", "認得臉的客人每來一次（隔 30 分鐘以上）自動集 1 點，不用帶卡。差一點時說「再來一次就集滿點數囉」；集滿時說「恭喜您集滿 10 點，可以兌換…，請跟店員說喔」，叮咚、推播給店員，點數重新算。要打開「認得熟客」",
            { voice.shopStamp }) { voice.shopStamp = it }
        ui.note("幾點換一次：")
        val goals = intArrayOf(5, 8, 10, 15, 20)
        ui.choice("5", "8", "10", "15", "20", selected = goals.indexOf(voice.shopStampGoal).let { if (it < 0) 2 else it })
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopStampGoal = goals[i] } }
        ui.field("集滿送什麼（中文，例如：一杯美式咖啡）", voice.shopStampReward, "一杯美式咖啡", afterChangeText { reward = it })
        ui.note("點數跟著臉走：看錯（長得像、戴口罩）可能集到別人身上，可以在熟客名單手動改點數。只存在這支手機；90 天沒來的客人連點數一起刪掉（有名字、備註、生日的會留著）。")
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) { voice.shopStampReward = reward.trim(); toast("已儲存") })
    }

    // ---- 邀請留評論：畫面中間出現評論 QR Code（20 秒，點一下關掉） ----
    private var reviewBox: android.widget.LinearLayout? = null
    private val hideReview = Runnable { reviewBox?.visibility = View.GONE }

    private fun showReviewQr(show: Boolean) {
        val root = window.decorView as android.view.ViewGroup
        root.removeCallbacks(hideReview)
        if (!show) { reviewBox?.visibility = View.GONE; return }
        val url = voice.shopReviewUrl.trim()
        if (url.isEmpty()) return
        val bmp = SignBoard.qr(url, 480) ?: return
        reviewBox?.let { root.removeView(it) }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xF2101420.toInt())
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(TextView(this@MainActivity).apply {
                text = "⭐ 掃描幫我們留評論"; setTextColor(0xFFFFD60A.toInt()); textSize = 24f; gravity = android.view.Gravity.CENTER
                setPadding(0, 0, 0, dp(12))
            })
            addView(android.widget.ImageView(this@MainActivity).apply { setImageBitmap(bmp) }, android.widget.LinearLayout.LayoutParams(dp(240), dp(240)))
            addView(TextView(this@MainActivity).apply {
                text = "謝謝您！ Thank you!"; setTextColor(0xFFFFFFFF.toInt()); textSize = 18f; gravity = android.view.Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            })
            setOnClickListener { visibility = View.GONE }
        }
        root.addView(box, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
        reviewBox = box
        box.bringToFront()
        root.postDelayed(hideReview, 20_000L)
    }

    /** 邀請留評論設定 */
    private fun showShopReview() {
        var url = voice.shopReviewUrl
        val ui = SheetUi(this)
        ui.title("⭐ 邀請留評論")
        ui.note("客人說滿意（😊）之後，或沒開滿意度調查時送客的時候（30 分鐘最多一次），說「如果喜歡我們，歡迎掃描畫面上的 QR Code 幫我們留個評論」，畫面中間出現評論 QR Code 20 秒（迎賓看板也會一直顯示）。英日韓客人用他的語言說。")
        ui.toggle("邀請留評論", null, { voice.shopReview }) { voice.shopReview = it }
        ui.field("評論網址（Google 地圖「索取更多評論」的連結）", voice.shopReviewUrl, "https://g.page/r/…/review", afterChangeText { url = it })
        ui.note("Google 商家：在 Google 地圖找到自己的店 →「索取評論」或「分享評論表單」→ 複製連結貼在這裡。沒填網址只會用說的邀請。")
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("試試看") { voice.shopReviewUrl = url.trim(); showReviewQr(true) },
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) { voice.shopReviewUrl = url.trim(); toast("已儲存") })
    }

    /** 節日問候設定 */
    private fun showShopHoliday() {
        var date = voice.shopHolidayDate
        var text = voice.shopHolidayText
        val ui = SheetUi(this)
        ui.title("🎊 節日問候")
        ui.note("節日當天歡迎光臨前面加祝福（「新年快樂，恭喜發財，歡迎光臨」），送客時加一句（「祝您中秋節快樂」），迎賓看板也會顯示。英日韓客人用他的語言（Happy New Year!）。\n" +
            "內建：元旦、春節（除夕到初五）、元宵、情人節、兒童節、母親節、端午、父親節、中秋、聖誕節、跨年。農曆節日算到 2030 年。")
        ui.toggle("節日問候", null, { voice.shopHoliday }) { voice.shopHoliday = it }
        val h = Holidays.today(customDate = voice.shopHolidayDate, customText = voice.shopHolidayText)
        ui.info(if (h != null) "今天：${h.emoji} ${h.zh}" else "今天不是節日")
        ui.section("自訂節日（週年慶、開幕紀念日…）")
        ui.field("日期（例如 5/20）", voice.shopHolidayDate, "5/20", afterChangeText { date = it })
        ui.field("祝福（例如：週年慶快樂）", voice.shopHolidayText, "週年慶快樂", afterChangeText { text = it })
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY, keepOpen = true) {
            val d = Holidays.parseDate(date)
            if (d == null) { toast("看不懂日期，請寫成 5/20") }
            else { voice.shopHolidayDate = d; voice.shopHolidayText = text.trim().take(30); toast("已儲存"); ui.dismiss() }
        })
    }

    /** 訂位接待：今天、明天的訂位；新增、到了、刪除 */
    private fun showShopReserve() {
        val e = requireEngine() ?: return
        val res = e.reservations
        val ui = SheetUi(this)
        ui.title("📅 訂位接待")
        ui.note("輸入訂位（姓名、時間、人數）。客人到了：\n" +
            "• 認得臉的熟客（熟客名單有名字）在訂位前後 1 小時內來 → 自動說「王先生您好，您訂了 7 點 4 位，店員馬上帶您入座」\n" +
            "• 客人說「我有訂位，姓王」（要打開字幕）→ 對得上就帶位，對不上請店員確認\n" +
            "都會叮咚、推播給店員。過了 15 分鐘還沒到會推播提醒。")
        ui.toggle("訂位接待", null, { voice.shopReserve }) { voice.shopReserve = it }
        val today = Customers.day(System.currentTimeMillis())
        val list = res.all()
        ui.section("訂位（${list.size}）")
        if (list.isEmpty()) ui.note("還沒有訂位")
        for (r in list) {
            val dayLabel = if (r.day == today) "今天" else r.day.substring(5).replace('-', '/')
            ui.item((if (r.arrived) "✅ " else "📅 ") + "$dayLabel ${r.label}", if (r.arrived) "已到，點一下改回未到或刪除" else "點一下：到了／刪除") {
                ui.dismiss()
                val u = SheetUi(this)
                u.title(r.label)
                u.show(SheetUi.Btn("刪除", SheetUi.Kind.DANGER) { res.remove(r.id); showShopReserve() },
                    SheetUi.Btn(if (r.arrived) "改回未到" else "到了", SheetUi.Kind.PRIMARY) { res.setArrived(r.id, !r.arrived); showShopReserve() })
            }
        }
        ui.section("新增訂位")
        val name = ui.input("姓名（例如：王先生）")
        val time = ui.input("時間（例如 19:00）")
        val note = ui.input("備註（可不填，例如：靠窗、兒童椅）")
        ui.note("哪一天：")
        val days = ui.choice("今天", "明天", "後天")
        ui.note("幾位：")
        val sizes = intArrayOf(1, 2, 3, 4, 5, 6, 8, 10)
        val sizeRb = ui.choice(*sizes.map { "$it" }.toTypedArray(), selected = 1)
        ui.show(SheetUi.Btn("關閉"), SheetUi.Btn("新增", SheetUi.Kind.PRIMARY, keepOpen = true) {
            val n = name.text.toString().trim()
            val m = Regex("^(\\d{1,2})[:：點.]?(\\d{2})?$").find(time.text.toString().trim().replace("半", "30"))
            val hh = m?.groupValues?.get(1)?.toIntOrNull()
            val mm = m?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            if (n.isEmpty()) { toast("請輸入姓名"); return@Btn }
            if (hh == null || hh > 23 || mm > 59) { toast("時間請寫成 19:00"); return@Btn }
            val di = days.indexOfFirst { it.isChecked }.coerceAtLeast(0)
            val day = Customers.day(System.currentTimeMillis() + di * 86_400_000L)
            val size = sizes[sizeRb.indexOfFirst { it.isChecked }.coerceAtLeast(0)]
            res.add(n, day, "%02d:%02d".format(hh, mm), size, note.text.toString().trim())
            toast("已新增"); ui.dismiss(); showShopReserve()
        })
    }

    // ---- 櫃台禁區（員工區）：在畫面上畫出不讓客人進去的格子 ----
    private var zoneShotCb: ((Bitmap) -> Unit)? = null

    private fun showShopZone() {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title("🚫 櫃台禁區提醒")
        ui.note("在畫面上把櫃台後面、倉庫門口等員工區塗起來。不是店員的人（店員要登記在人臉名單）走進去 2 秒：\n" +
            "• 營業中：說「不好意思，這裡是員工區，需要什麼請跟店員說喔」，叮咚、推播給店員\n" +
            "• 打烊後：推播「🚨 打烊後有人進入員工區」\n" +
            "人還在的話每分鐘再提醒一次。看的是人的身體中心點在哪一格。")
        ui.toggle("櫃台禁區提醒", null, { voice.shopZone }) { voice.shopZone = it }
        ui.toggle("營業中用說的提醒客人", "關掉的話只叮咚、推播給店員", { voice.shopZoneSay }) { voice.shopZoneSay = it }
        val n = voice.shopZoneCells.count { it == '1' }
        ui.info(if (n == 0) "還沒畫禁區" else "已畫 $n 格")
        ui.show(SheetUi.Btn("關閉"), SheetUi.Btn("清除禁區", SheetUi.Kind.DANGER) { voice.shopZoneCells = ""; toast("已清除") },
            SheetUi.Btn("畫禁區", SheetUi.Kind.PRIMARY) {
                zoneShotCb = { bmp -> showZoneEditor(bmp) }
                e.zoneShotWanted = true
                overlay.postDelayed({
                    if (zoneShotCb != null) { zoneShotCb = null; e.zoneShotWanted = false; toast("拿不到畫面：請先打開商店模式、鏡頭開著", true) }
                }, 4_000L)
            })
    }

    private fun showZoneEditor(bmp: Bitmap) {
        val cols = VisionEngine.ZONE_COLS; val rows = VisionEngine.ZONE_ROWS
        val cells = voice.shopZoneCells.let { if (it.length == cols * rows) it.toCharArray() else CharArray(cols * rows) { '0' } }
        val ui = SheetUi(this)
        ui.title("🚫 畫禁區")
        ui.note("點格子（或用手指拖過去）塗紅色 = 員工區；再點一次取消。")
        val grid = object : View(this) {
            val fill = android.graphics.Paint().apply { color = 0x88FF3B30.toInt() }
            val line = android.graphics.Paint().apply { color = 0xAAFFFFFF.toInt(); strokeWidth = dp(1).toFloat() }
            var paintTo = '1'
            var lastCell = -1
            override fun onMeasure(w: Int, h: Int) {
                val width = MeasureSpec.getSize(w)
                setMeasuredDimension(width, width * bmp.height / bmp.width)
            }
            override fun onDraw(c: android.graphics.Canvas) {
                c.drawBitmap(bmp, null, android.graphics.Rect(0, 0, width, height), null)
                val cw = width / cols.toFloat(); val ch = height / rows.toFloat()
                for (r in 0 until rows) for (k in 0 until cols) if (cells[r * cols + k] == '1') c.drawRect(k * cw, r * ch, (k + 1) * cw, (r + 1) * ch, fill)
                for (k in 1 until cols) c.drawLine(k * cw, 0f, k * cw, height.toFloat(), line)
                for (r in 1 until rows) c.drawLine(0f, r * ch, width.toFloat(), r * ch, line)
            }
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
                val k = (ev.x / width * cols).toInt().coerceIn(0, cols - 1)
                val r = (ev.y / height * rows).toInt().coerceIn(0, rows - 1)
                val i = r * cols + k
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { parent.requestDisallowInterceptTouchEvent(true); paintTo = if (cells[i] == '1') '0' else '1'; cells[i] = paintTo; lastCell = i; invalidate() }
                    android.view.MotionEvent.ACTION_MOVE -> if (i != lastCell) { cells[i] = paintTo; lastCell = i; invalidate() }
                }
                return true
            }
        }
        ui.body.addView(grid, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) {
            val s = String(cells)
            voice.shopZoneCells = if ('1' in s) s else ""
            if ('1' in s && !voice.shopZone) voice.shopZone = true
            toast(if ('1' in s) "已儲存，櫃台禁區提醒已打開" else "已清除禁區")
        })
    }

    private fun requireEngine(): VisionEngine? = engine ?: run {
        Toast.makeText(this, "還在啟動中，請稍候", Toast.LENGTH_SHORT).show(); null
    }

    // ---- 名單（人臉、寵物）----

    private fun showLists() {
        val ui = SheetUi(this)
        ui.title("名單")
        ui.item("人臉名單", "登記的家人朋友；其他人一律顯示「陌生人」") { showFaceList() }
        ui.item("寵物名單", "登記的貓狗名字") { showPetList() }
        ui.item("自訂物品", "要偵測的東西") { showCustomItems() }
        ui.item("房間", "教它認得家裡的每個房間") { showRooms() }
        ui.item("居家檢查", "門窗、燈、爐火的狀態") { showHomeCheck() }
        ui.show(SheetUi.Btn("關閉"))
    }

    /** 家人的聲紋：學了幾句；點一下刪除 */
    private fun showVoicePrints() {
        val e = requireEngine() ?: return
        val vp = e.voicePrint
        val people = vp.people()
        val ui = SheetUi(this)
        ui.title("🎙️ 家人的聲紋")
        ui.note("登記的家人單獨站在鏡頭前、被認出時說話，就會學他的聲音（每人留最近 ${VoicePrint.MAX_SAMPLES} 句）；" +
            "學滿 ${VoicePrint.MIN_SAMPLES} 句後，不在鏡頭前也認得出是誰說的。要先打開字幕。" +
            "聲紋只存在這支手機。認錯人的話，刪掉重學。點名字可以刪除。")
        if (!VoicePrint.modelReady(this)) ui.note("聲紋模型還沒下載（打開字幕和聲紋後會自動下載約 ${VoicePrint.DOWNLOAD_MB} MB）。")
        if (people.isEmpty()) ui.note("還沒有學到任何人的聲音。")
        for (p in people) {
            val n = vp.count(p)
            ui.item(p, if (n >= VoicePrint.MIN_SAMPLES) "已學 $n 句，認得出" else "已學 $n 句，再 ${VoicePrint.MIN_SAMPLES - n} 句就認得出") {
                confirmDelete("${p}的聲紋") { vp.clear(p); showVoicePrints() }
            }
        }
        val btns = mutableListOf<SheetUi.Btn>()
        if (VoicePrint.modelReady(this)) btns += SheetUi.Btn("刪除聲紋模型", SheetUi.Kind.DANGER) {
            confirmDelete("聲紋模型（家人的聲紋會留著）") { SoundSettings(this).voicePrint = false; e.voicePrint.close(); VoicePrint.deleteModel(this) }
        }
        btns += SheetUi.Btn("關閉")
        ui.show(*btns.toTypedArray())
    }

    /** 助理的記憶：每個家人各自一份，只存在手機 */
    private fun showPersonMemory() {
        val e = requireEngine() ?: return
        val m = e.personMemory
        val people = m.people()
        val ui = SheetUi(this)
        ui.title("🧠 助理的記憶")
        ui.note("家人站在鏡頭前（或聽聲音認得出是誰）時，跟助理說「記住我喜歡喝無糖咖啡」「記起來我每天八點吃藥」它就會記住；" +
            "之後問「我喜歡喝什麼」會照記憶回答。說「忘掉咖啡的事」「忘掉全部」可以刪。\n" +
            "記憶只存在這支手機；只有那個人在鏡頭前時才把他的記憶送給雲端 AI。「回到預設值」不會刪記憶。點一條可以刪除。")
        if (people.isEmpty()) ui.note("還沒有記住任何事。")
        for (p in people) {
            ui.section(p)
            m.get(p).forEachIndexed { i, it ->
                ui.item(it.text, java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.TAIWAN).format(java.util.Date(it.time))) {
                    confirmDelete("記憶「${it.text}」") { m.remove(p, i); ui.dismiss(); showPersonMemory() }
                }
            }
            ui.buttons(ui.button("忘掉${p}的全部記憶") { confirmDelete("${p}的全部記憶") { m.clear(p); ui.dismiss(); showPersonMemory() } })
        }
        ui.show(SheetUi.Btn("關閉"))
    }

    /** 熟客名單：來過 2 次以上（或取了名字）的客人；點一下取名字或刪除 */
    private fun showRegulars() {
        val e = requireEngine() ?: return
        val c = e.customers
        val list = c.regulars()
        val ui = SheetUi(this)
        ui.title("🛎️ 熟客名單（${list.size} 位）")
        ui.note("商店模式打開「認得熟客」時，客人的臉部特徵會自動記下來（不存照片），同一位客人隔 30 分鐘以上再來算來第二次，" +
            "之後會說「歡迎再次光臨」；取了名字會叫名字（例如「王先生」）。全部只存在這支手機，${Customers.KEEP_DAYS} 天沒來自動刪掉。" +
            "看錯難免（長得像、戴口罩）。建議在店裡貼告示，告知有使用影像辨識。點一位可以取名字、寫備註或刪除。")
        if (list.isEmpty()) ui.note("還沒有熟客（共記得 ${c.count()} 位客人）。")
        val fmt = java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.TAIWAN)
        for (x in list) {
            val avg = if (x.visits > 0 && x.totalMs > 0) "，平均待 ${(x.totalMs / x.visits / 60_000L).coerceAtLeast(1)} 分鐘" else ""
            ui.item(x.label + (x.gender?.let { "（$it）" } ?: ""), "來了 ${x.visits} 次，上次 ${fmt.format(java.util.Date(x.lastSeen))}$avg" + (if (x.note.isNotEmpty()) "\n📝 ${x.note}" else "") +
                (if (x.birthday.isNotEmpty()) "\n🎂 ${x.birthday.replace('-', '/')}" else "") + (if (voice.shopStamp) "　🎟️ ${x.stamps}／${voice.shopStampGoal} 點" else "")) {
                ui.dismiss(); showRegular(x)
            }
        }
        val btns = mutableListOf<SheetUi.Btn>()
        if (c.count() > 0) btns += SheetUi.Btn("全部刪除", SheetUi.Kind.DANGER) {
            confirmDelete("所有客人的臉部特徵（${c.count()} 位，來客統計會留著）") { c.clearCustomers() }
        }
        btns += SheetUi.Btn("關閉")
        ui.show(*btns.toTypedArray())
    }

    private fun showRegular(x: Customers.Customer) {
        val e = requireEngine() ?: return
        var name = x.name
        var note = x.note
        var bday = x.birthday.replace('-', '/')
        var stamps = x.stamps.toString()
        val ui = SheetUi(this)
        ui.title(x.label)
        ui.field("名字（例如：王先生、陳小姐；空白＝不叫名字）", x.name, "王先生", afterChangeText { name = it })
        ui.field("📝 備註（例如：喜歡無糖、常買拿鐵、對花生過敏）", x.note, "喜歡無糖", afterChangeText { note = it })
        ui.note("備註會寫在熟客到店的推播裡（「推播寫客人名字」關掉時不寫）；這位客人在鏡頭前時，備註也會和問題一起送給雲端 AI，讓助理參考（不會直接念出來）。只存在這支手機。")
        ui.field("🎂 生日（月/日，例如 12/25；空白＝不知道）", bday, "12/25", afterChangeText { bday = it })
        ui.field("🎟️ 集點（現在幾點${if (voice.shopStamp) "，集滿 ${voice.shopStampGoal} 點" else "；來店集點沒開"}）", stamps, "0", afterChangeText { stamps = it })
        if (x.rewards > 0) ui.note("已經兌換過 ${x.rewards} 次。")
        ui.show(
            SheetUi.Btn("刪除", SheetUi.Kind.DANGER) { confirmDelete("${x.label}的臉部特徵") { e.customers.remove(x.id); showRegulars() } },
            SheetUi.Btn("取消") { showRegulars() },
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) {
                e.customers.rename(x.id, name); e.customers.setNote(x.id, note)
                if (e.customers.setBirthday(x.id, bday) == null) toast("生日看不懂，請寫成 12/25", long = true)
                stamps.trim().toIntOrNull()?.let { if (it != x.stamps) e.customers.setStamps(x.id, it) }
                showRegulars()
            },
        )
    }

    /** 店家資料：客人問助理（AI 回覆）就照這個回答 */
    private fun showShopInfo() {
        val ui = SheetUi(this)
        ui.title("🏪 店家資料")
        ui.note("寫下客人常問的事，客人問助理時就照這個回答；沒寫到的會說不確定、請問店員。要打開字幕和 AI 回覆。" +
            "⚠️ 這些文字會和聽到的話一起送到雲端 AI（Groq／Gemini），不要寫密碼以外不能公開的事（Wi-Fi 密碼本來就給客人的可以寫）。")
        val box = ui.input("例如：\n營業時間 9:00～21:00，週一公休\n拿鐵 80 元、美式 60 元，今天第二杯半價\n廁所在店內最後面左手邊\nWi-Fi：shop-guest，密碼 12345678",
            voice.shopInfo)
        box.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        box.minLines = 6
        box.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) { voice.shopInfo = box.text.toString(); toast("已儲存") },
        )
    }

    /** 店員打卡：今天、這個月、上個月 */
    private fun showStaffClock(monthOffset: Int = 0) {
        val e = requireEngine() ?: return
        val sc = e.staffClock
        sc.saveIfDirty()
        val cal = java.util.Calendar.getInstance().apply { add(java.util.Calendar.MONTH, -monthOffset) }
        val ym = java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US).format(cal.time)
        val ui = SheetUi(this)
        ui.title("🕘 店員打卡")
        ui.note("登記成「家人」的店員，每天第一次被認出＝上班，最後一次被認出＝下班（臉要被鏡頭認出來；中途離開不會扣掉）。只存在這支手機，留 ${StaffClock.KEEP_DAYS} 天。" +
            "打烊報告會附上當天出勤，月底最後一天附上整個月的總計。")
        ui.toggle("店員打卡", null, { voice.shopClock }) { voice.shopClock = it }
        ui.toggle("店員上班時推播", "例如「小美 08:55 到店」", { voice.shopClockPush }) { voice.shopClockPush = it }
        if (monthOffset == 0) {
            ui.section("今天")
            ui.info(sc.dayText().ifEmpty { "今天還沒有人打卡" })
        }
        ui.section("$ym 總計")
        ui.info(sc.monthText(ym))
        val rows = sc.monthDays(ym).reversed()
        if (rows.isNotEmpty()) ui.info(rows.joinToString("\n") { (d, m) ->
            d.substring(5).replace('-', '/') + "  " + m.entries.joinToString("，") { (n, s) -> "$n ${StaffClock.hm(s.first)}～${StaffClock.hm(s.last)}" }
        }, mono = true)
        ui.buttons(ui.button(if (monthOffset == 0) "看上個月" else "看這個月") { ui.dismiss(); showStaffClock(if (monthOffset == 0) 1 else 0) },
            ui.button("推播這份總計") {
                if (!more.pushEnabled || more.pushTopic.isBlank()) toast("請先打開推播、填好頻道")
                else e.notifier.push("🕘 出勤總計", sc.monthText(ym), "clock") { ok, info -> runOnUiThread { toast(if (ok) "已送出" else "失敗：$info") } }
            })
        ui.show(
            SheetUi.Btn("全部刪除", SheetUi.Kind.DANGER) { confirmDelete("所有出勤紀錄") { sc.clear() } },
            SheetUi.Btn("關閉"),
        )
    }

    /** 寵物入店提醒 */
    private fun showShopPet() {
        var text = voice.shopPetText
        val ui = SheetUi(this)
        ui.title("🐾 寵物入店提醒")
        ui.toggle("寵物入店提醒", "看到狗或貓（登記過的自己家寵物不算）就說一句；同一隻 2 分鐘內不重複", { voice.shopPet }) { voice.shopPet = it }
        val modes = listOf("rule", "welcome")
        ui.choice("提醒規定（推車、籠子）", "歡迎毛小孩", selected = modes.indexOf(voice.shopPetMode).coerceAtLeast(0))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopPetMode = modes[i] } }
        ui.field("自己寫要說的話（中文；空白用預設）", voice.shopPetText, "您好，本店寵物請放在推車或籠子裡，謝謝配合", afterChangeText { text = it })
        ui.note("預設：提醒規定說「您好，本店寵物請放在推車或籠子裡，謝謝配合」；歡迎毛小孩說「哇，可愛的狗狗，歡迎光臨！」。外國客人用英日韓說。")
        ui.toggle("看到寵物時推播給店員", null, { voice.shopPetPush }) { voice.shopPetPush = it }
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) { voice.shopPetText = text.trim(); toast("已儲存") })
    }

    /** 人潮熱區圖：客人在畫面哪裡停留比較久（今天、7 天、30 天） */
    private fun showHeatmap(days: Int) {
        val e = requireEngine() ?: return
        val h = e.heatmap
        h.saveIfDirty()
        val g = h.grid(days)
        val ui = SheetUi(this)
        ui.title("🔥 人潮熱區圖（" + when (days) { 1 -> "今天"; 7 -> "最近 7 天"; else -> "最近 30 天" } + "）")
        ui.image(h.render(g))
        ui.info(h.describe(g))
        ui.note("紅色＝客人待最久的地方，藍色＝很少人。只算客人（認出是店員的不算），用主鏡頭、營業時間內記錄。" +
            "背景是沒有人的時候拍的畫面（不會拍到客人），10 分鐘更新一次；鏡頭移動過，舊的資料位置就不準了，可以清除重來。全部只存在這支手機，留 ${Heatmap.KEEP_DAYS} 天。")
        ui.toggle("記錄人潮熱區", null, { voice.shopHeat }) { voice.shopHeat = it }
        ui.buttons(ui.button("今天") { ui.dismiss(); showHeatmap(1) }, ui.button("7 天") { ui.dismiss(); showHeatmap(7) }, ui.button("30 天") { ui.dismiss(); showHeatmap(30) })
        ui.show(
            SheetUi.Btn("清除", SheetUi.Kind.DANGER) { confirmDelete("人潮熱區圖（和背景畫面）") { h.clear() } },
            SheetUi.Btn("關閉"),
        )
    }

    /** 迎賓看板設定 */
    private fun showSignSettings() {
        var name = voice.signName; var wifi = voice.signWifi; var pass = voice.signWifiPass; var url = voice.signUrl; var urlLabel = voice.signUrlLabel
        val ui = SheetUi(this)
        ui.title("🖥️ 迎賓看板")
        ui.note("整個畫面變成店門口的看板：大字「歡迎光臨」（中英日韓輪流；聽到客人說外語就用他的語言）、店名、輪播的字、Wi-Fi 和 QR Code、時間、叫號。" +
            "鏡頭和辨識在後面照常跑（歡迎光臨、熟客、警報都照舊）。建議用平板，放在門口客人看得到、鏡頭對著門口的地方。左上角「✕」或返回鍵離開。")
        ui.field("店名（大字顯示在最上面）", voice.signName, "小鸚咖啡", afterChangeText { name = it })
        ui.note("輪流顯示的字（每行一句，6 秒換一句；空白就用「定時廣播」的句子）：")
        val box = ui.input("例如：\n今日特價：拿鐵第二杯半價\n加入會員送 50 元折價券", voice.signText)
        box.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        box.minLines = 3
        box.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        ui.field("Wi-Fi 名稱（空白＝不顯示）", voice.signWifi, "shop-guest", afterChangeText { wifi = it })
        ui.field("Wi-Fi 密碼（會顯示在看板上，客人掃 QR Code 直接連線）", voice.signWifiPass, "", afterChangeText { pass = it })
        ui.field("QR Code 網址（菜單、LINE、粉絲專頁…；空白＝不顯示）", voice.signUrl, "https://", afterChangeText { url = it })
        ui.field("QR Code 下面的字", voice.signUrlLabel, "掃描看菜單", afterChangeText { urlLabel = it })
        ui.toggle("沒人時變暗", "1 分鐘沒看到人就把螢幕調暗；有人靠近馬上亮起來", { voice.signDim }) { voice.signDim = it }
        val save = {
            voice.signName = name.trim(); voice.signText = box.text.toString(); voice.signWifi = wifi.trim(); voice.signWifiPass = pass
            voice.signUrl = url; voice.signUrlLabel = urlLabel.trim()
        }
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("儲存") { save(); toast("已儲存") },
            SheetUi.Btn("儲存並打開看板", SheetUi.Kind.PRIMARY) {
                save()
                if (requireEngine() == null) return@Btn
                sign.show()
            },
        )
    }

    /** 畫面上方的叫號看板：「🎫 請 15 號　等候 3 位」 */
    private fun showQueue(called: Int, waiting: Int) {
        val on = voice.shopGreet && voice.shopQueue && (called > 0 || waiting > 0)
        queueIndicator.text = (if (called > 0) "🎫 請 $called 號" else "🎫 排隊叫號") + "　等候 $waiting 位"
        queueIndicator.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** 排隊叫號：叫下一號、再叫一次、歸零 */
    private fun showShopQueue() {
        val e = requireEngine() ?: return
        val q = e.queue
        val ui = SheetUi(this)
        ui.title("🎫 排隊叫號")
        ui.toggle("排隊叫號", "客人說「我要候位」「取號」→ 給號碼、說前面還有幾位；店員說「叫下一號」「再叫一次」→ 叮咚、念「請 15 號客人到櫃台」（念兩次，外國客人加念他的語言）。" +
            "客人問「現在叫到幾號」也會回答。要打開字幕", { voice.shopQueue }) { voice.shopQueue = it; e.queueChanged() }
        ui.note("現在：" + (if (q.called > 0) "叫到 ${q.called} 號，" else "還沒叫號，") + "發到 ${q.last} 號，還有 ${q.waiting} 位在等。每天從 1 號開始。")
        ui.note("叫號要店員說：店員（登記的家人）要在鏡頭前，或聲紋認得出是店員；沒登記任何家人時誰說都可以。也可以把手勢設成「叫下一號」，或按下面的按鈕。")
        ui.show(
            SheetUi.Btn("號碼歸零", SheetUi.Kind.DANGER) { q.reset(); e.queueChanged(); toast("已歸零") },
            SheetUi.Btn("再叫一次") { toast(e.queueAgain()); showShopQueue() },
            SheetUi.Btn("叫下一號", SheetUi.Kind.PRIMARY) { toast(e.queueNext()); showShopQueue() },
        )
    }

    /** 定時廣播：有客人時每隔幾分鐘念一句（每行一句，輪流） */
    private fun showShopAnnounce() {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title("📢 定時廣播")
        ui.toggle("定時廣播", "有客人待了 20 秒以上才念，沒客人不念；打烊後不念", { voice.shopAnnounce }) { voice.shopAnnounce = it }
        ui.note("每隔多久念一句：")
        val opts = intArrayOf(10, 15, 30, 60)
        ui.choice("10 分鐘", "15 分鐘", "30 分鐘", "1 小時", selected = opts.indexOf(voice.shopAnnounceMin).coerceAtLeast(2))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopAnnounceMin = opts[i] } }
        ui.note("要念的話，每行一句，輪流念（英日韓的句子會用那個語言的聲音念）：")
        val box = ui.input("例如：\n今日特價：拿鐵第二杯半價\n加入會員，消費滿 500 送 50 元折價券\nWe have free Wi-Fi. Please ask our staff for the password.",
            voice.shopAnnounceText)
        box.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        box.minLines = 5
        box.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        ui.note("打烊前 10 分鐘提醒在「營業時間」裡設定。")
        ui.show(
            SheetUi.Btn("試聽第一句") {
                box.text.toString().lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.let { e.speaker.say(it, force = true) } ?: toast("還沒有要念的話")
            },
            SheetUi.Btn("取消"),
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) { voice.shopAnnounceText = box.text.toString(); toast("已儲存") },
        )
    }

    /** 營業時間：打烊推播報告、打烊後變保全 */
    private fun showShopHours() {
        val e = requireEngine() ?: return
        var open = voice.shopOpen; var close = voice.shopClose
        val ui = SheetUi(this)
        ui.title("🕘 營業時間")
        ui.toggle("設定營業時間", "營業時間以外不說歡迎光臨、不算來客", { voice.shopHours }) { voice.shopHours = it; voice.shopHoursState = "" }
        ui.field("開店時間（例如 9:00）", open, "09:00", afterChangeText { open = it })
        ui.field("打烊時間（例如 21:00；營業到半夜填 2:00）", close, "21:00", afterChangeText { close = it })
        ui.toggle("打烊時推播今日來客報告", "例如「12/21 來客 58 位（新客 21、回頭客 9），平均停留 12 分鐘；最忙 12～13 點」", { voice.shopReport }) { voice.shopReport = it }
        ui.toggle("📢 打烊前 10 分鐘提醒客人", "有客人時說「各位貴賓您好，本店將在 10 分鐘後打烊」（外國客人再用他的語言說一次）", { voice.shopLastCall }) { voice.shopLastCall = it }
        ui.toggle("打烊後自動變保全", "打烊時打開陌生人警報（推播通知），開店時關掉陌生人警報、恢復接待", { voice.shopGuard }) { voice.shopGuard = it }
        ui.note("推播用「推播到家人手機（ntfy）」的頻道，要先打開。現在：" + if (!voice.shopHours) "沒設定營業時間" else if (e.shopClosed()) "已打烊" else "營業中")
        ui.show(
            SheetUi.Btn("測試報告") { e.notifier.push("📊 今日來客報告（測試）", e.customers.report(System.currentTimeMillis()), "bar_chart") { ok, info -> runOnUiThread { toast(if (ok) "已送出（$info）" else "失敗：$info") } } },
            SheetUi.Btn("關閉"),
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) {
                if (ShopGreeter.parseHm(open) == null || ShopGreeter.parseHm(close) == null) toast("時間看不懂，請寫成 9:00、21:30 這樣")
                else { voice.shopOpen = open.trim(); voice.shopClose = close.trim(); voice.shopHoursState = ""; toast("已儲存") }
            },
        )
    }

    /** 來客統計：今天每小時、新客／回頭客、平均停留、最近 7 天 */
    private fun showShopStats() {
        val e = requireEngine() ?: return
        val c = e.customers
        val d = c.today()
        val ui = SheetUi(this)
        ui.title("📊 來客統計")
        ui.note("商店模式打開時自動統計：畫面上的人變多就算來客（看不到臉的也算，店員不算）；新客／回頭客、停留時間要打開「認得熟客」，" +
            "看得到臉的才算。雙鏡頭兩個鏡頭都會算。只存在這支手機，留 ${Customers.KEEP_DAYS} 天。")
        ui.section("今天")
        ui.note(c.summary())
        val max = d.hours.maxOrNull()?.coerceAtLeast(1) ?: 1
        val rows = d.hours.withIndex().filter { it.value > 0 }
        if (rows.isEmpty()) ui.note("今天還沒有客人。")
        else ui.note(rows.joinToString("\n") { (h, n) -> "%02d 點  %s %d".format(h, "▇".repeat((n * 12 + max - 1) / max), n) })
        ui.section("最近 7 天")
        val days = c.lastDays(7)
        val max7 = days.maxOf { it.second.total }.coerceAtLeast(1)
        ui.note(days.joinToString("\n") { (k, x) ->
            "${k.substring(5).replace('-', '/')}  ${"▇".repeat((x.total * 12 + max7 - 1) / max7)} ${x.total}" +
                if (x.newCount + x.returning > 0) "（新 ${x.newCount}、回頭 ${x.returning}）" else ""
        })
        c.satText(d.good, d.ok, d.bad)?.let { ui.note("今天$it") }
        ui.section("📈 上週報告")
        val week = e.weekText(e.lastWeekStart())
        ui.info(week)
        ui.toggle("每週一推播上週報告", "星期一早上 8 點以後推播到店員手機（用「推播到家人手機」的頻道）", { voice.shopWeekly }) { voice.shopWeekly = it }
        ui.buttons(ui.button("🔥 人潮熱區圖") { ui.dismiss(); showHeatmap(1) }, ui.button("推播上週報告") {
            if (!more.pushEnabled || more.pushTopic.isBlank()) toast("請先打開推播、填好頻道")
            else e.notifier.push("📈 上週營業報告", week, "chart_with_upwards_trend") { ok, info -> runOnUiThread { toast(if (ok) "已送出" else "失敗：$info") } }
        })
        ui.show(
            SheetUi.Btn("清除統計", SheetUi.Kind.DANGER) { confirmDelete("來客統計") { c.clearStats() } },
            SheetUi.Btn("關閉"),
        )
    }

    /** 雙鏡頭開著才顯示小視窗 */
    private fun updateDualUi() {
        val s = service
        val on = s?.dualActive == true
        secondBox.visibility = if (on) View.VISIBLE else View.GONE
        if (s != null) secondOverlay.mirror = !s.useFrontCamera
        if (!on) secondOverlay.setResults(emptyList(), emptyList(), emptyMap(), 1, 1, emptyMap())
    }

    private fun showFaceList() {
        val e = requireEngine() ?: return
        val names = e.faceDb.names()
        val ui = SheetUi(this)
        ui.title("人臉名單（${names.size} 人）")
        if (names.isEmpty()) ui.note("尚未登記任何人。")
        else {
            ui.note("點名字可以刪除。")
            for (n in names) ui.item(n) { confirmDelete("「$n」的臉部特徵、聲紋和助理對他的記憶") { e.faceDb.remove(n); e.personMemory.clear(n); e.voicePrint.clear(n) } }
        }
        val btns = mutableListOf<SheetUi.Btn>()
        if (names.isNotEmpty()) btns += SheetUi.Btn("全部刪除", SheetUi.Kind.DANGER) {
            confirmDelete("所有人的臉部特徵") { e.faceDb.clear() }
        }
        btns += SheetUi.Btn("關閉")
        btns += SheetUi.Btn("新增", SheetUi.Kind.PRIMARY) { showFaceEnrollDialog() }
        ui.show(*btns.toTypedArray())
    }

    private fun showPetList() {
        val e = requireEngine() ?: return
        val keys = e.petDb.names()
        val ui = SheetUi(this)
        ui.title("寵物名單（${keys.size} 隻）")
        if (keys.isEmpty()) ui.note("尚未登記任何寵物。")
        else {
            ui.note("點名字可以刪除。")
            for (k in keys) {
                ui.item(PetPipeline.petName(k), Labels.NAMES[PetPipeline.species(k) ?: 0]) {
                    confirmDelete("「${PetPipeline.petName(k)}」") { e.petDb.remove(k) }
                }
            }
        }
        val btns = mutableListOf<SheetUi.Btn>()
        if (keys.isNotEmpty()) btns += SheetUi.Btn("全部刪除", SheetUi.Kind.DANGER) {
            confirmDelete("所有寵物") { e.petDb.clear() }
        }
        btns += SheetUi.Btn("關閉")
        btns += SheetUi.Btn("新增", SheetUi.Kind.PRIMARY) { showPetEnrollDialog() }
        ui.show(*btns.toTypedArray())
    }

    private fun confirmDelete(what: String, action: () -> Unit) {
        val ui = SheetUi(this)
        ui.title("刪除$what？")
        ui.note("刪除後無法復原。")
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("刪除", SheetUi.Kind.DANGER) { action(); toast("已刪除") },
        )
    }

    private fun showFaceEnrollDialog() {
        val ui = SheetUi(this)
        ui.title("登記人臉")
        ui.note("讓要登記的人正對鏡頭，畫面中只能有他一張臉。可用「翻轉鏡頭」自己登記。")
        val nameInput = ui.input("名字")
        val consent = ui.check("此人已同意登記臉部特徵", false)
        ui.note("只存特徵數字、不存照片；加密存在這支手機；可隨時刪除。")
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("開始登記", SheetUi.Kind.PRIMARY, keepOpen = true) {
                val name = nameInput.text.toString().trim()
                when {
                    name.isEmpty() -> toast("請輸入名字")
                    !consent.isChecked -> toast("需要本人同意才能登記")
                    else -> {
                        ui.dismiss()
                        engine?.pendingFaceEnroll = name
                        showEnrollStatus("登記「$name」：準備中…", false)
                    }
                }
            },
        )
    }

    private fun showPetEnrollDialog() {
        val ui = SheetUi(this)
        ui.title("登記寵物")
        ui.note("讓寵物出現在畫面中（只能有一隻同種的），慢慢從不同角度拍，會自動收集 8 張。")
        val nameInput = ui.input("寵物名字")
        val (_, dog) = ui.choice("貓", "狗")
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("開始登記", SheetUi.Kind.PRIMARY, keepOpen = true) {
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) toast("請輸入名字")
                else {
                    ui.dismiss()
                    val cls = if (dog.isChecked) Labels.DOG else Labels.CAT
                    engine?.pendingPetEnroll = cls to name
                    showEnrollStatus("登記${Labels.NAMES[cls]}「$name」：準備中…", false)
                }
            },
        )
    }

    // ---- 更新 ----

    private fun checkUpdateNow() {
        Toast.makeText(this, "檢查更新中…", Toast.LENGTH_SHORT).show()
        updater.check { r, err ->
            refreshUpdateBanner()
            when {
                err != null -> Toast.makeText(this, "檢查更新失敗：$err", Toast.LENGTH_LONG).show()
                r == null -> Toast.makeText(this, "已經是最新版", Toast.LENGTH_SHORT).show()
                else -> showUpdate(r)
            }
        }
    }

    /** 正在下載更新（下載中不顯示上方的「點這裡更新」橫幅） */
    private var downloadingUpdate = false
    /** 已經下載好、交給系統安裝的版本：這次開著 App 期間不再顯示橫幅（取消安裝的話，設定 → 版本與更新 可以再更新；下次開 App 也會再提示） */
    private var downloadedVersion = -1L

    /** 上方的「有新版本」橫幅：按「略過這版」、已經更新或正在下載就不顯示 */
    private fun refreshUpdateBanner() {
        val r = updater.known
        if (r == null || r.versionCode == updater.skipped || !updater.autoCheck || downloadingUpdate ||
            r.versionCode == downloadedVersion) {
            updateBanner.visibility = View.GONE
        } else {
            updateBanner.text = "⬆ 有新版本 ${r.title.ifBlank { "v${r.versionCode}" }}　點這裡更新"
            updateBanner.visibility = View.VISIBLE
        }
    }

    private fun showUpdate(r: Updater.Release) {
        if (isFinishing) return
        val ui = SheetUi(this)
        ui.title("有新版本：${r.title}")
        ui.info(r.notes.ifBlank { "（沒有更新說明）" })
        ui.note("大小 %.0f MB。設定和名單會保留。".format(r.size / 1e6))
        ui.show(
            SheetUi.Btn("略過這版") { updater.skipped = r.versionCode; refreshUpdateBanner() },
            SheetUi.Btn("稍後"),
            SheetUi.Btn("更新", SheetUi.Kind.PRIMARY) { startUpdate(r) },
        )
    }

    private fun startUpdate(r: Updater.Release) {
        if (updater.canInstall()) { downloadUpdate(r); return }
        val ui = SheetUi(this)
        ui.title("需要允許安裝")
        ui.info("第一次更新時，Android 需要你允許 VisionApp 安裝 App。")
        ui.note("按「前往設定」→ 打開「允許來自這個來源的應用程式」→ 返回，就會開始下載。")
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("前往設定", SheetUi.Kind.PRIMARY) {
                pendingUpdate = r
                startActivity(updater.openInstallPermissionSettings())
            },
        )
    }

    private fun downloadUpdate(r: Updater.Release) {
        val ui = SheetUi(this)
        ui.title("下載 ${r.title}…")
        val bar = ui.progress()
        val pct = TextView(this).apply { setTextColor(SheetUi.DIM); text = "0%" }
        ui.body.addView(pct)
        ui.show(cancelable = false)
        downloadingUpdate = true
        refreshUpdateBanner()
        updater.download(r, progress = { bar.progress = it; pct.text = "$it%" }) { file, err ->
            ui.dismiss()
            downloadingUpdate = false
            if (file != null) downloadedVersion = r.versionCode   // 下載好了：橫幅不要再出現
            refreshUpdateBanner()
            if (file == null) toast("下載失敗：$err", long = true)
            else startActivity(updater.installIntent(file))
        }
    }

    // ---- 自訂物品 ----

    private fun showCustomItems() {
        val names = CustomVocab.names
        if (names.isEmpty()) { toast("這個版本沒有自訂物品模型", long = true); return }
        val checked = BooleanArray(names.size)
        CustomVocab.selected(this).forEach { checked[it] = true }
        val ui = SheetUi(this)
        ui.title("自訂物品")
        val count = TextView(this).apply { setTextColor(SheetUi.DIM) }
        val updateCount = { count.text = "已選 ${checked.count { it }} / 最多 ${CustomVocab.MAX_SELECTED} 種" }
        updateCount()
        ui.body.addView(count)
        names.indices.forEach { i ->
            ui.check("${names[i]}（${CustomVocab.prompts[i]}）", checked[i]) { cb, on ->
                if (on && !checked[i] && checked.count { it } >= CustomVocab.MAX_SELECTED) {
                    cb.isChecked = false
                    toast("最多 ${CustomVocab.MAX_SELECTED} 種")
                } else {
                    checked[i] = on
                    updateCount()
                }
            }
        }
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) {
                CustomVocab.setSelected(this, names.indices.filter { checked[it] })
                engine?.customItemsChanged = true
                val n = checked.count { it }
                toast(if (p7.customItems) "已儲存，偵測 $n 種" else "已儲存（自訂物品偵測目前關閉，可在設定打開）", long = true)
            },
        )
    }

    // ---- 找東西 ----

    private fun showFind() {
        val e = requireEngine() ?: return
        val seen = e.memory.all()
        val now = System.currentTimeMillis()
        val ui = SheetUi(this)
        ui.title("找東西")
        ui.section("最後看到的位置")
        if (seen.isEmpty()) ui.note("還沒有紀錄。")
        for (s in seen) {
            val ago = DateUtils.getRelativeTimeSpanString(s.time, now, DateUtils.MINUTE_IN_MILLIS)
            val where = if (s.location.isNotEmpty()) " · ${s.location}" else ""
            ui.item(Labels.name(s.cls), "$ago$where") { showSighting(s) }
        }
        val btns = mutableListOf<SheetUi.Btn>()
        if (seen.isNotEmpty()) btns += SheetUi.Btn("清除紀錄", SheetUi.Kind.DANGER) {
            confirmDelete("所有找東西的紀錄") { e.memory.clear() }
        }
        btns += SheetUi.Btn("關閉")
        btns += SheetUi.Btn("開始找…", SheetUi.Kind.PRIMARY) { chooseSearch() }
        ui.show(*btns.toTypedArray())
    }

    private fun showSighting(s: ObjectMemory.Sighting) {
        val ago = DateUtils.getRelativeTimeSpanString(s.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        val ui = SheetUi(this)
        ui.title("${Labels.name(s.cls)}：$ago" + if (s.location.isNotEmpty()) "，在${s.location}" else "")
        ui.image(if (s.thumb.exists()) BitmapFactory.decodeFile(s.thumb.path) else null)
        ui.show(
            SheetUi.Btn("返回") { showFind() },
            SheetUi.Btn("開始找", SheetUi.Kind.PRIMARY) { startSearch(s.cls) },
        )
    }

    private fun chooseSearch() {
        // 自訂物品（目前有在偵測的）排在前面
        val custom = if (p7.customItems) CustomVocab.selected(this).map { CustomVocab.BASE + it } else emptyList()
        val ui = SheetUi(this)
        ui.title("要找什麼？")
        ui.note("看到時會發出提示。")
        for (cls in custom + ObjectMemory.FINDABLE) ui.item(Labels.name(cls)) { startSearch(cls) }
        ui.show(SheetUi.Btn("取消"))
    }

    private fun startSearch(cls: Int) {
        engine?.searchCls = cls
        updateSearchStatus()
    }

    // ---- 設定 ----

    private fun showSettings() {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title("設定")

        ui.section("功能開關（跑不動可以關掉）")
        ui.toggle("自訂物品（鑰匙、眼鏡…）",
            "在「名單 → 自訂物品」選要偵測的東西（目前 ${CustomVocab.selected(this).size} 種）。比主模型慢約 3 倍，每 4 幀才跑一次",
            { p7.customItems }) { p7.customItems = it; e.customItemsChanged = true }
        ui.toggle("手勢控制", "比手勢拍照、錄影、縮放、唸時間…", { p7.gestures }) { p7.gestures = it }
        ui.note("自訂物品準確度看東西而定：眼鏡、帽子、枕頭、平板比較準；手錶、筆、耳機、襪子這類小東西常常認不出來。")

        ui.section("硬體與速度")
        ui.info("目前：" + (e.currentBackend?.label ?: "載入中"))
        ui.info(e.selector.lastResults ?: "尚未測速", mono = true)
        ui.buttons(
            ui.button("切換硬體") {
                val list = e.selector.usable()
                if (list.isNotEmpty()) {
                    val cur = e.requestBackend ?: e.currentBackend
                    val next = list[(list.indexOf(cur) + 1) % list.size]
                    e.requestBackend = next
                    Toast.makeText(this, "切換到 ${next.label}", Toast.LENGTH_SHORT).show()
                }
            },
            ui.button("重新測速", SheetUi.Kind.PRIMARY) {
                e.requestBenchmark = true
                Toast.makeText(this, "開始測速…", Toast.LENGTH_SHORT).show()
            },
        )
        ui.toggle("省電模式", "每秒最多 15 幀", { settings.powerSave }) { settings.powerSave = it }
        ui.toggle("閒置降速", "5 秒沒看到東西就降到每秒 5 幀", { settings.idleSlowdown }) { settings.idleSlowdown = it }
        ui.toggle("顯示速度統計", null, { settings.showStats }) {
            settings.showStats = it
            stats.visibility = if (it) View.VISIBLE else View.GONE
        }
        ui.note("手機過熱時會自動降速，不需設定。")

        ui.section("警報")
        ui.toggle("陌生人出現時警報", null, { settings.strangerAlert }) { settings.strangerAlert = it }
        ui.toggle("偵測到刀、剪刀時警報", null, { settings.dangerAlert }) { settings.dangerAlert = it }
        ui.toggle("震動", null, { settings.vibrate }) { settings.vibrate = it }
        ui.toggle("聲音", null, { settings.sound }) { settings.sound = it }
        ui.toggle("陌生人出現時拍照存證", "存在這支手機的相簿 Pictures/VisionApp，不會上傳",
            { settings.strangerPhoto }) { settings.strangerPhoto = it }

        ui.section("📺 遠端觀看")
        ui.toggle("分享畫面給遠端手機",
            "另一台手機用瀏覽器打開連結（或輸入配對碼）就能即時看；雙鏡頭開著時前後兩個畫面都看得到。點對點加密、不錄影。有人在看時上方會顯示「👁️ 遠端觀看中」。" +
                "📞 對講：看的人按住「說話」，聲音從這支手機的喇叭播出來（畫面上顯示「🎙️ 遠端說話中」）",
            { more.shareOn }) { more.shareOn = it; e.syncRemoteShare() }
        ui.toggle("　🎤 也送這支手機的聲音（店裡的聲音）",
            "打開後看的人也聽得到店裡的聲音，可以和客人對話。⚠️ 會傳送店裡的談話，請在店裡告知。有人在看時，部分手機的說話字幕會暫停。改了之後，看的人要重新連線才生效",
            { more.shareAudio }) { on ->
            if (on && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                onMicResult = { ok -> more.shareAudio = ok; if (!ok) toast("需要麥克風權限才能傳送店裡的聲音", long = true) }
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            } else more.shareAudio = on
        }
        ui.note("配對碼：${more.shareCode}（等於密碼，只給信任的人）。連線資訊經過下面「推播到家人手機」的 ntfy 伺服器（加密，看不到畫面）。" +
            "兩邊都用行動網路時可能連不上，其中一邊連 Wi-Fi 比較穩；看的時候每小時約用 0.3～1 GB 流量。App 要開著（或打開背景監看）。")
        ui.buttons(ui.button("分享觀看連結") {
            startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, "VisionApp 遠端觀看：" + RemoteShare.viewUrl(more.shareCode))
            }, "分享觀看連結"))
        }, ui.button("換配對碼") {
            ui.dismiss()
            val c = SheetUi(this)
            c.title("換一組配對碼？")
            c.note("舊的連結和配對碼就不能看了，正在看的人也會斷線。")
            c.show(SheetUi.Btn("取消"), SheetUi.Btn("換", SheetUi.Kind.PRIMARY) { more.shareCode = RemoteShare.newCode(); e.syncRemoteShare(); toast("已換成：${more.shareCode}") })
        })

        ui.section("推播到家人手機（ntfy）")
        ui.toggle("開啟推播（只傳文字，不傳照片）", null, { more.pushEnabled }) { more.pushEnabled = it }
        ui.note("家人在手機安裝「ntfy」App，訂閱下面的頻道名稱即可。頻道名稱等於密碼，請勿外流。" +
            "使用公開伺服器 ntfy.sh 時，訊息會經過它的伺服器；也可以填自己架設的伺服器。")
        ui.field("伺服器", more.pushServer, watcher = afterChangeText { more.pushServer = it })
        ui.field("頻道名稱", more.pushTopic, watcher = afterChangeText { more.pushTopic = it })
        ui.buttons(ui.button("傳送測試通知") {
            e.notifier.push("VisionApp 測試", "這是測試通知，收到代表設定成功。") { ok, info ->
                runOnUiThread {
                    Toast.makeText(this, if (ok) "已送出（$info）" else "失敗：$info", Toast.LENGTH_LONG).show()
                }
            }
        })

        ui.section("語音播報")
        ui.toggle("語音播報", null, { voice.enabled }) { voice.enabled = it }
        ui.toggle("家人出現時打招呼", "同一人 10 分鐘一次", { voice.greetFamily }) { voice.greetFamily = it }
        ui.toggle("🛎️ 商店模式：客人來說「歡迎光臨」、離開說「謝謝光臨」",
            "畫面上的人變多（維持 1 秒）說歡迎光臨，變少（維持 3 秒）說謝謝光臨；臉被認出是登記家人（店員）的不算客人。" +
                "語音播報關著也會說。鏡頭對著門口效果最好；會依時間說早安、午安、晚安", { voice.shopGreet }) { voice.shopGreet = it; engine?.shop?.reset(); engine?.queueChanged() }
        ui.toggle("　分辨先生／小姐（「先生您好」「小姐您好」）",
            "用畫面在手機上判斷，不上傳；不確定時只說「您好」。看錯難免，介意可以關掉", { voice.shopGender }) { voice.shopGender = it }
        ui.toggle("　主動關心客人", "客人待了 1 分鐘問「請問需要幫忙嗎」（每位客人一次）", { voice.shopCare }) { voice.shopCare = it }
        ui.toggle("　認得熟客（記住客人的臉）",
            "再來的客人說「歡迎再次光臨」，取了名字會叫名字。只存臉部特徵、不存照片，只在這支手機，${Customers.KEEP_DAYS} 天沒來自動刪掉；建議在店裡貼告示",
            { voice.shopRegulars }) { voice.shopRegulars = it }
        ui.toggle("　⭐ 熟客來店推播給店員",
            "用下面「推播到家人手機（ntfy）」的頻道（要先打開推播、填好頻道）；店員手機裝 ntfy 訂閱同一個頻道。每位熟客每次來店通知一次",
            { voice.shopNotify }) { voice.shopNotify = it }
        ui.note("　來幾次以上算熟客要通知（取了名字的一律通知）：")
        val visitOpts = intArrayOf(2, 3, 5, 10)
        ui.choice("2 次", "3 次", "5 次", "10 次", selected = visitOpts.indexOf(voice.shopNotifyVisits).coerceAtLeast(0))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopNotifyVisits = visitOpts[i] } }
        ui.toggle("　推播寫客人名字", "關掉只寫「客人 #12」：名字不經過推播伺服器（公開的 ntfy.sh）", { voice.shopNotifyName }) { voice.shopNotifyName = it }
        ui.toggle("　🔔 熟客來店時門口「叮咚」", "這支手機發出門鈴聲提醒附近的店員（不說是誰）", { voice.shopChime }) { voice.shopChime = it }
        ui.buttons(ui.button("試聽叮咚") { Chime.play() }, ui.button("測試熟客推播") {
            if (!more.pushEnabled || more.pushTopic.isBlank()) toast("請先在下面「推播到家人手機」打開推播、填好頻道")
            else e.notifier.push("⭐ 熟客到店", "王先生 到店（第 5 次來，上次 12/3，平均待 15 分鐘）（測試）", "star") { ok, info ->
                runOnUiThread { toast(if (ok) "已送出（$info）" else "失敗：$info") }
            }
        })
        ui.buttons(ui.button("🛎️ 熟客名單") { ui.dismiss(); showRegulars() }, ui.button("📊 來客統計") { ui.dismiss(); showShopStats() })
        ui.toggle("　🙋 客人可以叫店員",
            "客人說「找店員」「結帳」「有人在嗎」→ 門口叮咚＋推播給店員。要打開字幕；開了 AI 回覆由 AI 判斷，沒開就聽這些詞",
            { voice.shopCallStaff }) { voice.shopCallStaff = it }
        ui.toggle("　🌏 外語接待（英語、日語、韓語）",
            "聽到客人說英語、日語、韓語，就用同樣的語言說謝謝光臨、主動關心、叫店員；AI 助理也用那個語言回答；熟客下次來直接用他的語言歡迎。要打開字幕。" +
                "外語用 Gemini 雲端聲音最自然；沒開就用手機內建的那個語言的聲音（手機要有安裝）",
            { voice.shopForeign }) { voice.shopForeign = it }
        ui.toggle("　歡迎時加說英文「Welcome!」", "中文歡迎之後再說一句英文（外國客人多的店）", { voice.shopWelcomeEn }) { voice.shopWelcomeEn = it }
        ui.toggle("　🧳 客人忘了東西提醒",
            "客人都離開時，畫面上多了客人來之前沒有的手機、包包、雨傘、筆電…（錢包、鑰匙、眼鏡要在「自訂物品」選了才認得）→ 說「您的手機好像忘了拿喔」、叮咚、推播給店員。" +
                "店裡本來就放著的東西不算；鏡頭要看得到桌面、櫃台",
            { voice.shopLeftBehind }) { voice.shopLeftBehind = it }
        ui.toggle("　🙋 櫃台沒人提醒",
            "有客人、但一段時間沒看到店員（要把店員登記成「家人」，臉要被認出來）→ 跟客人說「請稍等，店員馬上就來」、叮咚、推播給店員。沒登記任何家人時不提醒",
            { voice.shopNoStaff }) { voice.shopNoStaff = it }
        ui.note("　客人等多久沒看到店員就提醒：")
        val waitOpts = intArrayOf(30, 60, 120, 300)
        ui.choice("30 秒", "1 分鐘", "2 分鐘", "5 分鐘", selected = waitOpts.indexOf(voice.shopNoStaffSec).coerceAtLeast(1))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopNoStaffSec = waitOpts[i] } }
        ui.buttons(ui.button("🏪 店家資料（客人問答）") { ui.dismiss(); showShopInfo() }, ui.button("🕘 營業時間") { ui.dismiss(); showShopHours() })
        ui.buttons(ui.button("📢 定時廣播") { ui.dismiss(); showShopAnnounce() }, ui.button("🎫 排隊叫號") { ui.dismiss(); showShopQueue() })
        ui.buttons(ui.button("🖥️ 迎賓看板") { ui.dismiss(); showSignSettings() }, ui.button("🔥 人潮熱區圖") { ui.dismiss(); showHeatmap(1) })
        ui.buttons(ui.button("🕘 店員打卡") { ui.dismiss(); showStaffClock() }, ui.button("🐾 寵物入店提醒") { ui.dismiss(); showShopPet() })
        ui.buttons(ui.button("😊 滿意度調查") { ui.dismiss(); showShopSurvey() }, ui.button("🎂 生日・🎁 集點") { ui.dismiss(); showShopStamp() })
        ui.buttons(ui.button("📅 訂位接待") { ui.dismiss(); showShopReserve() }, ui.button("🎊 節日問候") { ui.dismiss(); showShopHoliday() })
        ui.buttons(ui.button("🚫 櫃台禁區") { ui.dismiss(); showShopZone() }, ui.button("⭐ 邀請留評論") { ui.dismiss(); showShopReview() })
        ui.note("　🈵 客滿提醒：畫面上的客人超過幾位，新來的客人就說「不好意思，目前客滿」（開了排隊叫號會請他取號），並推播給店員（10 分鐘一次）。只算鏡頭看得到的人（位）：")
        val capOpts = intArrayOf(0, 5, 10, 20, 30)
        ui.choice("不限", "5", "10", "20", "30", selected = capOpts.indexOf(voice.shopCapacity).coerceAtLeast(0))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopCapacity = capOpts[i] } }
        ui.toggle("　👀 徘徊提醒",
            "同一個地方一直有人（不是店員）超過設定的時間 → 推播給店員；營業中會親切地說「您好，需要幫忙嗎？歡迎進來看看」。" +
                "適合鏡頭對著門口、騎樓、櫃台外；店裡有座位、客人會坐很久的不適合（會一直提醒）",
            { voice.shopLoiter }) { voice.shopLoiter = it }
        ui.note("　待多久算徘徊：")
        val loiterOpts = intArrayOf(2, 5, 10, 20)
        ui.choice("2 分鐘", "5 分鐘", "10 分鐘", "20 分鐘", selected = loiterOpts.indexOf(voice.shopLoiterMin).coerceAtLeast(1))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.shopLoiterMin = loiterOpts[i] } }
        ui.toggle("　徘徊時開口招呼", "營業中說「您好，需要幫忙嗎？歡迎進來看看」（打烊後只推播）", { voice.shopLoiterSay }) { voice.shopLoiterSay = it }
        ui.toggle("登記的寵物出現時唸名字", null, { voice.greetPets }) { voice.greetPets = it }
        ui.toggle("警報、找到東西時唸出來", null, { voice.alerts }) { voice.alerts = it }
        ui.toggle("☁️ Gemini 雲端聲音（比較自然）",
            "用 Google Gemini 念，語氣像真人；英日韓也能念。要網路，第一次念一句約 1～2 秒（常說的句子會存在手機，第二次馬上念）。" +
                "⚠️ 念的文字（包括家人、熟客的名字）會送到 Google。連不上或額度用完時自動改用手機上的聲音；警報一律用手機上的聲音",
            { voice.cloudVoice }) { voice.cloudVoice = it; e.speaker.cloud.resetError() }
        ui.note("　雲端聲音：")
        val cloudNames = CloudVoice.VOICES.keys.toList()
        ui.choice(*CloudVoice.VOICES.values.toTypedArray(), selected = cloudNames.indexOf(voice.cloudVoiceName).coerceAtLeast(0))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) voice.cloudVoiceName = cloudNames[i] } }
        e.speaker.cloud.lastError?.let { ui.note("　上次雲端聲音失敗：$it（10 分鐘內先用手機上的聲音）") }
        ui.buttons(ui.button("試聽雲端聲音") {
            if (!voice.cloudVoice) toast("請先打開 Gemini 雲端聲音")
            else { e.speaker.cloud.resetError(); e.speaker.say("${ShopGreeter.timeWord()}，歡迎光臨，今天想找點什麼呢？", force = true) }
        })
        ui.note("語音引擎：" + e.speaker.status)
        ui.buttons(
            ui.button("選擇聲音") { ui.dismiss(); showVoicePicker(e.speaker, voice) },
            ui.button("試聽") {
                if (!voice.enabled) Toast.makeText(this, "請先打開語音播報", Toast.LENGTH_SHORT).show()
                else e.speaker.say("你好，我是 VisionApp", urgent = true)
            },
        )

        ui.section("手勢控制")
        ui.toggle("只接受登記的家人比手勢", "建議打開，避免陌生人用手勢暫停警報",
            { p7.gestureFamilyOnly }) { p7.gestureFamilyOnly = it }
        ui.toggle("🤏 捏合連續縮放", "拇指和食指張開、其他三指收起，比住半秒後張開＝放大、靠近＝縮小",
            { p7.gesturePinchZoom }) { p7.gesturePinchZoom = it }
        ui.toggle("左右手對調", "左右手認反時、或手在鏡頭後面比手勢時打開",
            { p7.gestureSwapHands }) { p7.gestureSwapHands = it }
        ui.toggle("把手勢用廣播送給機器人程式",
            "com.example.vision.GESTURE（gesture、hand＝left/right、person）。其他 App 也收得到，所以預設關閉",
            { p7.gestureBroadcast }) { p7.gestureBroadcast = it }
        ui.buttons(ui.button("設定手勢動作") { showGestureMap() })
        ui.note("靜態手勢要比住約半秒、手不要動；揮手要整隻手快速揮過畫面約三分之一。" +
            "1、2、5 根手指就是 ☝️、✌️、✋。螢幕上也可以兩指捏合縮放、點兩下回到 1×。")

        ui.section("居家機器人")
        ui.toggle("跌倒／躺在地上偵測", "有人時才跑姿勢模型；跌倒、或躺在地上（不是床或沙發）不動太久就警報",
            { robot.fall }) { robot.fall = it }
        ui.note("躺著不動多久要警報：")
        val lyingOpts = intArrayOf(30, 60, 120, 300)
        ui.choice("30 秒", "1 分", "2 分", "5 分", selected = lyingOpts.indexOf(robot.lyingSeconds).coerceAtLeast(0))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) robot.lyingSeconds = lyingOpts[i] } }
        ui.toggle("場景辨識", "約每秒一次：認房間、火焰／濃煙、地上有水、居家檢查點（下載不用，已內建）",
            { robot.scene }) { robot.scene = it; if (!it) robotStatus.visibility = View.GONE }
        ui.toggle("火焰／濃煙警報", "輔助用，不能取代煙霧偵測器", { robot.fireAlert }) { robot.fireAlert = it }
        ui.toggle("地上有水提醒", null, { robot.waterAlert }) { robot.waterAlert = it }
        ui.toggle("地上障礙物", "畫面下方、前方的襪子、電線、玩具、寵物大便…（和自訂物品輪流偵測，會比較慢）",
            { robot.obstacles }) { robot.obstacles = it; e.customItemsChanged = true }
        ui.toggle("估距離", "框上顯示幾公尺（單鏡頭推估，誤差約 1～2 成；超廣角更不準）", { robot.depth }) { robot.depth = it }
        ui.toggle("廣播給機器人程式", "com.example.vision.ROBOT（type＝room／obstacles／fall／alert，json）。其他 App 也收得到，所以預設關閉",
            { robot.broadcast }) { robot.broadcast = it }
        ui.buttons(
            ui.button("房間") { ui.dismiss(); showRooms() },
            ui.button("居家檢查") { ui.dismiss(); showHomeCheck() },
        )
        e.sceneError?.let { ui.note("⚠️ 場景辨識：$it") }
        e.depthError?.let { ui.note("⚠️ 估距離：$it") }
        e.fallErrorText?.let { ui.note("⚠️ 姿勢模型：$it") }

        ui.section("位置")
        ui.note("找東西和警報會附上這個位置（例如這支手機放在客廳）。打開場景辨識時，認得出房間就用房間。機器人也可以用廣播自動設定。")
        ui.field("目前位置", more.location, "例如：客廳", afterChangeText { more.location = it })

        ui.section("聲音辨識")
        val sound = SoundSettings(this)
        lateinit var soundSwitch: androidx.appcompat.widget.SwitchCompat
        soundSwitch = ui.toggle("聽聲音（麥克風）", "辨識狗叫、貓叫、玻璃破碎、煙霧警報、嬰兒哭、敲門、門鈴等 40 多種聲音",
            { sound.enabled }) { on -> setSound(on) { ok -> if (!ok) soundSwitch.isChecked = false } }
        ui.note("聲音只在這支手機的記憶體裡即時分析：不錄音、不存檔、不上傳；沒打開下面的「說話字幕」時不辨識說話內容（只知道「有人說話」）。")
        ui.toggle("畫面上顯示聽到的聲音", null, { sound.showLabel }) { sound.showLabel = it }
        lateinit var captionSwitch: androidx.appcompat.widget.SwitchCompat
        var parrotSwitchRef: androidx.appcompat.widget.SwitchCompat? = null
        captionSwitch = ui.toggle("說話字幕（語音轉文字）",
            "把說話的內容即時顯示在畫面上（中文、英文、粵語、日文、韓文）" +
                if (Captioner.modelReady(this)) "" else "；第一次要下載約 ${Captioner.DOWNLOAD_MB} MB",
            { sound.captions && Captioner.modelReady(this) }) { on ->
            if (!on) { sound.captions = false; engine?.attachCaptions(); parrotSwitchRef?.isChecked = false; return@toggle }
            enableCaptions { ok -> if (!ok) captionSwitch.isChecked = false }
        }
        lateinit var parrotSwitch: androidx.appcompat.widget.SwitchCompat
        parrotSwitch = ui.toggle("🦜 鸚鵡模式（念出聽到的話）",
            "每說完一句，就用語音念一遍字幕的內容。要用字幕；手機自己在念的時候不聽，不會一直重複自己",
            { sound.parrot && sound.captions && Captioner.modelReady(this) }) { on ->
            if (!on) { sound.parrot = false; return@toggle }
            if (sound.captions && Captioner.modelReady(this) && sound.enabled) { sound.parrot = true; return@toggle }
            enableCaptions { ok ->
                if (ok) { sound.parrot = true; captionSwitch.isChecked = true } else parrotSwitch.isChecked = false
            }
        }
        parrotSwitchRef = parrotSwitch
        ui.toggle("🤖 鸚鵡改成 AI 回覆（免費 AI）",
            "不再照念，而是讓 AI 判斷要不要回、回什麼：有人在跟它說話才回，家人聊天、電視聲音就不出聲；也聽得懂指令（放大、拍照、開始錄影…）。要連網",
            { sound.parrotAi }) { on ->
            sound.parrotAi = on
            engine?.responder?.reset()
            if (on && !sound.parrot) toast("也要打開上面的「鸚鵡模式」")
        }
        // 開關正下方：目前的雲端 AI、模型和最後一次的狀態
        engine?.responder?.let { r ->
            ui.note("☁ 目前雲端 AI：${r.current()}\n狀態：${r.status ?: "還沒用過"}" +
                (r.lastMs.takeIf { it > 0 }?.let { "（${it} ms）" } ?: ""))
            ui.field("助理的名字（叫它的名字就是在跟它說話）", sound.aiName, "小鸚", afterChangeText {
                if (it.trim() != sound.aiName) { sound.aiName = it; r.reset() }
            })
            ui.buttons(ui.button("切換到下一個雲端 AI") {
                toast("測試下一個雲端 AI…")
                r.switchNext { msg -> runOnUiThread { toast(msg, long = true) } }
            }, ui.button("🧠 助理的記憶（${engine?.personMemory?.count() ?: 0}）") {
                ui.dismiss(); showPersonMemory()
            })
        }
        ui.note("使用內建的免費雲端 AI（Groq 優先，Google Gemini 備用），不用設定：Groq 失敗就自動換 Gemini，都失敗就重複聽到的話。" +
            "大家共用免費額度，用完會暫停到隔天。⚠️ 字幕聽到的「文字」（不是聲音）、時間和目前位置會送到 Google 或 Groq；" +
            "不送畫面或人臉；鏡頭前或聽聲音認出的家人，會送他的名字和助理對他的記憶（別人的不送）。Gemini 免費版的內容 Google 可能拿去改進產品，不要對它說私密的事。對話只在記憶體，安靜 5 分鐘就忘掉。")
        ui.note("字幕也是在這支手機上辨識，聲音不上傳；文字只顯示在畫面上，不存檔、不寫進錄影記錄、不推播。" +
            "要先打開「聽聲音」。請尊重別人的談話隱私：未經同意監聽他人的對話可能違法。")
        engine?.captionError?.let { ui.note("⚠️ 字幕：$it") }
        ui.toggle("🎙️ 聽聲音認出是誰在說話（聲紋）",
            "家人單獨在鏡頭前、被認出時說的話會學他的聲音；學幾句之後，不在鏡頭前也認得出是爸爸還是媽媽說的（字幕會寫「爸爸：…」）。" +
                "全部在手機上，聲音和聲紋都不上傳；第一次用會下載約 ${VoicePrint.DOWNLOAD_MB} MB",
            { sound.voicePrint }) { on ->
            sound.voicePrint = on
            if (on) engine?.voicePrint?.ensureModel()
        }
        engine?.voicePrint?.let { vp ->
            vp.error?.let { ui.note("⚠️ $it") }
            ui.buttons(ui.button("家人的聲紋（${vp.people().size} 人）") { ui.dismiss(); showVoicePrints() })
        }
        if (Captioner.modelReady(this)) ui.buttons(ui.button("刪除字幕模型（釋放 ${Captioner.DOWNLOAD_MB} MB）") {
            ui.dismiss()
            sound.captions = false
            engine?.attachCaptions()
            Captioner.deleteModel(this)
            toast("已刪除字幕模型")
        })
        ui.toggle("寵物叫時唸名字", "聽到狗叫或貓叫、畫面上也看到登記的寵物時唸「○○在叫」", { sound.petVoice }) { sound.petVoice = it }
        ui.buttons(
            ui.button("最近聽到的") { ui.dismiss(); showRecentSounds() },
            ui.button("選擇警報聲音") { ui.dismiss(); showSoundAlerts() },
        )
        engine?.soundError?.let { ui.note("⚠️ $it") }

        ui.section("雙鏡頭")
        val dualOk = service?.dualSupported()
        ui.toggle("📷📷 同時開前後鏡頭（兩個都辨識）",
            when (dualOk) {
                false -> "這支手機不支援同時開兩個鏡頭（要手機硬體支援，例如 Pixel 7 以後、部分三星旗艦機）"
                else -> "主畫面是一個鏡頭，右上角小視窗是另一個（點小視窗前後交換）。兩個都辨識物體、人臉、寵物，陌生人、危險物品警報、" +
                    "家人打招呼、商店模式也都算；手勢、自訂物品、居家機器人只用主畫面。錄影時暫時改回單鏡頭。比較耗電、發熱，建議接電源"
            },
            { more.dualCamera }) { on ->
            more.dualCamera = on
            service?.refreshCamera()
            if (on && dualOk == false) toast("這支手機不支援同時開前後鏡頭", long = true)
        }
        service?.dualError?.let { if (more.dualCamera) ui.note("⚠️ $it") }

        ui.section("背景監看")
        ui.toggle("離開 App 後繼續監看", "狀態列會有常駐通知，可從通知停止。比較耗電；關螢幕時也會繼續辨識、警報、推播",
            { more.background }) { more.background = it }

        ui.section("版本與更新")
        ui.info("目前版本：${BuildConfig.VERSION_NAME}（${updater.currentVersion}）")
        val known = updater.known
        if (known != null) ui.info("🆕 有新版本：${known.title.ifBlank { "v${known.versionCode}" }}")
        ui.note("開 App 時會自動檢查更新（最多每小時一次，只連 GitHub）；有新版本時上方會顯示提醒。")
        if (known != null) ui.buttons(ui.button("更新到新版", SheetUi.Kind.PRIMARY) { ui.dismiss(); showUpdate(known) })

        // 最下方同一排：回到預設值、檢查更新、關閉
        ui.show(
            SheetUi.Btn("回到預設值", SheetUi.Kind.DANGER) { confirmResetSettings() },
            SheetUi.Btn("檢查更新") { checkUpdateNow() },
            SheetUi.Btn("關閉"),
        )
    }

    /** 設定回到預設值：保留資料（家人、寵物、房間、錄影、模型）和推播頻道、位置 */
    private fun confirmResetSettings() {
        val ui = SheetUi(this)
        ui.title("所有設定回到預設值？")
        ui.note("所有設定（手勢動作也是）改回剛安裝時的樣子：麥克風、字幕、鸚鵡、推播、背景監看會關掉，警報、語音播報等回到預設。")
        ui.note("會保留：登記的家人、寵物、房間、自訂物品清單、錄影和照片、下載的模型、推播頻道名稱、目前位置。")
        ui.show(
            SheetUi.Btn("取消") { showSettings() },
            SheetUi.Btn("回到預設值", SheetUi.Kind.DANGER) {
                if (SoundSettings(this).enabled) setSound(false)   // 先關麥克風（字幕、鸚鵡跟著停）
                val keep = setOf("push_server", "push_topic", "location", "sound_ai_last", "voice_shop_info", "voice_shop_announce_text", "share_code", "voice_shop_stamp_reward", "voice_shop_weekly_last", "voice_shop_holiday_date", "voice_shop_holiday_text", "voice_shop_zone_cells", "voice_shop_review_url",
                    "sign_name", "sign_text", "sign_wifi", "sign_wifi_pass", "sign_url", "sign_url_label")
                val prefs = getSharedPreferences("settings", MODE_PRIVATE)
                prefs.edit().apply {
                    for (k in prefs.all.keys) if (k !in keep && !k.endsWith("_v1")) remove(k)
                }.commit()
                getSharedPreferences("robot", MODE_PRIVATE).edit().clear().commit()
                getSharedPreferences("gesture_map", MODE_PRIVATE).edit().clear().commit()
                engine?.let { e ->
                    e.customItemsChanged = true
                    e.speaker.applyVoice()
                    e.responder.reset()
                    e.attachCaptions()
                }
                stats.visibility = if (settings.showStats) View.VISIBLE else View.GONE
                toast("已回到預設值")
                showSettings()
            },
        )
    }

    // ---- 居家機器人：房間、居家檢查 ----

    private val robot by lazy { RobotSettings(this) }

    private fun showRooms() {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title("房間")
        ui.info("現在：" + (e.currentRoom?.let { it + if (e.roomTaught) "（教過的）" else "（推測）" } ?: "不確定"))
        ui.note("沒教過也會猜常見的房間（客廳、廚房、臥室、浴室…），但教過的最準，也能取自己的名字（例如「小明的房間」）。" +
            "教的方法：站在房間中間按「新增」，然後慢慢轉一圈（約 10 秒）。只存影像特徵，不存照片。")
        if (!robot.scene) ui.note("⚠️ 場景辨識沒有開（設定 → 居家機器人）")
        val rooms = synchronized(e.places) { e.places.rooms.map { it.name to it.vecs.size } }
        for ((n, c) in rooms) ui.item(n, "$c 個畫面；點一下可以多教或刪除") { roomActions(n) }
        ui.show(SheetUi.Btn("關閉"), SheetUi.Btn("新增", SheetUi.Kind.PRIMARY) { addRoom() })
    }

    private fun addRoom() {
        val ui = SheetUi(this)
        ui.title("這裡是哪個房間？")
        val name = ui.input("例如：客廳、主臥室、小明的房間", engine?.currentRoom.takeIf { engine?.roomTaught == false } ?: "")
        ui.note("按「開始」後慢慢轉一圈，讓鏡頭看到房間各個方向。")
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("開始", SheetUi.Kind.PRIMARY, keepOpen = true) {
            val n = name.text.toString().trim()
            if (n.isEmpty()) { toast("請輸入房間名稱"); return@Btn }
            ui.dismiss()
            engine?.teach(SceneMonitor.Teach.Room(n))
        })
    }

    private fun roomActions(n: String) {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title(n)
        ui.item("再多教一些角度", "在這個房間裡換個位置，再轉一圈") { e.teach(SceneMonitor.Teach.Room(n)) }
        ui.item("刪除") { confirmDelete("房間「$n」") { e.places.removeRoom(n) } }
        ui.show(SheetUi.Btn("返回") { showRooms() })
    }

    private fun showHomeCheck() {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title("居家檢查")
        ui.note("教它看門、窗、燈、瓦斯爐等的不同狀態（例如「關著」「開著」）。機器人經過、鏡頭看到時會記下狀態；" +
            "可以設定晚上 ${robot.nightHour} 點後還開著就提醒，或「爐火開著但一段時間沒看到人」就提醒。")
        if (!robot.scene) ui.note("⚠️ 場景辨識沒有開（設定 → 居家機器人）")
        val now = System.currentTimeMillis()
        val cps = synchronized(e.places) { e.places.checkpoints.toList() }
        if (cps.isEmpty()) ui.note("還沒有檢查點。")
        for (c in cps) {
            val st = c.lastState?.let { s ->
                val ago = DateUtils.getRelativeTimeSpanString(c.lastSeen, now, DateUtils.MINUTE_IN_MILLIS)
                "$s（$ago）"
            } ?: if (c.states.size < 2) "還要教至少兩種狀態" else "還沒看到"
            ui.item("${c.name}" + (c.room.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""), st) { checkpointActions(c.name) }
        }
        ui.note("晚上提醒從幾點開始：")
        val hours = intArrayOf(21, 22, 23, 0)
        ui.choice("21 點", "22 點", "23 點", "0 點", selected = hours.indexOf(robot.nightHour).coerceAtLeast(0))
            .forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on) robot.nightHour = hours[i] } }
        ui.show(SheetUi.Btn("關閉"), SheetUi.Btn("新增", SheetUi.Kind.PRIMARY) { addCheckpoint() })
    }

    /** 範本：名稱、狀態、要提醒的狀態、提醒方式 */
    private val checkTemplates = listOf(
        listOf("大門", "關著", "開著", "開著", HomePlaces.REMIND_NIGHT),
        listOf("窗戶", "關著", "開著", "開著", HomePlaces.REMIND_NIGHT),
        listOf("燈", "關著", "開著", "開著", HomePlaces.REMIND_NIGHT),
        listOf("瓦斯爐", "關著", "開著", "開著", HomePlaces.REMIND_UNATTENDED),
    )

    private fun addCheckpoint() {
        val e = requireEngine() ?: return
        val ui = SheetUi(this)
        ui.title("新增檢查點")
        ui.note("選一個範本，或自己取名字（同一種東西有好幾個時，例如「客廳窗戶」「臥室窗戶」，要分開教）。")
        val name = ui.input("名稱，例如：大門、客廳窗戶")
        val radios = ui.choice(*checkTemplates.map { it[0] as String }.toTypedArray(), selected = 0)
        radios.forEachIndexed { i, rb -> rb.setOnCheckedChangeListener { _, on -> if (on && name.text.isBlank()) name.setText(checkTemplates[i][0] as String) } }
        ui.show(SheetUi.Btn("取消"), SheetUi.Btn("下一步", SheetUi.Kind.PRIMARY, keepOpen = true) {
            val t = checkTemplates[radios.indexOfFirst { it.isChecked }.coerceAtLeast(0)]
            val n = name.text.toString().trim().ifEmpty { t[0] as String }
            if (e.places.checkpoint(n) != null) { toast("已經有「$n」了"); return@Btn }
            val cp = e.places.checkpointFor(n, e.currentRoom ?: "")
            e.places.stateFor(cp, t[1] as String); e.places.stateFor(cp, t[2] as String)
            cp.remindState = t[3] as String
            cp.remindMode = t[4] as Int
            e.places.save()
            ui.dismiss()
            checkpointActions(n)
        })
    }

    private fun checkpointActions(n: String) {
        val e = requireEngine() ?: return
        val cp = e.places.checkpoint(n) ?: return
        val ui = SheetUi(this)
        ui.title(n + (cp.room.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""))
        ui.note("把鏡頭對著它，在它是那個狀態時按「教」，約 5 秒、稍微移動一點角度。每種狀態都要教。")
        for (st in cp.states.toList()) {
            ui.item("教「${st.name}」", "${st.vecs.size} 個畫面") {
                e.teach(SceneMonitor.Teach.State(n, cp.room.ifEmpty { e.currentRoom ?: "" }, st.name))
            }
        }
        ui.section("提醒")
        val names = listOf("不提醒") + cp.states.map { it.name }
        val sel = ui.choice(*names.toTypedArray(), selected = names.indexOf(cp.remindState ?: "不提醒").coerceAtLeast(0))
        val mode = ui.choice("晚上 ${robot.nightHour} 點後", "沒人在旁邊 ${robot.unattendedMinutes} 分鐘",
            selected = if (cp.remindMode == HomePlaces.REMIND_UNATTENDED) 1 else 0)
        ui.show(
            SheetUi.Btn("刪除", SheetUi.Kind.DANGER) { confirmDelete("檢查點「$n」") { e.places.removeCheckpoint(n) } },
            SheetUi.Btn("返回") { showHomeCheck() },
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) {
                val i = sel.indexOfFirst { it.isChecked }
                cp.remindState = if (i <= 0) null else names[i]
                cp.remindMode = if (mode[1].isChecked) HomePlaces.REMIND_UNATTENDED else HomePlaces.REMIND_NIGHT
                e.places.save()
                toast("已儲存")
            },
        )
    }

    // ---- 聲音辨識 ----

    /** 打開／關掉聲音辨識；打開時先要麥克風權限。done(是否正在聽) */
    private fun setSound(on: Boolean, done: (Boolean) -> Unit = {}) {
        val apply = {
            val s = service
            val ok = if (s != null) s.setSoundEnabled(on) else { SoundSettings(this).enabled = on; on }
            if (on && !ok) toast("麥克風無法開啟：${engine?.soundError ?: "可能被其他 App 使用中"}", long = true)
            else if (on) toast("開始聽聲音（不錄音）")
            done(ok || !on)
        }
        if (!on || ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            apply(); return
        }
        onMicResult = { granted ->
            if (granted) apply()
            else { SoundSettings(this).enabled = false; toast("需要麥克風權限才能辨識聲音", long = true); done(false) }
        }
        micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** 選擇語音播報（和鸚鵡模式）的聲音：列出手機裡的中文聲音，點了就試聽 */
    private fun showVoicePicker(speaker: Speaker, voice: VoiceSettings) {
        val ui = SheetUi(this)
        ui.title("選擇聲音")
        val list = speaker.voices()
        ui.note("點一個聲音就會試聽並選用。手機的語音 API 沒有標示男女，請用聽的挑；" +
            "Google 語音服務的「中文（台灣）」通常有好幾個女聲和男聲。只列出不用網路的聲音。")
        ui.info("音高")
        val pitches = floatArrayOf(1f, 1.15f, 1.3f)
        val cur = pitches.indices.minByOrNull { kotlin.math.abs(pitches[it] - voice.pitch) } ?: 0
        ui.choice("正常", "高一點", "更高", selected = cur).forEachIndexed { i, rb ->
            rb.setOnCheckedChangeListener { _, on ->
                if (on) { voice.pitch = pitches[i]; speaker.applyVoice(); speaker.say("這樣的聲音可以嗎", urgent = true, force = true) }
            }
        }
        val sample = "你好，我是台灣的聲音，今天天氣很好"
        // 台灣腔女聲（聯發科 Breeze2）：在手機上合成，第一次要下載模型
        val breezeReady = BreezeVoice.modelReady(this)
        val useBreeze = {
            voice.breeze = true; speaker.applyVoice(); speaker.say(sample, urgent = true, force = true)
            toast("已選：台灣腔女聲（Breeze2）", long = true)
        }
        ui.item((if (voice.breeze && breezeReady) "✓ " else "") + "🇹🇼 台灣腔女聲（Breeze2，推薦）",
            "聯發科開源的台灣中文語音，在手機上合成、不用網路" +
                if (breezeReady) "" else "；第一次要下載約 ${BreezeVoice.DOWNLOAD_MB} MB") {
            if (breezeReady) { useBreeze(); return@item }
            ui.dismiss()
            downloadModel("下載台灣腔女聲…", { c, p -> BreezeVoice.download(this, c, p) }, useBreeze) {}
        }
        if (breezeReady) ui.note("台灣腔女聲：有英文的句子會改用下面選的手機聲音念；音高設定只對手機聲音有效。")
        ui.item(if (!voice.breeze && voice.voiceName.isEmpty()) "✓ 自動（台灣中文）" else "自動（台灣中文）", "用語音引擎預設的台灣中文聲音") {
            voice.breeze = false
            voice.voiceName = ""; speaker.applyVoice(); speaker.say(sample, urgent = true, force = true)
            toast("已選：自動")
        }
        var n = 0
        var lastCountry = ""
        for (v in list) {
            if (v.locale.country != lastCountry) { lastCountry = v.locale.country; n = 0 }
            n++
            val mark = if (!voice.breeze && v.name == voice.voiceName) "✓ " else ""
            ui.item("$mark${v.locale.getDisplayName(java.util.Locale.TAIWAN)} 聲音 $n", v.name) {
                voice.breeze = false
                voice.voiceName = v.name; speaker.applyVoice(); speaker.say(sample, urgent = true, force = true)
                toast("已選：${v.locale.getDisplayName(java.util.Locale.TAIWAN)} 聲音 $n（不喜歡可以再選）", long = true)
            }
        }
        if (list.none { it.locale.country.equals("TW", true) }) {
            ui.note("⚠️ 這支手機還沒有台灣中文聲音：請到手機設定 → 系統 → 語言 → 文字轉語音 → Google 語音服務 → 安裝語音資料 → 中文（台灣），下載後回來再選。")
        }
        ui.buttons(ui.button("開啟手機的語音設定") {
            try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) { toast("找不到語音設定") }
        })
        if (breezeReady) ui.buttons(ui.button("刪除台灣腔女聲模型（釋放 ${BreezeVoice.DOWNLOAD_MB} MB）") {
            ui.dismiss()
            voice.breeze = false
            speaker.stop()
            BreezeVoice.deleteModel(this)
            speaker.applyVoice()
            toast("已刪除，改用手機內建的聲音")
        })
        ui.show()
    }

    /** 打開說話字幕：沒有模型先下載；也會打開「聽聲音」 */
    private fun enableCaptions(done: (Boolean) -> Unit) {
        val sound = SoundSettings(this)
        val turnOn = {
            sound.captions = true
            if (sound.enabled) { engine?.attachCaptions(); toast("字幕已開啟，對著手機說話試試看"); done(true) }
            else setSound(true) { ok -> if (ok) { engine?.attachCaptions(); toast("字幕已開啟（同時打開了聽聲音）") } else sound.captions = false; done(ok) }
        }
        if (Captioner.modelReady(this)) { turnOn(); return }
        val ui = SheetUi(this)
        ui.title("下載字幕模型")
        ui.info("語音轉文字的模型約 ${Captioner.DOWNLOAD_MB} MB（SenseVoice），下載後存在這支手機，之後不用網路。")
        ui.note("建議用 Wi-Fi 下載。不想用了可以在這裡刪除模型釋放空間。")
        var started = false
        ui.show(
            SheetUi.Btn("取消"),
            SheetUi.Btn("下載", SheetUi.Kind.PRIMARY) { started = true; downloadCaptionModel(turnOn) { done(false) } },
            onDismiss = { if (!started) done(false) },
        )
    }

    private fun downloadCaptionModel(onDone: () -> Unit, onFail: () -> Unit) =
        downloadModel("下載字幕模型…", { c, p -> Captioner.download(this, c, p) }, onDone, onFail)

    /** 下載模型的進度視窗（字幕、台灣腔語音共用） */
    private fun downloadModel(
        title: String, download: (cancel: () -> Boolean, progress: (Int) -> Unit) -> String?,
        onDone: () -> Unit, onFail: () -> Unit,
    ) {
        val ui = SheetUi(this)
        ui.title(title)
        val bar = ui.progress()
        val pct = TextView(this).apply { setTextColor(SheetUi.DIM); text = "0%" }
        ui.body.addView(pct)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        ui.show(SheetUi.Btn("取消") { cancelled.set(true) }, cancelable = false)
        Thread({
            val err = download({ cancelled.get() }) { p -> runOnUiThread { bar.progress = p; pct.text = "$p%" } }
            runOnUiThread {
                ui.dismiss()
                if (err == null) onDone() else { if (!cancelled.get()) toast(err, long = true); onFail() }
            }
        }, "model-download").start()
    }

    private fun showRecentSounds() {
        val e = requireEngine() ?: return
        val list = e.recentSounds()
        val ui = SheetUi(this)
        ui.title("最近聽到的聲音")
        if (list.isEmpty()) ui.note(if (e.soundRunning) "還沒聽到可辨識的聲音。" else "聲音辨識沒有開。到 設定 → 聲音辨識 打開。")
        val now = System.currentTimeMillis()
        for ((t, name) in list) {
            ui.item(name, DateUtils.getRelativeTimeSpanString(t, now, DateUtils.SECOND_IN_MILLIS).toString())
        }
        ui.note("只記類別和時間，存在記憶體裡，關掉 App 就清除。")
        ui.show(SheetUi.Btn("關閉"))
    }

    private fun showSoundAlerts() {
        val groups = (engine?.soundGroups ?: SoundGroups(this)).groups
        val sound = SoundSettings(this)
        val selected = (sound.alertKeys ?: groups.filter { it.alertDefault }.map { it.key }.toSet()).toMutableSet()
        val ui = SheetUi(this)
        ui.title("要警報的聲音")
        ui.note("勾選的聲音出現時會像陌生人警報一樣：橫幅、震動、語音，推播有開也會通知家人（只傳文字）。同一種聲音 30 秒內只警報一次。")
        for (g in groups) {
            ui.check(g.name, g.key in selected) { _, on -> if (on) selected += g.key else selected -= g.key }
        }
        ui.show(
            SheetUi.Btn("恢復預設") { sound.alertKeys = null; toast("已恢復預設") },
            SheetUi.Btn("取消"),
            SheetUi.Btn("儲存", SheetUi.Kind.PRIMARY) { sound.alertKeys = selected.toSet(); toast("已儲存") },
        )
    }

    private fun afterChangeText(save: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { save(s?.toString() ?: "") }
    }
}
