package com.example.vision

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 錄影的辨識記錄（和 .mp4 同名的 .log 文字檔）。
 *
 * 影片本身是乾淨的（沒有框），框和名字記在這裡，回放時再疊回去。
 * 每一行一筆，欄位用 tab 分開：
 *   B  elapsedMs                      影片開始錄（相機開始送影格給錄影器）
 *   S  elapsedMs  recordedMs          錄影器回報：這時影片已經錄了多長（用來對齊時間）
 *   D  寬  高                          辨識用的畫面大小（轉正後）
 *   F  elapsedMs  物體們  人臉們        一幀的辨識結果（elapsedMs = 這幀進來的時間）
 *   E  影片長度ms                      結束
 * 物體：cls,id,分數,左,上,右,下,名字（寵物名／自訂物品名）用 ; 分開
 * 人臉：狀態,相似度,左,上,右,下,名字（只有名單上的人有名字；陌生人沒有）用 ; 分開
 * 座標都是 0..1（轉正後畫面）。
 *
 * 隱私：和影片一起只存在 App 自己的資料夾，不上傳；陌生人只記「陌生人」，不做任何辨識。
 */
class RecordingLog(file: File) {

    private val out: BufferedWriter = file.bufferedWriter()
    private var lastW = 0
    private var lastH = 0
    private var closed = false

    @Synchronized
    fun begin(elapsedMs: Long) = line("B\t$elapsedMs")

    @Synchronized
    fun sync(elapsedMs: Long, recordedMs: Long) = line("S\t$elapsedMs\t$recordedMs")

    @Synchronized
    fun frame(
        elapsedMs: Long, objects: List<TrackedObject>, faces: List<FaceLabel>, petNames: Map<Int, String>,
        frameW: Int, frameH: Int,
    ) {
        if (closed) return
        if (frameW != lastW || frameH != lastH) {
            line("D\t$frameW\t$frameH"); lastW = frameW; lastH = frameH
        }
        val sb = StringBuilder(256)
        sb.append("F\t").append(elapsedMs).append('\t')
        objects.forEachIndexed { i, o ->
            if (i > 0) sb.append(';')
            val name = petNames[o.id] ?: if (o.cls >= CustomVocab.BASE) Labels.name(o.cls) else ""
            sb.append(o.cls).append(',').append(o.id).append(',').append(f(o.score)).append(',')
                .append(f(o.left)).append(',').append(f(o.top)).append(',')
                .append(f(o.right)).append(',').append(f(o.bottom)).append(',').append(clean(name))
        }
        sb.append('\t')
        faces.forEachIndexed { i, fc ->
            if (i > 0) sb.append(';')
            val name = if (fc.state == FaceLabel.State.KNOWN) fc.name ?: "" else ""
            sb.append(fc.state.ordinal).append(',').append(f(fc.similarity)).append(',')
                .append(f(fc.left)).append(',').append(f(fc.top)).append(',')
                .append(f(fc.right)).append(',').append(f(fc.bottom)).append(',').append(clean(name))
        }
        line(sb.toString())
    }

    @Synchronized
    fun close(durationMs: Long) {
        if (closed) return
        line("E\t$durationMs")
        closed = true
        runCatching { out.close() }
    }

    private fun line(s: String) {
        if (closed) return
        runCatching { out.write(s); out.write('\n'.code) }
    }

    private fun f(v: Float) = "%.3f".format(Locale.US, v)
    private fun clean(s: String) = s.replace(Regex("[,;\t\r\n]"), " ")
}

/** 回放用：一幀的辨識結果，時間已經換算成影片時間 */
class LoggedFrame(
    val videoMs: Long,
    val objects: List<TrackedObject>,
    val faces: List<FaceLabel>,
    val petNames: Map<Int, String>,
    val frameW: Int, val frameH: Int,
)

/** 錄影檔的管理：列表、讀記錄、存到相簿、刪除 */
object RecordingStore {

    /** 剩餘空間少於這個就不開始錄 */
    const val MIN_FREE_BYTES = 500L * 1024 * 1024
    /** 每段最長 30 分鐘 */
    const val MAX_DURATION_MS = 30 * 60_000L

    class Item(val video: File, val log: File, val durationMs: Long) {
        val name: String get() = video.nameWithoutExtension
        val time: Long get() = video.lastModified()
    }

