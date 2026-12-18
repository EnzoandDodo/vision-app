package com.example.vision

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 已登記的人臉特徵。
 *
 * 隱私設計：
 * - 只存 128 個數字的特徵向量，不存照片
 * - 只存在這支手機（noBackupFilesDir，不會被雲端備份）
 * - 用 Android Keystore 的 AES-256-GCM 金鑰加密，金鑰無法匯出
 * - 可以刪除單一個人或全部
 */
class FaceDatabase(
    context: Context,
    fileName: String = "faces.bin",
    /** 相似度門檻（人臉用 OpenCV 建議的 0.363；寵物另外驗證） */
    private val threshold: Float = MATCH_THRESHOLD,
) {

    companion object {
        private const val TAG = "FaceDatabase"
        private const val KEY_ALIAS = "face_db_key"
        private const val FORMAT_VERSION = 1

        /**
         * 相似度門檻：OpenCV 官方為 SFace 建議的 cosine 門檻（LFW 驗證）。
         * 高於門檻才算同一人。
         */
        const val MATCH_THRESHOLD = 0.363f
    }

    class Person(val name: String, val samples: List<FloatArray>)

    data class Match(val name: String, val similarity: Float)

    private val file = File(context.noBackupFilesDir, fileName)
    private val people = ArrayList<Person>()

    init {
        try {
            load()
        } catch (e: Exception) {
            Log.e(TAG, "讀取人臉資料失敗，從空白開始", e)
            people.clear()
        }
    }

    @Synchronized fun names(): List<String> = people.map { it.name }

    @Synchronized fun count(): Int = people.size

    @Synchronized fun add(name: String, samples: List<FloatArray>) {
        people.removeAll { it.name == name }
        people.add(Person(name, samples.map { it.copyOf() }))
        save()
    }

    @Synchronized fun remove(name: String) {
        people.removeAll { it.name == name }
        save()
    }

    @Synchronized fun clear() {
        people.clear()
        file.delete()
    }

    /**
     * 找最像的人；低於門檻回傳 null（陌生人）。
     * @param filter 只比對名字符合條件的（例如只比對同物種的寵物）
     * @param margin 最像的和第二像的「不同名字」至少要差這麼多，否則當作認不出來
     */
    @Synchronized fun match(
        embedding: FloatArray, filter: (String) -> Boolean = { true }, margin: Float = 0f,
    ): Match? {
        var best: Match? = null
        var second = -1f
        for (p in people) {
            if (!filter(p.name)) continue
            var mine = -1f
            for (s in p.samples) {
                var dot = 0f
                for (i in s.indices) dot += s[i] * embedding[i]
                if (dot > mine) mine = dot
            }
            if (best == null || mine > best.similarity) {
                if (best != null) second = best.similarity
                best = Match(p.name, mine)
            } else if (mine > second) {
                second = mine
            }
        }
        val b = best ?: return null
        if (b.similarity < threshold) return null
        if (second >= 0f && b.similarity - second < margin) return null
        return b
    }

    /** 和最像的人的相似度（顯示用，就算是陌生人也回傳）。 */
    @Synchronized fun bestSimilarity(embedding: FloatArray, filter: (String) -> Boolean = { true }): Float {
        var best = -1f
        for (p in people) {
            if (!filter(p.name)) continue
            for (s in p.samples) {
                var dot = 0f
                for (i in s.indices) dot += s[i] * embedding[i]
                if (dot > best) best = dot
            }
        }
        return best
    }

    // ---- 加密存檔 ----

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun save() {
        val plain = ByteArrayOutputStream().also { bos ->
            DataOutputStream(bos).use { out ->
                out.writeInt(FORMAT_VERSION)
                out.writeInt(people.size)
                for (p in people) {
                    out.writeUTF(p.name)
                    out.writeInt(p.samples.size)
                    for (s in p.samples) {
                        out.writeInt(s.size)
                        for (x in s) out.writeFloat(x)
                    }
                }
            }
        }.toByteArray()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val enc = cipher.doFinal(plain)

        // 先寫暫存檔再改名，避免寫到一半斷電把資料弄壞
        val tmp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(tmp.outputStream()).use { out ->
            out.writeInt(iv.size)
            out.write(iv)
            out.write(enc)
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private fun load() {
        if (!file.exists()) return
        val bytes = file.readBytes()
        val din = DataInputStream(ByteArrayInputStream(bytes))
        val iv = ByteArray(din.readInt()).also { din.readFully(it) }
        val enc = bytes.copyOfRange(4 + iv.size, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(enc)

        DataInputStream(ByteArrayInputStream(plain)).use { inp ->
            val version = inp.readInt()
            require(version == FORMAT_VERSION) { "不支援的格式版本 $version" }
            repeat(inp.readInt()) {
                val name = inp.readUTF()
                val samples = List(inp.readInt()) {
                    FloatArray(inp.readInt()) { inp.readFloat() }
                }
                people.add(Person(name, samples))
            }
        }
    }
}
