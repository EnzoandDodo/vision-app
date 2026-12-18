package com.example.vision

import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 自訂物品詞彙表（assets/custom_vocab.txt + custom_vocab.bin，由雲端編譯時產生）。
 *
 * 類別編號：自訂物品 = [BASE] + 詞彙表索引，和 COCO 的 0..79 分開。
 * 使用者的選擇用「中文名稱」存，詞彙表改順序也不會亂掉。
 */
object CustomVocab {
    const val BASE = 1000
    const val MAX_SELECTED = 16
    const val DIM = 512
    private const val TAG = "CustomVocab"
    private const val PREFS = "custom_items"
    private const val KEY = "selected"
    private val DEFAULT = listOf("鑰匙", "眼鏡", "錢包", "手錶", "藥罐")

    @Volatile var names: List<String> = emptyList(); private set
    @Volatile var prompts: List<String> = emptyList(); private set
    private var vectors: FloatArray = FloatArray(0)

    @Synchronized
    fun load(context: Context) {
        if (names.isNotEmpty()) return
        try {
            val n = ArrayList<String>(); val p = ArrayList<String>()
            context.assets.open("custom_vocab.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.filter { it.contains('|') }.forEach {
                    val (zh, en) = it.split('|', limit = 2)
                    n.add(zh.trim()); p.add(en.trim())
                }
            }
            val bytes = context.assets.open("custom_vocab.bin").use { it.readBytes() }
            require(bytes.size == n.size * DIM * 4) { "custom_vocab.bin 大小不符" }
            val v = FloatArray(n.size * DIM)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v)
            vectors = v; prompts = p; names = n
        } catch (e: Exception) {
            Log.e(TAG, "詞彙表載入失敗", e)
        }
    }

    fun isCustom(cls: Int) = cls >= BASE
    fun nameOf(cls: Int): String = names.getOrNull(cls - BASE) ?: "自訂物品"
    fun indexOf(name: String): Int = names.indexOf(name)

    /** 把詞彙 idx 的特徵寫進 out（從 offset 開始，512 個 float） */
    fun copyVector(idx: Int, out: FloatArray, offset: Int) =
        System.arraycopy(vectors, idx * DIM, out, offset, DIM)

    /** 使用者選的物品（詞彙表索引）。沒選過就用預設清單。 */
    fun selected(context: Context): List<Int> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY, null)?.split('\n')?.filter { it.isNotEmpty() } ?: DEFAULT
        return saved.map { indexOf(it) }.filter { it >= 0 }.distinct().take(MAX_SELECTED)
    }

    fun setSelected(context: Context, indices: List<Int>) {
        val list = indices.distinct().take(MAX_SELECTED).mapNotNull { names.getOrNull(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, list.joinToString("\n")).apply()
    }
}
