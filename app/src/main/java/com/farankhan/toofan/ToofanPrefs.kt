package com.farankhan.toofan

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class ToofanPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("toofan_ai_prefs", Context.MODE_PRIVATE)

    var userName: String
        get() = prefs.getString("user_name", "") ?: ""
        set(value) = prefs.edit().putString("user_name", value.trim()).apply()

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var groqApiKey: String
        get() = prefs.getString("groq_api_key", "") ?: ""
        set(value) = prefs.edit().putString("groq_api_key", value.trim()).apply()

    var defaultCity: String
        get() = prefs.getString("default_city", "Ambala") ?: "Ambala"
        set(value) = prefs.edit().putString("default_city", value.trim().ifEmpty { "Ambala" }).apply()

    var wakeWord: String
        get() = prefs.getString("wake_word", "toofan") ?: "toofan"
        set(value) = prefs.edit().putString("wake_word", value.trim().lowercase().ifEmpty { "toofan" }).apply()

    var voiceReplyEnabled: Boolean
        get() = prefs.getBoolean("voice_reply_enabled", true)
        set(value) = prefs.edit().putBoolean("voice_reply_enabled", value).apply()

    fun getContacts(): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        val raw = prefs.getString("contacts_json", "{}") ?: "{}"
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k, "")
            }
        } catch (_: Exception) {}
        return map
    }

    fun saveContact(name: String, phone: String) {
        val map = getContacts()
        map[name.trim()] = phone.trim()
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString("contacts_json", obj.toString()).apply()
    }

    fun deleteContact(name: String) {
        val map = getContacts()
        map.remove(name)
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString("contacts_json", obj.toString()).apply()
    }

    fun getNotes(): MutableList<String> {
        val list = mutableListOf<String>()
        val raw = prefs.getString("notes_json", "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(arr.optString(i, ""))
            }
        } catch (_: Exception) {}
        return list
    }

    fun addNote(note: String) {
        val list = getNotes()
        list.add(0, note.trim())
        val arr = JSONArray()
        list.take(50).forEach { arr.put(it) }
        prefs.edit().putString("notes_json", arr.toString()).apply()
    }
}