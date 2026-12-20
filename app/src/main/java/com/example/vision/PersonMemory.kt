package com.example.vision

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 助理的記憶：每個登記的家人各自一份（「記住我喜歡喝無糖咖啡」），只存在這支手機。
 * 那個人在鏡頭前跟助理說話時，才把他的記憶附在問題裡送給雲端 AI；別人的記憶不送。
 * 「回到預設值」不會刪；刪除家人時一起刪。和網頁版 web/js/memory.js 相同規則。
 */
class PersonMemory(context: Context) {
    companion object {
        const val MAX_PER_PERSON = 30
        const val MAX_LEN = 60
    }

    data class Item(val text: String, val time: Long)

    private val prefs = context.applicationContext.getSharedPreferences("person_memory", Context.MODE_PRIVATE)

    @Synchronized fun people(): List<String> = prefs.all.keys.filter { get(it).isNotEmpty() }.sorted()

    @Synchronized fun get(person: String): List<Item> {
        val a = try { JSONArray(prefs.getString(person, "[]")) } catch (e: Exception) { JSONArray() }
        return (0 until a.length()).map { a.getJSONObject(it) }.map { Item(it.optString("text"), it.optLong("time")) }
    }

    private fun put(person: String, items: List<Item>) {
        if (items.isEmpty()) { prefs.edit().remove(person).apply(); return }
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("text", it.text).put("time", it.time)) }
        prefs.edit().putString(person, a.toString()).apply()
    }

    /** 記住一件事（同樣的話不重複記；超過上限就丟掉最舊的）。回傳實際存的文字，空的就不存 */
    @Synchronized fun add(person: String, text: String): String? {
        val t = text.trim().take(MAX_LEN)
        if (t.isEmpty()) return null
        val list = get(person).filter { it.text != t } + Item(t, System.currentTimeMillis())
        put(person, list.takeLast(MAX_PER_PERSON))
        return t
    }

    /** 忘掉：「全部」清掉這個人的所有記憶；否則刪掉包含這段文字（或被它包含）的記憶。回傳刪了幾條 */
    @Synchronized fun forget(person: String, what: String): Int {
        val list = get(person)
        val w = what.trim()
        val keep = if (w.isEmpty() || w in setOf("全部", "所有", "全部記憶", "所有記憶", "all")) emptyList()
        else list.filter { !(it.text.contains(w) || w.contains(it.text)) }
        put(person, keep)
        return list.size - keep.size
    }

    @Synchronized fun remove(person: String, index: Int) {
        val list = get(person).toMutableList()
        if (index in list.indices) { list.removeAt(index); put(person, list) }
    }

    @Synchronized fun clear(person: String) = put(person, emptyList())

    /** 全部幾條 */
    @Synchronized fun count(): Int = people().sumOf { get(it).size }
}
