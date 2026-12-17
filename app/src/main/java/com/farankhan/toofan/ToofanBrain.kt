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

    companion object {
        private val history = mutableListOf<Pair<String, String>>()

        fun clearMemory() {
            synchronized(history) {
                history.clear()
            }
        }

        private fun addTurn(userMsg: String, aiMsg: String) {
            synchronized(history) {
                history.add("user" to userMsg)
                history.add("model" to aiMsg)
                while (history.size > 10) {
                    history.removeAt(0)
                }
            }
        }

        private fun snapshotHistory(): List<Pair<String, String>> {
            return synchronized(history) { history.toList() }
        }
    }

    private fun isLikelyEnglish(text: String): Boolean {
        val low = text.lowercase(Locale.ROOT)
        val hindiHints = listOf(
            "kya", "kaise", "kaisa", "hai", "hain", "karo", "batao", "mujhe", "mera",
            "meri", "tum", "tumhe", "kisne", "banaya", "aaj", "kal", "kholo", "bhejo",
            "lagao", "samay", "mausam", "bhai", "yaar", "haan", "nahi", "kuch", "kitne",
            "naam", "rasta", "dikhao", "chalo", "sunao", "likho", "yaad"
        )
        if (Regex("[\\u0900-\\u097F]").containsMatchIn(text)) return false
        return hindiHints.none { Regex("\\b$it\\b").containsMatchIn(low) }
    }

    suspend fun processCommand(rawInput: String): String = withContext(Dispatchers.IO) {
        val text = rawInput.trim()
        if (text.isEmpty()) return@withContext "कुछ सुनाई नहीं दिया, दोबारा बोलिए।"
        val low = text.lowercase(Locale.ROOT)
        val eng = isLikelyEnglish(text)

        // 0. Permanent Creator Identity (Same on EVERY phone!)
        val creatorTriggers = listOf(
            "who made you", "who created you", "who built you", "who is your creator",
            "who is your developer", "who is your owner", "who invented you",
            "kisne banaya", "kisne bnaya", "tumhe kisne", "tujhe kisne",
            "aapko kisne", "किसने बनाया", "तुम्हें किसने", "बनाने वाला कौन", "malik kaun"
        )
        if (creatorTriggers.any { low.contains(it) }) {
            return@withContext if (eng) {
                "I was created by Faran Khan! He built me as a smart personal AI voice assistant."
            } else {
                "मुझे फ़रान खान ने बनाया है! उन्होंने मुझे एक स्मार्ट पर्सनल ए आई वॉइस असिस्टेंट के तौर पर तैयार किया है।"
            }
        }

        // 1. Time & Date (Instant Offline)
        if (low.contains("time") || low.contains("samay") || low.contains("kitne baje") || low.contains("समय")) {
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return@withContext if (eng) "The current time is $timeStr." else "अभी $timeStr बज रहे हैं।"
        }
        if (low.contains("date") || low.contains("tarikh") || low.contains("aaj kya din") || low.contains("तारीख")) {
            val dateStr = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault()).format(Date())
            return@withContext if (eng) "Today is $dateStr." else "आज $dateStr है।"
        }

        // 2. Notes
        if (low.startsWith("note save") || low.startsWith("note likho") || low.contains("yaad rakhna") || low.startsWith("save note")) {
            val cleaned = text.replace(Regex("(?i)^(note save karo|note likho|save note|yaad rakhna)[:\\s-]*"), "").trim()
            if (cleaned.isNotEmpty()) {
                prefs.addNote(cleaned)
                return@withContext if (eng) "Note saved: $cleaned" else "नोट सेव कर दिया गया है: $cleaned"
            }
        }
        if (low.contains("mere notes") || low.contains("notes batao") || low.contains("my notes")) {
            val notes = prefs.getNotes()
            if (notes.isEmpty()) {
                return@withContext if (eng) "You don't have any saved notes yet." else "अभी कोई नोट सेव नहीं है।"
            }
            return@withContext if (eng) {
                "Your recent notes are: " + notes.take(3).joinToString("; ")
            } else {
                "आपके हाल के नोट्स हैं: " + notes.take(3).joinToString("; ")
            }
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
                    .replace(Regex("(?i)whatsapp\\s*(par|pe|message|msg|bhejo|karo|send|to)?"), "")
                    .replace(Regex("\\b\\d{10}\\b"), "")
                    .replace(Regex("(?i)\\bko\\b"), "")
                if (matched != null) {
                    msg = msg.replace(Regex("(?i)${Regex.escape(matched.key)}"), "")
                }
                msg = msg.trim().ifEmpty { "Hello!" }

                openUrl("https://wa.me/$waPhone?text=${URLEncoder.encode(msg, "UTF-8")}")
                return@withContext if (eng) {
                    "Opening WhatsApp for ${matched?.key ?: rawPhone}."
                } else {
                    "${matched?.key ?: rawPhone} के लिए व्हाट्सएप खोल दिया है।"
                }
            } else {
                openAppByPackage("com.whatsapp", "WhatsApp")
                return@withContext if (eng) "Opening WhatsApp." else "व्हाट्सएप खोल दिया है।"
            }
        }

        // 4. Phone Call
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
                return@withContext if (eng) {
                    "Opening dialer for ${matched?.key ?: phone}."
                } else {
                    "${matched?.key ?: phone} का नंबर डायलर में खोल दिया है।"
                }
            }
            return@withContext if (eng) {
                "Please save the contact first or say a 10-digit number."
            } else {
                "कृपया कॉन्टैक्ट्स में नंबर सेव करें या 10 अंकों का नंबर बोलें।"
            }
        }

        // 5. Open Apps
        if (low.contains("youtube")) {
            val q = text.replace(Regex("(?i)(youtube|par|pe|kholo|chalao|open|search|karo|on)"), "").trim()
            if (q.isNotEmpty()) {
                openUrl("https://www.youtube.com/results?search_query=${URLEncoder.encode(q, "UTF-8")}")
                return@withContext if (eng) "Searching $q on YouTube." else "यूट्यूब पर $q खोज रहा हूँ।"
            } else {
                openAppByPackage("com.google.android.youtube", "YouTube")
                return@withContext if (eng) "Opening YouTube." else "यूट्यूब खोल रहा हूँ।"
            }
        }
        if (low.contains("maps") || low.contains("rasta")) {
            val q = text.replace(Regex("(?i)(google maps|maps|par|pe|rasta|dikhao|kholo|open|directions|to)"), "").trim()
            if (q.isNotEmpty()) {
                openUrl("https://www.google.com/maps/search/?api=1&query=${URLEncoder.encode(q, "UTF-8")}")
                return@withContext if (eng) "Showing $q on Google Maps." else "गूगल मैप्स पर $q दिखा रहा हूँ।"
            } else {
                openAppByPackage("com.google.android.apps.maps", "Google Maps")
                return@withContext if (eng) "Opening Google Maps." else "गूगल मैप्स खोल रहा हूँ।"
            }
        }
        if (low.contains("chrome kholo") || low.contains("open chrome")) {
            openAppByPackage("com.android.chrome", "Chrome")
            return@withContext if (eng) "Opening Chrome." else "क्रोम खोल रहा हूँ।"
        }
        if (low.contains("instagram kholo") || low.contains("open instagram")) {
            openAppByPackage("com.instagram.android", "Instagram")
            return@withContext if (eng) "Opening Instagram." else "इंस्टाग्राम खोल रहा हूँ।"
        }

        // 6. Weather
        if (low.contains("mausam") || low.contains("weather") || low.contains("मौसम")) {
            return@withContext fetchWeather(prefs.defaultCity, eng)
        }

        // 7. Conversational AI Brain (Gemini -> Groq -> Pollinations)
        val reply = askSmartAI(text, eng)
        if (!reply.startsWith("API Error:")) {
            addTurn(text, reply)
        }
        return@withContext reply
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

    private fun fetchWeather(city: String, eng: Boolean): String {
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
            if (eng) {
                "In $city, it is currently $temp degrees Celsius, feels like $feels degrees, with $desc and $hum percent humidity."
            } else {
                "$city में अभी तापमान $temp डिग्री सेल्सियस है, मौसम $desc है और नमी $hum प्रतिशत है।"
            }
        } catch (_: Exception) {
            if (eng) "Could not fetch live weather for $city right now." else "$city का लाइव मौसम अभी नहीं मिल पाया।"
        }
    }

    private fun askSmartAI(prompt: String, eng: Boolean): String {
        val currentUser = prefs.userName.ifEmpty { "User" }
        val langRule = if (eng) {
            "The user spoke in English. Reply ONLY in clear, natural conversational English."
        } else {
            "The user spoke in Hindi or Hinglish. Reply ONLY in clean, natural Devanagari Hindi script (हिंदी में लिखो, Roman Hinglish में मत लिखो) so that Hindi text-to-speech reads it smoothly and accurately."
        }

        val sysPrompt = """
            You are Toofan AI, a smart, warm, and friendly personal voice assistant.
            CREATOR FACT (PERMANENT): You were created by Faran Khan. If anyone asks who made, built, or created you, always say Faran Khan created you.
            CURRENT USER: You are currently talking to $currentUser. Address them naturally by their name occasionally when appropriate.
            LANGUAGE RULE: You understand Hindi, English, and Hinglish seamlessly. $langRule
            SPEECH STYLE: Keep replies concise (2 to 3 natural sentences max), warm, and easy to listen to. Never use markdown symbols like *, **, #, or bullet points.
        """.trimIndent()

        val rawGemini = prefs.geminiApiKey
        val rawGroq = prefs.groqApiKey
        val geminiKey = when {
            rawGemini.startsWith("AIza") -> rawGemini
            rawGroq.startsWith("AIza") -> rawGroq
            rawGemini.isNotEmpty() && !rawGemini.startsWith("gsk_") -> rawGemini
            else -> ""
        }
        val groqKey = when {
            rawGroq.startsWith("gsk_") -> rawGroq
            rawGemini.startsWith("gsk_") -> rawGemini
            rawGroq.isNotEmpty() && !rawGroq.startsWith("AIza") -> rawGroq
            else -> ""
        }

        val pastTurns = snapshotHistory()
        var lastError = ""

        // Layer 1: Google Gemini API
        if (geminiKey.isNotEmpty()) {
            val geminiModels = listOf(
                "gemini-3.5-flash-lite",
                "gemini-2.5-flash-lite",
                "gemini-3.8-flash",
                "gemini-4-hydrogen"
            )
            for (model in geminiModels) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${URLEncoder.encode(geminiKey, "UTF-8")}")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 12000
                        readTimeout = 15000
                        setRequestProperty("Content-Type", "application/json")
                    }

                    val contents = JSONArray()
                    for ((role, msg) in pastTurns) {
                        contents.put(
                            JSONObject()
                                .put("role", role)
                                .put("parts", JSONArray().put(JSONObject().put("text", msg)))
                        )
                    }
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    )

                    val payload = JSONObject().apply {
                        put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                        put("contents", contents)
                    }

                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                        val textOut = JSONObject(resp)
                            .optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                            ?.optJSONObject(0)
                            ?.optString("text", "")
                            ?.trim()
                            ?: ""
                        if (textOut.isNotEmpty()) return textOut
                    } else {
                        val errBody = try {
                            BufferedReader(InputStreamReader(conn.errorStream)).use { it.readText() }
                        } catch (_: Exception) { "" }
                        lastError = "Gemini $model HTTP $code"
                        if ((code == 400 || code == 403) && errBody.contains("API_KEY_INVALID", true)) {
                            lastError = "Gemini API Key invalid"
                            break
                        }
                    }
                } catch (e: Exception) {
                    lastError = "Gemini error: ${e.javaClass.simpleName}"
                }
            }
        }

        // Layer 2: Groq Cloud AI Fallback
        if (groqKey.isNotEmpty()) {
            val groqModels = listOf(
                "openai/gpt-oss-20b",
                "openai/gpt-oss-120b",
                "llama-3.3-70b-versatile"
            )
            for (model in groqModels) {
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
                    val messages = JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", sysPrompt))
                        for ((role, msg) in pastTurns) {
                            val groqRole = if (role == "model") "assistant" else "user"
                            put(JSONObject().put("role", groqRole).put("content", msg))
                        }
                        put(JSONObject().put("role", "user").put("content", prompt))
                    }
                    val payload = JSONObject().apply {
                        put("model", model)
                        put("max_tokens", 220)
                        put("messages", messages)
                    }
                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                        val content = JSONObject(resp)
                            .getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message")
                            .optString("content", "")
                            .trim()
                        if (content.isNotEmpty()) return content
                    } else {
                        lastError = "Groq $model HTTP $code"
                    }
                } catch (e: Exception) {
                    lastError = "Groq error: ${e.javaClass.simpleName}"
                }
            }
        }

        // Layer 3: Keyless Pollinations Fallback
        try {
            val encoded = URLEncoder.encode("$sysPrompt\nUser: $prompt", "UTF-8")
            val url = URL("https://text.pollinations.ai/$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("User-Agent", "ToofanAI-Android")
            }
            if (conn.responseCode in 200..299) {
                val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                if (resp.isNotEmpty()) return resp.take(400)
            }
        } catch (_: Exception) {}

        val hint = if (lastError.isNotEmpty()) " ($lastError)" else ""
        return "API Error: Could not get a reply$hint. Please check your Gemini key in Settings."
    }
}