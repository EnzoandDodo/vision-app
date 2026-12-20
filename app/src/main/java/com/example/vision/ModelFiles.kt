package com.example.vision

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 下載模型檔（字幕、台灣腔語音共用）：支援轉址、檢查 SHA-256，下載完才改名，不會留下壞檔 */
object ModelFiles {
    private const val TAG = "ModelFiles"

    /** files：(存檔名稱, 網址, SHA-256) to 大小。背景執行緒呼叫；progress 0..100；回傳錯誤訊息，成功回傳 null */
    fun ready(dir: File, files: List<Pair<Triple<String, String, String>, Long>>) =
        files.all { (f, size) -> File(dir, f.first).length() == size }

    fun download(dir: File, files: List<Pair<Triple<String, String, String>, Long>>, cancel: () -> Boolean, progress: (Int) -> Unit): String? {
        val d = dir.apply { mkdirs() }
        val total = files.sumOf { it.second }
        var done = 0L
        try {
            for ((f, size) in files) {
                val (name, url, sha) = f
                val dst = File(d, name)
                if (dst.length() == size) { done += size; continue }
                val tmp = File(d, "$name.part")
                val md = MessageDigest.getInstance("SHA-256")
                var conn = URL(url).openConnection() as HttpURLConnection
                var hops = 0
                while (conn.responseCode in 300..399 && hops++ < 5) {   // Hugging Face 會轉址到 CDN
                    val next = URL(URL(url), conn.getHeaderField("Location"))
                    conn.disconnect()
                    conn = next.openConnection() as HttpURLConnection
                }
                if (conn.responseCode != 200) return "下載失敗（HTTP ${conn.responseCode}）"
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var last = -1
                        while (true) {
                            if (cancel()) return "已取消"
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); md.update(buf, 0, n); done += n
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) { last = pct; progress(pct) }
                        }
                    }
                }
                val got = md.digest().joinToString("") { "%02x".format(it) }
                if (got != sha) { tmp.delete(); return "檔案檢查失敗（SHA-256 不符），請再試一次" }
                if (!tmp.renameTo(dst)) return "無法存檔"
            }
            return null
        } catch (e: Exception) {
            Log.e(TAG, "下載失敗", e)
            return "下載失敗：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
