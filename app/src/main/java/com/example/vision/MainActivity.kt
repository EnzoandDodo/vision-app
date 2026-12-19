package com.example.vision

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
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
    private lateinit var stats: TextView
    private lateinit var alertBanner: TextView
    private lateinit var enrollStatus: TextView
    private lateinit var searchStatus: TextView
    private lateinit var gestureStatus: TextView
    private lateinit var recIndicator: TextView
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

    // 設定在服務還沒連上時也要能讀
    private lateinit var settings: Settings
    private lateinit var more: MoreSettings
    private lateinit var voice: VoiceSettings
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
        override fun onFrame(frame: VisionEngine.Frame) = runOnUiThread {
            overlay.setResults(frame.objects, frame.faces, frame.petNames, frame.frameWidth, frame.frameHeight)
            stats.text = frame.stats
            val s = engine?.searchCls
            if (s == null) searchStatus.visibility = View.GONE
        }
        override fun onMessage(text: String) = runOnUiThread { stats.text = text }
        override fun onToast(text: String) = runOnUiThread {
            Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
        }
        override fun onEnrollStatus(text: String, done: Boolean) = runOnUiThread { showEnrollStatus(text, done) }
        override fun onAlert(text: String) = runOnUiThread { showAlert(text) }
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
            s.onRecordingChanged = { runOnUiThread { updateRecordingUi() } }
            s.onZoomChanged = { runOnUiThread { updateZoomLabel(it) } }
            s.onCameraChanged = { runOnUiThread { overlay.mirror = s.useFrontCamera } }
            updateZoomLabel(s.zoomRatio)
            s.attachPreview(previewView.surfaceProvider)
            updateRecordingUi()
            overlay.mirror = s.useFrontCamera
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
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        stats = findViewById(R.id.stats)
        alertBanner = findViewById(R.id.alertBanner)
        enrollStatus = findViewById(R.id.enrollStatus)
        searchStatus = findViewById(R.id.searchStatus)
        gestureStatus = findViewById(R.id.gestureStatus)
        recIndicator = findViewById(R.id.recIndicator)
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

        enrollStatus.setOnClickListener { engine?.pendingCancel = true }       // 點一下取消登記
        searchStatus.setOnClickListener { engine?.searchCls = null; updateSearchStatus() }
        findViewById<Button>(R.id.btnLists).setOnClickListener { showLists() }
        findViewById<Button>(R.id.btnFind).setOnClickListener { showFind() }
        findViewById<Button>(R.id.btnFlip).setOnClickListener {
            service?.let {
                if (it.isRecording) {
                    Toast.makeText(this, "錄影中不能翻轉鏡頭，請先停止錄影", Toast.LENGTH_SHORT).show()
                } else {
                    it.flipCamera(); overlay.mirror = it.useFrontCamera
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
        if (updater.shouldAutoCheck()) {
            updater.check { r, _ -> if (r != null && r.versionCode != updater.skipped) showUpdate(r) }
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
        service?.let {
            it.onRecordingChanged = null
            it.onZoomChanged = null
            it.onCameraChanged = null
            it.engine.listener = null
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
            zoomLabel.text = "%.1f×".format(ratio)
            zoomLabel.visibility = View.VISIBLE
        }
    }

    // ---- 手勢動作設定 ----

    private fun showGestureMap() {
        val map = GestureMap(this)
        val gestures = GestureControl.LABELS.keys.toList()
        val items = gestures.map { g ->
            val r = map.get(g, 'R'); val l = map.get(g, 'L')
            GestureControl.LABELS[g] + "\n　" + (if (r == l) "左右手：${r.label}" else "右手：${r.label}\n　左手：${l.label}")
        }
        AlertDialog.Builder(this)
            .setTitle("手勢動作（點一下修改）")
            .setItems(items.toTypedArray()) { _, which -> chooseGestureHand(gestures[which]) }
            .setNeutralButton("恢復預設") { _, _ ->
                map.reset()
                Toast.makeText(this, "已恢復預設", Toast.LENGTH_SHORT).show()
                showGestureMap()
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun chooseGestureHand(gesture: String) {
        AlertDialog.Builder(this)
            .setTitle(GestureControl.LABELS[gesture])
            .setItems(arrayOf("右手", "左手", "左右手一起設")) { _, which ->
                chooseGestureAction(gesture, when (which) { 0 -> "R"; 1 -> "L"; else -> "RL" })
            }
            .setNegativeButton("返回") { _, _ -> showGestureMap() }
            .show()
    }

    private fun chooseGestureAction(gesture: String, hands: String) {
        val map = GestureMap(this)
        val actions = GestureAction.values()
        val current = actions.indexOf(map.get(gesture, hands[0]))
        val handText = when (hands) { "R" -> "右手"; "L" -> "左手"; else -> "左右手" }
        AlertDialog.Builder(this)
            .setTitle("$handText ${GestureControl.LABELS[gesture]}")
            .setSingleChoiceItems(actions.map { it.label }.toTypedArray(), current) { d, which ->
                for (h in hands) map.set(gesture, h, actions[which])
                d.dismiss()
                showGestureMap()
            }
            .setNegativeButton("返回") { _, _ -> showGestureMap() }
            .show()
    }

    // ---- 錄影 ----

    private fun onRecordButton() {
        val s = service ?: run { requireEngine(); return }
        if (s.isRecording) {
            s.stopRecording()
            return
        }
        val count = RecordingStore.list(this).size
        AlertDialog.Builder(this)
            .setTitle("錄影")
            .setItems(arrayOf("開始錄影", "拍照", "查看錄影（$count 段）")) { _, which ->
                when (which) {
                    0 -> startRecording()
                    1 -> if (!s.takePhoto()) Toast.makeText(this, "相機還沒準備好，請稍候", Toast.LENGTH_SHORT).show()
                    else -> showRecordings()
                }
            }
            .show()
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
        if (items.isEmpty()) {
            AlertDialog.Builder(this).setTitle("錄影").setMessage("還沒有錄影。按「錄影 → 開始錄影」就可以錄。")
                .setPositiveButton("關閉", null).show()
            return
        }
        val labels = items.map {
            DateUtils.formatDateTime(this, it.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or
                DateUtils.FORMAT_NUMERIC_DATE) + "　" + RecordingStore.formatTime(it.durationMs) +
                "　%.1f MB".format(it.video.length() / 1048576f)
        }
        val total = items.sumOf { it.video.length() + it.log.length() } / 1048576f
        AlertDialog.Builder(this)
            .setTitle("錄影（%d 段，%.0f MB）".format(items.size, total))
            .setItems(labels.toTypedArray()) { _, which -> showRecordingActions(items[which]) }
            .setNeutralButton("全部刪除") { _, _ ->
                confirmDelete("全部 ${items.size} 段錄影") { items.forEach { RecordingStore.delete(it) } }
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun showRecordingActions(item: RecordingStore.Item) {
        AlertDialog.Builder(this)
            .setTitle(RecordingStore.formatTime(item.durationMs) + " 的錄影")
            .setItems(arrayOf("播放（顯示辨識框）", "存到相簿（只有影片，沒有框）", "刪除")) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, PlayerActivity::class.java)
                        .putExtra(PlayerActivity.EXTRA_VIDEO, item.video.path))
                    1 -> exportRecording(item)
                    else -> confirmDelete("這段錄影") { RecordingStore.delete(item) }
                }
            }
            .setNegativeButton("返回") { _, _ -> showRecordings() }
            .show()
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

    private fun requireEngine(): VisionEngine? = engine ?: run {
        Toast.makeText(this, "還在啟動中，請稍候", Toast.LENGTH_SHORT).show(); null
    }

    // ---- 名單（人臉、寵物）----

    private fun showLists() {
        AlertDialog.Builder(this)
            .setTitle("名單")
            .setItems(arrayOf("人臉名單", "寵物名單", "自訂物品（要偵測的東西）")) { _, which ->
                when (which) {
                    0 -> showFaceList()
                    1 -> showPetList()
                    else -> showCustomItems()
                }
            }
            .show()
    }

    private fun showFaceList() {
        val e = requireEngine() ?: return
        val names = e.faceDb.names()
        val items = if (names.isEmpty()) arrayOf("（尚未登記任何人）") else names.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("人臉名單（${names.size} 人）")
            .setItems(items) { _, which ->
                if (names.isNotEmpty()) confirmDelete("「${names[which]}」的臉部特徵") { e.faceDb.remove(names[which]) }
            }
            .setPositiveButton("新增") { _, _ -> showFaceEnrollDialog() }
            .setNeutralButton("全部刪除") { _, _ ->
                if (names.isNotEmpty()) confirmDelete("所有人的臉部特徵") { e.faceDb.clear() }
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun showPetList() {
        val e = requireEngine() ?: return
        val keys = e.petDb.names()
        val items = if (keys.isEmpty()) arrayOf("（尚未登記任何寵物）")
        else keys.map { "${Labels.NAMES[PetPipeline.species(it) ?: 0]}：${PetPipeline.petName(it)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("寵物名單（${keys.size} 隻）")
            .setItems(items) { _, which ->
                if (keys.isNotEmpty()) confirmDelete("「${PetPipeline.petName(keys[which])}」") { e.petDb.remove(keys[which]) }
            }
            .setPositiveButton("新增") { _, _ -> showPetEnrollDialog() }
            .setNeutralButton("全部刪除") { _, _ ->
                if (keys.isNotEmpty()) confirmDelete("所有寵物") { e.petDb.clear() }
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun confirmDelete(what: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("刪除$what？")
            .setMessage("刪除後無法復原。")
            .setPositiveButton("刪除") { _, _ ->
                action()
                Toast.makeText(this, "已刪除", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showFaceEnrollDialog() {
        val nameInput = EditText(this).apply { hint = "名字"; inputType = InputType.TYPE_CLASS_TEXT }
        val consent = CheckBox(this).apply {
            text = "此人已同意登記臉部特徵。\n（只存特徵數字、不存照片；加密存在這支手機；可隨時刪除）"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(nameInput); addView(consent)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("登記人臉")
            .setMessage("讓要登記的人正對鏡頭，畫面中只能有他一張臉。可用「翻轉鏡頭」自己登記。")
            .setView(box)
            .setPositiveButton("開始登記") { _, _ ->
                val name = nameInput.text.toString().trim()
                engine?.pendingFaceEnroll = name
                showEnrollStatus("登記「$name」：準備中…", false)
            }
            .setNegativeButton("取消", null)
            .show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false
        val update = { ok.isEnabled = consent.isChecked && nameInput.text.isNotBlank() }
        consent.setOnCheckedChangeListener { _, _ -> update() }
        nameInput.addTextChangedListener(afterChange(update))
    }

    private fun showPetEnrollDialog() {
        val nameInput = EditText(this).apply { hint = "寵物名字"; inputType = InputType.TYPE_CLASS_TEXT }
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val cat = RadioButton(this).apply { text = "貓"; id = View.generateViewId(); isChecked = true }
        val dog = RadioButton(this).apply { text = "狗"; id = View.generateViewId() }
        group.addView(cat); group.addView(dog)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(nameInput); addView(group)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("登記寵物")
            .setMessage("讓寵物出現在畫面中（只能有一隻同種的），慢慢從不同角度拍，會自動收集 8 張。")
            .setView(box)
            .setPositiveButton("開始登記") { _, _ ->
                val name = nameInput.text.toString().trim()
                val cls = if (dog.isChecked) Labels.DOG else Labels.CAT
                engine?.pendingPetEnroll = cls to name
                showEnrollStatus("登記${Labels.NAMES[cls]}「$name」：準備中…", false)
            }
            .setNegativeButton("取消", null)
            .show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false
        nameInput.addTextChangedListener(afterChange { ok.isEnabled = nameInput.text.isNotBlank() })
    }

    private fun afterChange(f: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = f()
    }

    // ---- 更新 ----

    private fun checkUpdateNow() {
        Toast.makeText(this, "檢查更新中…", Toast.LENGTH_SHORT).show()
        updater.check { r, err ->
            when {
                err != null -> Toast.makeText(this, "檢查更新失敗：$err", Toast.LENGTH_LONG).show()
                r == null -> Toast.makeText(this, "已經是最新版", Toast.LENGTH_SHORT).show()
                else -> showUpdate(r)
            }
        }
    }

    private fun showUpdate(r: Updater.Release) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("有新版本：${r.title}")
            .setMessage(r.notes.ifBlank { "（沒有更新說明）" } + "\n\n大小 %.0f MB。設定和名單會保留。".format(r.size / 1e6))
            .setPositiveButton("更新") { _, _ -> startUpdate(r) }
            .setNeutralButton("略過這版") { _, _ -> updater.skipped = r.versionCode }
            .setNegativeButton("稍後", null)
            .show()
    }

    private fun startUpdate(r: Updater.Release) {
        if (updater.canInstall()) { downloadUpdate(r); return }
        AlertDialog.Builder(this)
            .setTitle("需要允許安裝")
            .setMessage("第一次更新時，Android 需要你允許 VisionApp 安裝 App。\n" +
                "按「前往設定」→ 打開「允許來自這個來源的應用程式」→ 返回，就會開始下載。")
            .setPositiveButton("前往設定") { _, _ ->
                pendingUpdate = r
                startActivity(updater.openInstallPermissionSettings())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun downloadUpdate(r: Updater.Release) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("下載 ${r.title}…")
            .setView(bar)
            .setCancelable(false)
            .show()
        updater.download(r, progress = { bar.progress = it }) { file, err ->
            dialog.dismiss()
            if (file == null) {
                Toast.makeText(this, "下載失敗：$err", Toast.LENGTH_LONG).show()
            } else {
                startActivity(updater.installIntent(file))
            }
        }
    }

    // ---- 自訂物品 ----

    private fun showCustomItems() {
        val names = CustomVocab.names
        if (names.isEmpty()) {
            Toast.makeText(this, "這個版本沒有自訂物品模型", Toast.LENGTH_LONG).show(); return
        }
        val checked = BooleanArray(names.size)
        CustomVocab.selected(this).forEach { checked[it] = true }
        val labels = names.indices.map { "${names[it]}（${CustomVocab.prompts[it]}）" }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("自訂物品：最多選 ${CustomVocab.MAX_SELECTED} 種")
            .setMultiChoiceItems(labels, checked) { d, which, isChecked ->
                checked[which] = isChecked
                if (isChecked && checked.count { it } > CustomVocab.MAX_SELECTED) {
                    checked[which] = false
                    (d as AlertDialog).listView.setItemChecked(which, false)
                    Toast.makeText(this, "最多 ${CustomVocab.MAX_SELECTED} 種", Toast.LENGTH_SHORT).show()
                }
            }
            .setPositiveButton("儲存") { _, _ ->
                CustomVocab.setSelected(this, names.indices.filter { checked[it] })
                engine?.customItemsChanged = true
                val n = checked.count { it }
                Toast.makeText(this, if (p7.customItems) "已儲存，偵測 $n 種" else "已儲存（自訂物品偵測目前關閉，可在設定打開）",
                    Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
    }

    // ---- 找東西 ----

    private fun showFind() {
        val e = requireEngine() ?: return
        val seen = e.memory.all()
        val now = System.currentTimeMillis()
        val items = if (seen.isEmpty()) arrayOf("（還沒有紀錄）")
        else seen.map {
            val ago = DateUtils.getRelativeTimeSpanString(it.time, now, DateUtils.MINUTE_IN_MILLIS)
            val where = if (it.location.isNotEmpty()) " · ${it.location}" else ""
            "${Labels.name(it.cls)} · $ago$where"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("找東西：最後看到的位置")
            .setItems(items) { _, which -> if (seen.isNotEmpty()) showSighting(seen[which]) }
            .setPositiveButton("開始找…") { _, _ -> chooseSearch() }
            .setNeutralButton("清除紀錄") { _, _ ->
                if (seen.isNotEmpty()) confirmDelete("所有找東西的紀錄") { e.memory.clear() }
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun showSighting(s: ObjectMemory.Sighting) {
        val image = ImageView(this).apply {
            adjustViewBounds = true
            setPadding(dp(16), dp(8), dp(16), 0)
            if (s.thumb.exists()) setImageBitmap(BitmapFactory.decodeFile(s.thumb.path))
        }
        val ago = DateUtils.getRelativeTimeSpanString(s.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        AlertDialog.Builder(this)
            .setTitle("${Labels.name(s.cls)}：$ago" + if (s.location.isNotEmpty()) "，在${s.location}" else "")
            .setView(image)
            .setPositiveButton("開始找") { _, _ -> startSearch(s.cls) }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun chooseSearch() {
        // 自訂物品（目前有在偵測的）排在前面
        val custom = if (p7.customItems) CustomVocab.selected(this).map { CustomVocab.BASE + it } else emptyList()
        val list = custom + ObjectMemory.FINDABLE
        AlertDialog.Builder(this)
            .setTitle("要找什麼？")
            .setItems(list.map { Labels.name(it) }.toTypedArray()) { _, which -> startSearch(list[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startSearch(cls: Int) {
        engine?.searchCls = cls
        updateSearchStatus()
    }

    // ---- 設定 ----

    private fun showSettings() {
        val e = requireEngine() ?: return
        val pad = dp(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun section(title: String) = box.addView(TextView(this).apply {
            text = title
            setPadding(0, pad, 0, pad / 4)
            setTypeface(typeface, Typeface.BOLD)
        })
        fun note(t: String) = box.addView(TextView(this).apply { text = t; setPadding(0, 0, 0, pad / 2) })
        fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit) =
            box.addView(CheckBox(this).apply {
                text = label
                isChecked = get()
                setOnCheckedChangeListener { _, v -> set(v) }
            })
        fun field(hint: String, value: String, save: (String) -> Unit) =
            box.addView(EditText(this).apply {
                this.hint = hint
                setText(value)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                addTextChangedListener(afterChange { save(text.toString()) })
            })

        section("版本與更新")
        note("目前版本：${BuildConfig.VERSION_NAME}（${updater.currentVersion}）")
        toggle("開 App 時自動檢查更新（最多每 3 小時一次，只連 GitHub）",
            { updater.autoCheck }) { updater.autoCheck = it }
        box.addView(Button(this).apply {
            text = "檢查更新"
            setOnClickListener { checkUpdateNow() }
        })

        section("背景監看")
        toggle("離開 App 後繼續監看（狀態列會有常駐通知，可從通知停止）",
            { more.background }) { more.background = it }
        note("會比較耗電。關螢幕時也會繼續辨識、警報、推播。")

        section("警報")
        toggle("陌生人出現時警報", { settings.strangerAlert }) { settings.strangerAlert = it }
        toggle("偵測到刀、剪刀時警報", { settings.dangerAlert }) { settings.dangerAlert = it }
        toggle("震動", { settings.vibrate }) { settings.vibrate = it }
        toggle("聲音", { settings.sound }) { settings.sound = it }
        toggle("陌生人出現時拍照存證（存在這支手機的相簿 Pictures/VisionApp）",
            { settings.strangerPhoto }) { settings.strangerPhoto = it }

        section("推播到家人手機（ntfy）")
        toggle("開啟推播（只傳文字，不傳照片）", { more.pushEnabled }) { more.pushEnabled = it }
        note("家人在手機安裝「ntfy」App，訂閱下面的頻道名稱即可。頻道名稱等於密碼，請勿外流。" +
            "使用公開伺服器 ntfy.sh 時，訊息會經過它的伺服器；也可以填自己架設的伺服器。")
        field("伺服器", more.pushServer) { more.pushServer = it }
        field("頻道名稱", more.pushTopic) { more.pushTopic = it }
        box.addView(Button(this).apply {
            text = "傳送測試通知"
            setOnClickListener {
                e.notifier.push("VisionApp 測試", "這是測試通知，收到代表設定成功。") { ok, info ->
                    runOnUiThread {
                        Toast.makeText(this@MainActivity,
                            if (ok) "已送出（$info）" else "失敗：$info", Toast.LENGTH_LONG).show()
                    }
                }
            }
        })

        section("語音播報")
        toggle("語音播報", { voice.enabled }) { voice.enabled = it }
        toggle("家人出現時打招呼（同一人 10 分鐘一次）", { voice.greetFamily }) { voice.greetFamily = it }
        toggle("登記的寵物出現時唸名字", { voice.greetPets }) { voice.greetPets = it }
        toggle("警報、找到東西時唸出來", { voice.alerts }) { voice.alerts = it }
        note("語音引擎：" + e.speaker.status)
        box.addView(Button(this).apply {
            text = "試聽"
            setOnClickListener {
                if (!voice.enabled) Toast.makeText(this@MainActivity, "請先打開語音播報", Toast.LENGTH_SHORT).show()
                else e.speaker.say("你好，我是 VisionApp", urgent = true)
            }
        })

        section("自訂物品")
        toggle("偵測自訂物品（在「名單 → 自訂物品」選要偵測的東西）", { p7.customItems }) {
            p7.customItems = it
            e.customItemsChanged = true
        }
        note("目前選了 ${CustomVocab.selected(this).size} 種：" +
            CustomVocab.selected(this).joinToString("、") { CustomVocab.names[it] } +
            "\n用的是「打字就能找」的模型，比主模型慢約 3 倍，所以每 4 幀才跑一次。" +
            "準確度看東西而定：眼鏡、帽子、枕頭、平板比較準；手錶、筆、耳機、襪子這類小東西常常認不出來。")

        section("手勢控制")
        toggle("手勢控制", { p7.gestures }) { p7.gestures = it }
        toggle("只接受登記家人的手勢（建議打開，避免陌生人用手勢暫停警報）",
            { p7.gestureFamilyOnly }) { p7.gestureFamilyOnly = it }
        toggle("把手勢用廣播送給機器人程式", { p7.gestureBroadcast }) { p7.gestureBroadcast = it }
        toggle("🤏 捏合連續縮放（拇指和食指張開、其他三指收起，比住半秒後張開＝放大、靠近＝縮小）",
            { p7.gesturePinchZoom }) { p7.gesturePinchZoom = it }
        toggle("左右手對調（手在鏡頭後面、背對鏡頭比手勢時打開）",
            { p7.gestureSwapHands }) { p7.gestureSwapHands = it }
        box.addView(Button(this).apply {
            text = "設定手勢動作（左右手可以不同）"
            setOnClickListener { showGestureMap() }
        })
        note("靜態手勢要比住約半秒、手不要動；揮手要整隻手快速揮過畫面約三分之一。\n" +
            "1、2、5 根手指就是 ☝️、✌️、✋。左右手是以面對鏡頭的人為準。\n" +
            "螢幕上也可以兩指捏合縮放、點兩下回到 1×。\n" +
            "廣播：com.example.vision.GESTURE（gesture＝手勢名稱、hand＝left/right、person＝家人名字）。" +
            "其他 App 也收得到，所以預設關閉。")

        section("位置（找東西用）")
        note("機器人可以用廣播自動設定（見說明文件），也可以手動填，例如「客廳」。")
        field("目前位置", more.location) { more.location = it }

        section("省電")
        toggle("省電模式（每秒最多 15 幀）", { settings.powerSave }) { settings.powerSave = it }
        toggle("閒置降速（5 秒沒看到東西就降到每秒 5 幀）",
            { settings.idleSlowdown }) { settings.idleSlowdown = it }
        note("手機過熱時會自動降速，不需設定。")

        section("顯示與硬體")
        toggle("顯示效能數字", { settings.showStats }) {
            settings.showStats = it
            stats.visibility = if (it) View.VISIBLE else View.GONE
        }
        box.addView(TextView(this).apply {
            text = (e.selector.lastResults ?: "尚未測速") + "\n目前：" + (e.currentBackend?.label ?: "載入中")
            typeface = Typeface.MONOSPACE
            setPadding(0, pad / 4, 0, pad / 4)
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "切換硬體"
            setOnClickListener {
                val list = e.selector.usable()
                if (list.isEmpty()) return@setOnClickListener
                val cur = e.requestBackend ?: e.currentBackend
                val next = list[(list.indexOf(cur) + 1) % list.size]
                e.requestBackend = next
                Toast.makeText(this@MainActivity, "切換到 ${next.label}", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "重新測速"
            setOnClickListener {
                e.requestBenchmark = true
                Toast.makeText(this@MainActivity, "開始測速…", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(row)

        AlertDialog.Builder(this)
            .setTitle("設定")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("完成", null)
            .show()
    }
}