    /** App 自己的資料夾（相簿看不到，解除安裝時一起刪除） */
    fun dir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, "recordings")
            .also { it.mkdirs() }

    fun freeBytes(context: Context): Long = runCatching { StatFs(dir(context).path).availableBytes }.getOrDefault(0L)

    /** 新的錄影檔名（不含副檔名） */
    fun newBase(context: Context): File =
        File(dir(context), "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()))

    fun list(context: Context): List<Item> =
        (dir(context).listFiles { f -> f.extension == "mp4" } ?: emptyArray())
            .sortedByDescending { it.lastModified() }
            .map { v ->
                val log = File(v.parentFile, v.nameWithoutExtension + ".log")
                Item(v, log, durationFromLog(log) ?: durationFromVideo(v))
            }

    fun delete(item: Item) {
        item.video.delete()
        item.log.delete()
    }

    /** 記錄檔最後一行「E 長度」（只讀檔尾，不用整個檔讀完） */
    private fun durationFromLog(log: File): Long? = runCatching {
        java.io.RandomAccessFile(log, "r").use { f ->
            val n = minOf(64L, f.length()).toInt()
            val buf = ByteArray(n)
            f.seek(f.length() - n)
            f.readFully(buf)
            String(buf).trimEnd().substringAfterLast('\n').takeIf { it.startsWith("E\t") }?.substring(2)?.toLong()
        }
    }.getOrNull()

    private fun durationFromVideo(v: File): Long = runCatching {
        MediaMetadataRetriever().run {
            try {
                setDataSource(v.path)
                extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            } finally {
                release()
            }
        }
    }.getOrDefault(0L)

    /** 讀辨識記錄，時間換成影片時間（毫秒），依時間排序 */
    fun load(log: File): List<LoggedFrame> {
        if (!log.exists()) return emptyList()
        var begin: Long? = null
        var offset: Long? = null   // 影片時間 = elapsed - offset；取所有回報中最小的（延遲只會讓它變大）
        var w = 1
        var h = 1
        val raw = ArrayList<Pair<Long, LoggedFrame>>()
        log.forEachLine { line ->
            val p = line.split('\t')
            runCatching {
                when (p[0]) {
                    "B" -> begin = p[1].toLong()
                    "S" -> {
                        val o = p[1].toLong() - p[2].toLong()
                        offset = offset?.let { minOf(it, o) } ?: o
                    }
                    "D" -> { w = p[1].toInt(); h = p[2].toInt() }
                    "F" -> raw.add(p[1].toLong() to parseFrame(p.getOrElse(2) { "" }, p.getOrElse(3) { "" }, w, h))
                }
            }
        }
        val off = offset ?: begin ?: return emptyList()
        return raw.mapNotNull { (e, fr) ->
            val t = e - off
            if (t < 0) null else LoggedFrame(t, fr.objects, fr.faces, fr.petNames, fr.frameW, fr.frameH)
        }.sortedBy { it.videoMs }
    }

    private fun parseFrame(objs: String, faces: String, w: Int, h: Int): LoggedFrame {
        val objects = ArrayList<TrackedObject>()
        val pets = HashMap<Int, String>()
        if (objs.isNotEmpty()) for (s in objs.split(';')) {
            val a = s.split(',')
            if (a.size < 8) continue
            val cls = a[0].toInt()
            val id = a[1].toInt()
            objects.add(TrackedObject(id, cls, a[2].toFloat(), a[3].toFloat(), a[4].toFloat(),
                a[5].toFloat(), a[6].toFloat(), false))
            // 寵物名字（自訂物品的名字只是記錄用，畫面上用目前的詞彙表名稱）
            if (a[7].isNotBlank() && cls < CustomVocab.BASE) pets[id] = a[7]
        }
        val states = FaceLabel.State.values()
        val faceList = ArrayList<FaceLabel>()
        if (faces.isNotEmpty()) for (s in faces.split(';')) {
            val a = s.split(',')
            if (a.size < 7) continue
            val st = states.getOrElse(a[0].toInt()) { FaceLabel.State.PENDING }
            faceList.add(FaceLabel(a[2].toFloat(), a[3].toFloat(), a[4].toFloat(), a[5].toFloat(), st,
                a[6].takeIf { it.isNotBlank() }, a[1].toFloat()))
        }
        return LoggedFrame(0, objects, faceList, pets, w, h)
    }

    /** 辨識記錄的摘要：每個「人／寵物／東西」出現的時間（離開 3 秒以上再出現才算新的一次） */
    class Event(val videoMs: Long, val label: String)

    fun timeline(frames: List<LoggedFrame>, gapMs: Long = 3000, limit: Int = 500): List<Event> {
        val lastSeen = HashMap<String, Long>()
        val events = ArrayList<Event>()
        for (fr in frames) {
            val labels = LinkedHashSet<String>()
            for (f in fr.faces) when (f.state) {
                FaceLabel.State.KNOWN -> f.name?.let { labels.add("👤 $it") }
                FaceLabel.State.STRANGER -> labels.add("❓ 陌生人")
                else -> {}
            }
            for (o in fr.objects) {
                if (o.cls == Labels.PERSON) continue   // 人由人臉那邊記
                val pet = fr.petNames[o.id]
                labels.add(if (pet != null) "🐾 ${Labels.name(o.cls)}：$pet" else Labels.name(o.cls))
            }
            for (l in labels) {
                val prev = lastSeen[l]
                if (prev == null || fr.videoMs - prev > gapMs) {
                    events.add(Event(fr.videoMs, l))
                    if (events.size >= limit) return events
                }
                lastSeen[l] = fr.videoMs
            }
        }
        return events
    }

    fun formatTime(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** Android 9 以下要「儲存空間」權限才能存到相簿 */
    val exportNeedsPermission: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    /** 複製一份到相簿（Movies/即時辨識）。成功回傳 null，失敗回傳原因。 */
    fun exportToGallery(context: Context, item: Item): String? = runCatching {
        val name = item.video.name
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/即時辨識")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: return "無法建立檔案"
            try {
                resolver.openOutputStream(uri)?.use { out -> item.video.inputStream().use { it.copyTo(out) } }
                    ?: error("無法寫入")
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dst = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "即時辨識")
            dst.mkdirs()
            val f = File(dst, name)
            item.video.copyTo(f, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(f.path), arrayOf("video/mp4"), null)
        }
        null
    }.getOrElse { it.message ?: it.javaClass.simpleName }
}
