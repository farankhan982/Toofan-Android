package com.farankhan.toofan

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ToofanBrain(private val context: Context) {
    private val prefs = ToofanPrefs(context)

    suspend fun processCommand(rawInput: String): String = withContext(Dispatchers.IO) {
        val text = rawInput.trim()
        if (text.isEmpty()) return@withContext "Kuch samajh nahi aaya, dobara boliye."
        val low = text.lowercase(Locale.ROOT)

        // 1. Time & Date (Instant Offline)
        if (low.contains("time") || low.contains("samay") || low.contains("kitne baje")) {
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return@withContext "Abhi samay $timeStr ho raha hai."
        }
        if (low.contains("date") || low.contains("tarikh") || low.contains("aaj kya din")) {
            val dateStr = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault()).format(Date())
            return@withContext "Aaj $dateStr hai."
        }

        // 2. Notes
        if (low.startsWith("note save") || low.startsWith("note likho") || low.contains("yaad rakhna")) {
            val cleaned = text.replace(Regex("(?i)^(note save karo|note likho|yaad rakhna)[:\\s-]*"), "").trim()
            if (cleaned.isNotEmpty()) {
                prefs.addNote(cleaned)
                return@withContext "Note save kar diya: $cleaned"
            }
        }
        if (low.contains("mere notes") || low.contains("notes batao")) {
            val notes = prefs.getNotes()
            if (notes.isEmpty()) return@withContext "Abhi koi note save nahi hai."
            return@withContext "Aapke recent notes: " + notes.take(3).joinToString("; ")
        }

        // 3. WhatsApp
        if (low.contains("whatsapp")) {
            val contacts = prefs.getContacts()
            val matched = contacts.entries.firstOrNull { low.contains(it.key.lowercase(Locale.ROOT)) }
            val numMatch = Regex("\\b\\d{10}\\b").find(text)?.value
            val rawPhone = matched?.value ?: numMatch ?: ""

            if (rawPhone.isNotEmpty()) {
                val digits = rawPhone.replace(Regex("\\D"), "")
                val waPhone = if (digits.length == 10) "91$digits" else digits
                var msg = text
                    .replace(Regex("(?i)whatsapp\\s*(par|pe|message|msg|bhejo|karo|send)?"), "")
                    .replace(Regex("\\b\\d{10}\\b"), "")
                    .replace(Regex("(?i)\\bko\\b"), "")
                if (matched != null) {
                    msg = msg.replace(Regex("(?i)${Regex.escape(matched.key)}"), "")
                }
                msg = msg.trim().ifEmpty { "Hello!" }

                val url = "https://wa.me/$waPhone?text=${URLEncoder.encode(msg, "UTF-8")}"
                openUrl(url)
                return@withContext "${matched?.key ?: rawPhone} ke liye WhatsApp khol diya hai."
            } else {
                openAppByPackage("com.whatsapp", "WhatsApp")
                return@withContext "WhatsApp khol diya hai. Naam se bhejne ke liye Contacts me number save karein."
            }
        }

        // 4. Phone Call (Opens Dialer safely)
        if (low.contains("call lagao") || low.contains("call karo") || low.startsWith("call ")) {
            val contacts = prefs.getContacts()
            val matched = contacts.entries.firstOrNull { low.contains(it.key.lowercase(Locale.ROOT)) }
            val numMatch = Regex("\\b\\d{10}\\b").find(text)?.value
            val phone = matched?.value ?: numMatch ?: ""
            if (phone.isNotEmpty()) {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return@withContext "${matched?.key ?: phone} ka number dialer me khol diya hai."
            }
            return@withContext "Kis ko call karna hai? Contacts me naam save karein ya 10-digit number bolein."
        }

        // 5. Open Apps (YouTube, Maps, Chrome, Instagram)
        if (low.contains("youtube")) {
            val q = text.replace(Regex("(?i)(youtube|par|pe|kholo|chalao|open|search|karo)"), "").trim()
            if (q.isNotEmpty()) {
                openUrl("https://www.youtube.com/results?search_query=${URLEncoder.encode(q, "UTF-8")}")
                return@withContext "YouTube par $q search kar raha hoon."
            } else {
                openAppByPackage("com.google.android.youtube", "YouTube")
                return@withContext "YouTube khol raha hoon."
            }
        }
        if (low.contains("maps") || low.contains("rasta")) {
            val q = text.replace(Regex("(?i)(google maps|maps|par|pe|rasta|dikhao|kholo|open)"), "").trim()
            if (q.isNotEmpty()) {
                openUrl("https://www.google.com/maps/search/?api=1&query=${URLEncoder.encode(q, "UTF-8")}")
                return@withContext "Google Maps par $q dikha raha hoon."
            } else {
                openAppByPackage("com.google.android.apps.maps", "Google Maps")
                return@withContext "Google Maps khol raha hoon."
            }
        }
        if (low.contains("chrome kholo") || low.contains("open chrome")) {
            openAppByPackage("com.android.chrome", "Chrome")
            return@withContext "Chrome khol raha hoon."
        }
        if (low.contains("instagram kholo") || low.contains("open instagram")) {
            openAppByPackage("com.instagram.android", "Instagram")
            return@withContext "Instagram khol raha hoon."
        }

        // 6. Weather
        if (low.contains("mausam") || low.contains("weather")) {
            return@withContext fetchWeather(prefs.defaultCity)
        }

        // 7. AI Brain (Groq -> Free Pollinations Fallback)
        return@withContext askSmartAI(text)
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun openAppByPackage(pkg: String, fallbackName: String) {
        try {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
            } else {
                openUrl("https://www.google.com/search?q=${URLEncoder.encode(fallbackName, "UTF-8")}")
            }
        } catch (_: Exception) {}
    }

    private fun fetchWeather(city: String): String {
        return try {
            val url = URL("https://wttr.in/${URLEncoder.encode(city, "UTF-8")}?format=j1")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "ToofanAI-Android")
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val json = JSONObject(body)
            val cur = json.getJSONArray("current_condition").getJSONObject(0)
            val temp = cur.optString("temp_C", "?")
            val feels = cur.optString("FeelsLikeC", "?")
            val hum = cur.optString("humidity", "?")
            val desc = cur.optJSONArray("weatherDesc")?.optJSONObject(0)?.optString("value", "") ?: ""
            "$city me abhi temperature $temp degree Celsius hai, feels like $feels degree, mausam $desc aur humidity $hum percent hai."
        } catch (_: Exception) {
            "$city ka live mausam abhi nahi mil paya, thodi der baad try karein."
        }
    }

    private fun askSmartAI(prompt: String): String {
        val sysPrompt = "Tum Toofan AI ho, ek fast aur helpful Hinglish (Hindi in Roman script) Android phone assistant. Jawab chhota aur crisp do (2 se 3 lines max) taaki sunne me accha lage."
        val groqKey = prefs.groqApiKey

        // Layer 1: Groq Cloud AI
        if (groqKey.isNotEmpty()) {
            try {
                val url = URL("https://api.groq.com/openai/v1/chat/completions")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 12000
                    readTimeout = 15000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $groqKey")
                }
                val payload = JSONObject().apply {
                    put("model", "llama-3.3-70b-versatile")
                    put("max_tokens", 200)
                    put("temperature", 0.6)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sysPrompt))
                        put(JSONObject().put("role", "user").put("content", prompt))
                    })
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                if (conn.responseCode in 200..299) {
                    val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    val content = JSONObject(resp)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .optString("content", "")
                        .trim()
                    if (content.isNotEmpty()) return content
                }
            } catch (_: Exception) {}
        }

        // Layer 2: Keyless Pollinations AI Fallback
        try {
            val encoded = URLEncoder.encode("$sysPrompt\nUser: $prompt", "UTF-8")
            val url = URL("https://text.pollinations.ai/$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("User-Agent", "ToofanAI-Android")
            }
            if (conn.responseCode in 200..299) {
                val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                if (resp.isNotEmpty()) return resp.take(400)
            }
        } catch (_: Exception) {}

        return "Internet slow lag raha hai. Kripya connection check karein ya Settings me Groq API key add karein."
    }
}