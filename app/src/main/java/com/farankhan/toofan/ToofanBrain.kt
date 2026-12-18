package com.farankhan.toofan

import android.Manifest
import android.app.NotificationManager
import android.app.SearchManager
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.text.Html
import android.view.KeyEvent
import androidx.core.content.ContextCompat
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

data class BrainReply(
    val chatText: String,   // Always clean Hinglish for screen display
    val speakText: String   // Strictly user-selected language (Hindi or English) for voice
)

class ToofanBrain(private val context: Context) {
    private val prefs = ToofanPrefs(context)
    private val chatStore = context.getSharedPreferences("toofan_chat_history_v1", Context.MODE_PRIVATE)

    companion object {
        private const val MAX_HISTORY_MESSAGES = 36 // 18 full back-and-forth turns
        private const val KEY_HISTORY_JSON = "history_json"

        private val history = mutableListOf<Pair<String, String>>()
        @Volatile private var historyLoaded = false
        @Volatile private var pendingDiskClear = false
        @Volatile private var torchIsOn: Boolean = false
        @Volatile private var lastWorkingGeminiModel: String? = null

        fun clearMemory() {
            synchronized(history) {
                history.clear()
                pendingDiskClear = true
            }
        }
    }

    private fun ensureHistoryLoaded() {
        synchronized(history) {
            if (pendingDiskClear) {
                chatStore.edit().remove(KEY_HISTORY_JSON).apply()
                pendingDiskClear = false
                historyLoaded = true
                return
            }
            if (historyLoaded) return
            try {
                val raw = chatStore.getString(KEY_HISTORY_JSON, null)
                if (!raw.isNullOrBlank()) {
                    val arr = JSONArray(raw)
                    history.clear()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val r = obj.optString("r", "")
                        val t = obj.optString("t", "")
                        if (r.isNotEmpty() && t.isNotEmpty()) {
                            history.add(r to t)
                        }
                    }
                    while (history.size > MAX_HISTORY_MESSAGES) {
                        history.removeAt(0)
                    }
                }
            } catch (_: Exception) {}
            historyLoaded = true
        }
    }

    private fun addTurn(userMsg: String, aiMsg: String) {
        ensureHistoryLoaded()
        synchronized(history) {
            history.add("user" to userMsg)
            history.add("model" to aiMsg)
            while (history.size > MAX_HISTORY_MESSAGES) {
                history.removeAt(0)
            }
            try {
                val arr = JSONArray()
                for ((r, t) in history) {
                    arr.put(JSONObject().put("r", r).put("t", t))
                }
                chatStore.edit().putString(KEY_HISTORY_JSON, arr.toString()).apply()
            } catch (_: Exception) {}
        }
    }

    private fun snapshotHistory(): List<Pair<String, String>> {
        ensureHistoryLoaded()
        return synchronized(history) { history.toList() }
    }

    private fun reply(hinglishChat: String, hindiSpeak: String, englishSpeak: String): BrainReply {
        val speak = if (prefs.replyLanguage == "english") englishSpeak else hindiSpeak
        return BrainReply(chatText = hinglishChat, speakText = speak)
    }

    // Searches REAL Phone Contacts first, then Toofan backup contacts, then raw 10-digit numbers
    private fun findContact(rawText: String): Pair<String, String>? {
        val low = rawText.lowercase(Locale.ROOT).replace(Regex("[.,!?]+"), " ")

        // 1. Search real Phonebook if READ_CONTACTS is granted
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            try {
                val phoneContacts = mutableListOf<Pair<String, String>>()
                val projection = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameIdx)?.trim().orEmpty()
                        val num = cursor.getString(numIdx)?.trim().orEmpty()
                        if (name.length >= 2 && num.isNotEmpty()) {
                            phoneContacts.add(name to num)
                        }
                    }
                }

                // Prefer longest full-name match first (e.g. "Rahul Sharma" before "Rahul")
                val sorted = phoneContacts.sortedByDescending { it.first.length }
                val exactMatch = sorted.firstOrNull { (name, _) ->
                    low.contains(name.lowercase(Locale.ROOT))
                }
                if (exactMatch != null) return exactMatch

                // Also match by first name if user said just first name (e.g. "Rahul" matches "Rahul Jio")
                val words = low.split(Regex("\\s+")).filter { it.length >= 3 }
                val firstNameMatch = sorted.firstOrNull { (name, _) ->
                    val first = name.lowercase(Locale.ROOT).substringBefore(" ")
                    first.length >= 3 && words.any { it == first }
                }
                if (firstNameMatch != null) return firstNameMatch
            } catch (_: Exception) {}
        }

        // 2. Backup: Toofan private contacts
        val saved = prefs.getContacts()
        val matched = saved.entries
            .sortedByDescending { it.key.length }
            .firstOrNull { low.contains(it.key.lowercase(Locale.ROOT)) }
        if (matched != null) return matched.key to matched.value

        // 3. Direct 10-digit number
        val digitsOnly = rawText.replace(Regex("[\\s-]"), "")
        val numMatch = Regex("\\b\\d{10}\\b").find(digitsOnly)?.value
        if (numMatch != null) return numMatch to numMatch

        return null
    }

    private fun saveToPhoneContacts(name: String, phone: String): BrainReply {
        // Also store in Toofan backup prefs
        prefs.saveContact(name, phone)

        val hasWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (hasWrite) {
            try {
                val ops = ArrayList<ContentProviderOperation>()
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                        .build()
                )
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                        .build()
                )
                ops.add(
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build()
                )
                context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                return reply(
                    "$name ($phone) tumhare Phone Contacts me save kar diya!",
                    "$name का नंबर आपके फ़ोन कॉन्टैक्ट्स में सेव कर दिया है।",
                    "Saved $name ($phone) directly to your Phone Contacts."
                )
            } catch (_: Exception) {}
        }

        // Fallback: open pre-filled New Contact screen
        try {
            val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
                type = ContactsContract.RawContacts.CONTENT_TYPE
                putExtra(ContactsContract.Intents.Insert.NAME, name)
                putExtra(ContactsContract.Intents.Insert.PHONE, phone)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return reply(
                "$name ka number Contacts screen me bhar diya hai, bas Save daba do.",
                "$name का नंबर कॉन्टैक्ट्स स्क्रीन में भर दिया है, बस सेव दबा दो।",
                "Filled $name's number in Contacts, just tap Save."
            )
        } catch (_: Exception) {}

        return reply(
            "$name ($phone) Toofan me save kar diya hai.",
            "$name का नंबर तूफ़ान में सेव कर दिया है।",
            "Saved $name in Toofan."
        )
    }

    private fun performCall(contactName: String, rawPhone: String): BrainReply {
        val cleanNum = rawPhone.replace(Regex("[^+\\d]"), "")
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return try {
            val intent = Intent(action, Uri.parse("tel:$cleanNum")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            if (hasCallPerm) {
                reply("$contactName ko call laga raha hoon.", "$contactName को कॉल लगा रहा हूँ।", "Calling $contactName now.")
            } else {
                reply(
                    "$contactName ka dialer khol diya hai. Direct call ke liye Phone permission allow kar dena.",
                    "$contactName का डायलर खोल दिया है। सीधी कॉल के लिए फ़ोन परमिशन दे देना।",
                    "Opening dialer for $contactName. Allow Phone permission for direct calling."
                )
            }
        } catch (_: Exception) {
            reply("Call lagane me dikkat aa gayi.", "कॉल लगाने में दिक्कत आ गई।", "Could not place the call.")
        }
    }

    private fun performWhatsApp(contactName: String, rawPhone: String, message: String): BrainReply {
        val digits = rawPhone.replace(Regex("\\D"), "")
        val waPhone = if (digits.length == 10) "91$digits" else digits
        val cleanMsg = message.trim().ifEmpty { "Hello!" }
        openUrl("https://wa.me/$waPhone?text=${URLEncoder.encode(cleanMsg, "UTF-8")}")
        return reply(
            "$contactName ke liye WhatsApp khol diya hai.",
            "$contactName के लिए व्हाट्सएप खोल दिया है।",
            "Opening WhatsApp for $contactName."
        )
    }

    private fun handleBrightnessAction(action: String, percent: Int? = null): BrainReply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(context)) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(intent)
            } catch (_: Exception) {}
            return reply(
                "Direct brightness control ke liye 'Modify system settings' ON kar do, settings khol di hai.",
                "डायरेक्ट ब्राइटनेस कंट्रोल के लिए मॉडिफाई सिस्टम सेटिंग्स चालू कर दो, सेटिंग्स खोल दी हैं।",
                "Please allow Modify System Settings so I can adjust screen brightness directly."
            )
        }

        return try {
            val cr = context.contentResolver
            if (action == "AUTO") {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                return reply("Auto brightness ON kar di hai.", "ऑटो ब्राइटनेस चालू कर दी है।", "Auto brightness enabled.")
            }

            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(0, 255)
            val target = when (action) {
                "PERCENT" -> ((percent ?: 50).coerceIn(5, 100) * 255) / 100
                "UP" -> (current + 55).coerceAtMost(255)
                "DOWN" -> (current - 55).coerceAtLeast(15)
                "MAX" -> 255
                "MIN" -> 20
                else -> current
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target)
            val pct = ((target * 100) / 255).coerceIn(1, 100)
            when (action) {
                "MAX" -> reply("Brightness full (100%) kar di.", "ब्राइटनेस पूरी कर दी है।", "Brightness set to maximum.")
                "MIN" -> reply("Brightness bilkul kam ($pct%) kar di.", "ब्राइटनेस बिल्कुल कम कर दी है।", "Brightness lowered to minimum.")
                "UP" -> reply("Brightness badha kar $pct% kar di.", "ब्राइटनेस बढ़ाकर $pct प्रतिशत कर दी है।", "Brightness increased to $pct percent.")
                "DOWN" -> reply("Brightness kam karke $pct% kar di.", "ब्राइटनेस कम करके $pct प्रतिशत कर दी है।", "Brightness lowered to $pct percent.")
                else -> reply("Brightness $pct% set kar di.", "ब्राइटनेस $pct प्रतिशत सेट कर दी है।", "Brightness set to $pct percent.")
            }
        } catch (_: Exception) {
            openSystemSettings(Settings.ACTION_DISPLAY_SETTINGS, "Display settings")
        }
    }

    private fun controlMusicPlayback(cmd: String): BrainReply {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val keyCode = when (cmd) {
                "PAUSE" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "RESUME" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "NEXT" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "PREV" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            }
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            when (cmd) {
                "PAUSE" -> reply("Music pause kar diya.", "म्यूजिक पॉज़ कर दिया है।", "Music paused.")
                "RESUME" -> reply("Music wapas chala diya.", "म्यूजिक वापस चला दिया है।", "Resumed music.")
                "NEXT" -> reply("Agla gaana laga diya.", "अगला गाना लगा दिया है।", "Skipped to the next track.")
                "PREV" -> reply("Pichhla gaana laga diya.", "पिछला गाना लगा दिया है।", "Playing the previous track.")
                else -> reply("Music control kar diya.", "म्यूजिक कंट्रोल कर दिया है।", "Updated playback.")
            }
        } catch (_: Exception) {
            reply("Music control nahi ho paya.", "म्यूजिक कंट्रोल नहीं हो पाया।", "Could not control playback.")
        }
    }

    private fun playMusicByQuery(rawQuery: String): BrainReply {
        val song = rawQuery
            .replace(Regex("(?i)\\b(play|chalao|chlao|chala|baja|bajao|laga|lagao|sunao|song|songs|gaana|gana|gaane|music|track|youtube|spotify|par|pe|de|do|karo|kro|please|bhai|yaar|koi|ek)\\b"), " ")
            .replace(Regex("(गाना|गाने|म्यूजिक|सॉन्ग|चलाओ|बजाओ|सुनाओ|लगाओ|दो|दे|कोई)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (song.isEmpty()) {
            return controlMusicPlayback("RESUME")
        }

        try {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                putExtra(SearchManager.QUERY, song)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return reply("'$song' chala raha hoon.", "$song चला रहा हूँ।", "Playing $song.")
        } catch (_: Exception) {
            // Fallback to YouTube search if no default music app handles search intent
            openUrl("https://www.youtube.com/results?search_query=${URLEncoder.encode("$song song", "UTF-8")}")
            return reply("YouTube par '$song' khol raha hoon.", "यूट्यूब पर $song खोल रहा हूँ।", "Opening $song on YouTube.")
        }
    }

    private fun toggleTorch(turnOn: Boolean): Boolean {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (cameraId != null) {
                cm.setTorchMode(cameraId, turnOn)
                torchIsOn = turnOn
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    private fun goHomeScreen(): BrainReply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(context)) {
            try {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(permIntent)
            } catch (_: Exception) {}
            return reply(
                "Background se Home Screen par jaane ke liye 'Display over other apps' permission ON kar do, settings khol di hai.",
                "बैकग्राउंड से होम स्क्रीन पर जाने के लिए डिस्प्ले ओवर अदर ऐप्स परमिशन चालू कर दो, सेटिंग्स खोल दी हैं।",
                "Please enable Display over other apps permission so I can go to Home Screen from any app."
            )
        }
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.startActivity(homeIntent)
            reply(
                "Home screen par le aaya hoon.",
                "होम स्क्रीन पर ले आया हूँ।",
                "Back on the home screen."
            )
        } catch (_: Exception) {
            reply(
                "Home screen par jaane me dikkat aayi.",
                "होम स्क्रीन पर जाने में दिक्कत आई।",
                "Could not return to the home screen."
            )
        }
    }

    private fun openSystemSettings(action: String, label: String, fallbackAction: String? = null): BrainReply {
        return try {
            val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            reply("$label khol raha hoon.", "$label खोल रहा हूँ।", "Opening $label.")
        } catch (_: Exception) {
            if (fallbackAction != null) {
                try {
                    val fb = Intent(fallbackAction).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(fb)
                    return reply("$label khol raha hoon.", "$label खोल रहा हूँ।", "Opening $label.")
                } catch (_: Exception) {}
            }
            reply(
                "$label abhi nahi khul paayi.",
                "$label अभी नहीं खुल पाईं।",
                "Could not open $label right now."
            )
        }
    }

    private fun handleVolumeAction(action: String, percent: Int? = null): BrainReply {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val step = (maxVol / 5).coerceAtLeast(2)

            when (action) {
                "PERCENT" -> {
                    val p = (percent ?: 50).coerceIn(0, 100)
                    val target = ((maxVol * p) / 100f).toInt().coerceIn(0, maxVol)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                    reply("Volume $p% set kar diya.", "वॉल्यूम $p प्रतिशत सेट कर दिया।", "Volume set to $p percent.")
                }
                "UP" -> {
                    val target = (currentVol + step).coerceAtMost(maxVol)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                    val nowPct = (target * 100) / maxVol
                    reply("Volume badha diya ($nowPct%).", "वॉल्यूम बढ़ा दिया है, अब $nowPct प्रतिशत है।", "Volume increased to $nowPct percent.")
                }
                "DOWN" -> {
                    val target = (currentVol - step).coerceAtLeast(0)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                    val nowPct = (target * 100) / maxVol
                    reply("Volume kam kar diya ($nowPct%).", "वॉल्यूम कम कर दिया है, अब $nowPct प्रतिशत है।", "Volume lowered to $nowPct percent.")
                }
                "MAX" -> {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, AudioManager.FLAG_SHOW_UI)
                    reply("Volume full kar diya.", "वॉल्यूम पूरा कर दिया है।", "Volume set to maximum.")
                }
                "MUTE" -> {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                    reply("Media volume mute kar diya.", "मीडिया वॉल्यूम म्यूट कर दिया है।", "Media volume muted.")
                }
                "UNMUTE", "RING" -> {
                    if (nm.isNotificationPolicyAccessGranted) {
                        am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                    }
                    if (currentVol == 0) {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol / 2).coerceAtLeast(1), AudioManager.FLAG_SHOW_UI)
                    }
                    reply("Phone ring mode me kar diya.", "फ़ोन को रिंग मोड में कर दिया है।", "Phone switched to normal ring mode.")
                }
                "VIBRATE" -> {
                    if (!nm.isNotificationPolicyAccessGranted) {
                        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try { context.startActivity(intent) } catch (_: Exception) {}
                        return reply(
                            "Vibrate mode ke liye Do Not Disturb access allow kar do, settings khol di hai.",
                            "वाइब्रेट मोड के लिए डू नॉट डिस्टर्ब परमिशन चालू कर दो, सेटिंग्स खोल दी हैं।",
                            "Allow Do Not Disturb access for vibrate mode. I opened the settings."
                        )
                    }
                    am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                    reply("Phone vibrate mode me kar diya.", "फ़ोन वाइब्रेट मोड में कर दिया है।", "Phone switched to vibrate mode.")
                }
                "SILENT" -> {
                    if (!nm.isNotificationPolicyAccessGranted) {
                        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try { context.startActivity(intent) } catch (_: Exception) {}
                        return reply(
                            "Silent mode ke liye Do Not Disturb access allow kar do, settings khol di hai.",
                            "साइलेंट मोड के लिए डू नॉट डिस्टर्ब परमिशन चालू कर दो, सेटिंग्स खोल दी हैं।",
                            "Allow Do Not Disturb access for silent mode. I opened the settings."
                        )
                    }
                    am.ringerMode = AudioManager.RINGER_MODE_SILENT
                    reply("Phone silent mode me kar diya.", "फ़ोन साइलेंट मोड में कर दिया है।", "Phone switched to silent mode.")
                }
                else -> reply("Volume control nahi ho paya.", "वॉल्यूम कंट्रोल नहीं हो पाया।", "Could not adjust volume.")
            }
        } catch (_: SecurityException) {
            reply(
                "Silent/Vibrate mode ke liye Do Not Disturb permission chahiye.",
                "साइलेंट या वाइब्रेट मोड के लिए डू नॉट डिस्टर्ब परमिशन चाहिए।",
                "Do Not Disturb permission is required to change ringer mode."
            )
        } catch (_: Exception) {
            reply("Volume control nahi ho paya.", "वॉल्यूम कंट्रोल नहीं हो पाया।", "Could not adjust volume.")
        }
    }

    private fun launchInstalledAppByName(rawQuery: String): String? {
        val cleaned = rawQuery.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?]+"), " ")
            .replace(
                Regex("(?i)\\b(open|kholo|kholdo|khol|khul|chalao|chlao|chala|chla|start|launch|karo|kro|kr|kardo|krdo|do|please|pls|app|bhai|yaar|sir|toofan|tufan|mere|mera|phone|me|mein|par|pe|zara|ko|se)\\b"),
                " "
            )
            .replace(Regex("(जरा|खोलो|खोलदो|खोल|चलाओ|चला|करो|ऐप|भाई|यार|दो)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (cleaned.isEmpty()) return null

        val aliasMap = mapOf(
            "insta" to "instagram",
            "ig" to "instagram",
            "इंस्टाग्राम" to "instagram",
            "yt" to "youtube",
            "यूट्यूब" to "youtube",
            "wa" to "whatsapp",
            "व्हाट्सएप" to "whatsapp",
            "fb" to "facebook",
            "फेसबुक" to "facebook",
            "क्रोम" to "chrome",
            "मैप्स" to "maps",
            "google maps" to "maps",
            "कैमरा" to "camera",
            "गैलरी" to "gallery",
            "सेटिंग्स" to "settings",
            "सेटिंग" to "settings",
            "कैलकुलेटर" to "calculator",
            "प्ले स्टोर" to "play store",
            "घड़ी" to "clock",
            "gpay" to "google pay"
        )
        val target = aliasMap[cleaned] ?: cleaned
        val targetCompact = target.replace(" ", "")

        val pm = context.packageManager

        val knownPackages = mapOf(
            "instagram" to ("Instagram" to "com.instagram.android"),
            "youtube" to ("YouTube" to "com.google.android.youtube"),
            "whatsapp" to ("WhatsApp" to "com.whatsapp"),
            "chrome" to ("Chrome" to "com.android.chrome"),
            "maps" to ("Google Maps" to "com.google.android.apps.maps"),
            "facebook" to ("Facebook" to "com.facebook.katana"),
            "telegram" to ("Telegram" to "org.telegram.messenger"),
            "snapchat" to ("Snapchat" to "com.snapchat.android"),
            "spotify" to ("Spotify" to "com.spotify.music"),
            "paytm" to ("Paytm" to "net.one97.paytm"),
            "phonepe" to ("PhonePe" to "com.phonepe.app"),
            "google pay" to ("Google Pay" to "com.google.android.apps.nbu.paisa.user"),
            "flipkart" to ("Flipkart" to "com.flipkart.android"),
            "amazon" to ("Amazon" to "in.amazon.mShop.android.shopping"),
            "meesho" to ("Meesho" to "com.meesho.supply"),
            "zomato" to ("Zomato" to "com.application.zomato"),
            "swiggy" to ("Swiggy" to "in.swiggy.android"),
            "netflix" to ("Netflix" to "com.netflix.mediaclient"),
            "gmail" to ("Gmail" to "com.google.android.gm"),
            "play store" to ("Play Store" to "com.android.vending"),
            "settings" to ("Settings" to "com.android.settings")
        )

        val knownMatch = knownPackages[target] ?: knownPackages.entries.firstOrNull {
            target.contains(it.key) || targetCompact == it.key.replace(" ", "")
        }?.value

        if (knownMatch != null) {
            val (label, pkg) = knownMatch
            val launch = pm.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return label
            }
        }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, 0)

        var exactLabel: String? = null
        var exactPkg: String? = null
        var partialLabel: String? = null
        var partialPkg: String? = null

        for (ri in apps) {
            val label = ri.loadLabel(pm).toString().trim()
            val labelLow = label.lowercase(Locale.ROOT)
            val labelCompact = labelLow.replace(" ", "")
            val pkg = ri.activityInfo.packageName

            if (labelLow == target || labelCompact == targetCompact) {
                exactLabel = label
                exactPkg = pkg
                break
            }
            if (partialPkg == null && labelLow.length >= 2) {
                if (labelLow.contains(target) || target.contains(labelLow) || labelCompact.contains(targetCompact)) {
                    partialLabel = label
                    partialPkg = pkg
                }
            }
        }

        val finalPkg = exactPkg ?: partialPkg
        val finalLabel = exactLabel ?: partialLabel

        if (finalPkg != null && finalLabel != null) {
            val launch = pm.getLaunchIntentForPackage(finalPkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return finalLabel
            }
        }

        return null
    }

    private fun fetchLiveNews(topic: String = ""): BrainReply {
        return try {
            val isEnglish = prefs.replyLanguage == "english"
            val langParams = if (isEnglish) "hl=en-IN&gl=IN&ceid=IN:en" else "hl=hi&gl=IN&ceid=IN:hi"
            val cleanTopic = topic.trim()
            val urlStr = if (cleanTopic.isNotEmpty()) {
                "https://news.google.com/rss/search?q=${URLEncoder.encode(cleanTopic, "UTF-8")}&$langParams"
            } else {
                "https://news.google.com/rss?$langParams"
            }

            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0 ToofanAI-Android")
            }
            val xml = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }

            val itemRegex = Regex("<item>.*?</item>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            val titleRegex = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

            val headlines = itemRegex.findAll(xml)
                .mapNotNull { m ->
                    val rawTitle = titleRegex.find(m.value)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
                    val decoded = Html.fromHtml(rawTitle, Html.FROM_HTML_MODE_LEGACY).toString().trim()
                    val clean = decoded.substringBeforeLast(" - ").trim()
                    if (clean.isNotEmpty()) clean else null
                }
                .take(4)
                .toList()

            if (headlines.isEmpty()) {
                return reply(
                    "Abhi news headlines nahi mil paayi, thodi der baad try karna.",
                    "अभी ताज़ा खबरें नहीं मिल पाईं, थोड़ी देर बाद ट्राई करना।",
                    "Could not fetch live news headlines right now."
                )
            }

            val numbered = headlines.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("\n")
            val spokenList = headlines.take(3).joinToString(". ")
            val header = if (cleanTopic.isNotEmpty()) "$cleanTopic ki taaza khabrein:" else "Aaj ki top headlines:"

            reply(
                "$header\n$numbered",
                if (cleanTopic.isNotEmpty()) "$cleanTopic की ताज़ा खबरें हैं: $spokenList" else "आज की मुख्य खबरें हैं: $spokenList",
                if (cleanTopic.isNotEmpty()) "Here are the latest headlines on $cleanTopic: $spokenList" else "Here are today's top headlines: $spokenList"
            )
        } catch (_: Exception) {
            reply(
                "Live news abhi load nahi ho paayi, internet check kar lena.",
                "लाइव न्यूज़ अभी लोड नहीं हो पाई, इंटरनेट चेक कर लेना।",
                "Could not load live news right now. Check your internet connection."
            )
        }
    }

    suspend fun processCommand(rawInput: String): BrainReply = withContext(Dispatchers.IO) {
        val text = rawInput.trim()
        if (text.isEmpty()) {
            return@withContext reply(
                "Kuch sunayi nahi diya, dobara bolna.",
                "कुछ सुनाई नहीं दिया, दोबारा बोलना।",
                "I didn't catch that, say it again."
            )
        }
        val low = text.lowercase(Locale.ROOT).replace(Regex("[.,!?]+$"), "").trim()

        // 0. Permanent Creator Identity
        val creatorTriggers = listOf(
            "who made you", "who created you", "who built you", "who is your creator",
            "who is your developer", "who is your owner", "who invented you",
            "kisne banaya", "kisne bnaya", "tumhe kisne", "tujhe kisne",
            "aapko kisne", "किसने बनाया", "तुम्हें किसने", "बनाने वाला कौन", "malik kaun"
        )
        if (creatorTriggers.any { low.contains(it) }) {
            return@withContext reply(
                "Mujhe Faran Khan ne banaya hai!",
                "मुझे फ़रान खान ने बनाया है!",
                "I was created by Faran Khan!"
            )
        }

        // 1. Permanent Personal Memory (Save / List / Forget / Clear)
        val clearMemoryTriggers = listOf(
            "saari memory clear", "sari memory clear", "saari memory delete", "sari memory delete",
            "all memory clear", "clear all memories", "clear all memory", "delete all memories",
            "memory reset", "सारी मेमोरी साफ", "सारी मेमोरी डिलीट"
        )
        if (clearMemoryTriggers.any { low.contains(it) }) {
            val count = prefs.clearMemories()
            clearMemory()
            return@withContext reply(
                "Saari permanent memory clear kar di ($count items removed).",
                "सारी परमानेंट मेमोरी साफ कर दी है।",
                "Cleared all $count saved memories."
            )
        }

        val forgetRegex = Regex("(?i)\\b(bhool jao|bhul jao|forget|memory delete karo|memory delete|memory hatao|भूल जाओ)\\b")
        if (forgetRegex.containsMatchIn(low)) {
            val keyword = text
                .replace(Regex("(?i)(ye|yeh|wo|woh|ki|ko|se|mera|meri|mere|please|bhai|yaar|bhool jao|bhul jao|forget|memory delete karo|memory delete|memory hatao|भूल जाओ)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val removed = prefs.forgetMemory(keyword)
            return@withContext if (removed > 0) {
                reply(
                    "'$keyword' se judi $removed memory hata di.",
                    "$keyword से जुड़ी $removed यादें हटा दी हैं।",
                    "Forgot $removed saved memory item(s) matching $keyword."
                )
            } else {
                reply(
                    "'$keyword' se judi koi permanent memory nahi mili.",
                    "$keyword से जुड़ी कोई मेमोरी नहीं मिली।",
                    "No saved memory matched $keyword."
                )
            }
        }

        val listMemoryTriggers = listOf(
            "meri memory", "memory dikhao", "memory batao", "saved memories", "my memories",
            "kya kya yaad", "tumhe kya yaad", "kya yaad hai", "मेरी मेमोरी", "क्या याद है", "मेमोरी दिखाओ"
        )
        if (listMemoryTriggers.any { low.contains(it) }) {
            val mems = prefs.getMemories()
            if (mems.isEmpty()) {
                return@withContext reply(
                    "Abhi koi permanent memory save nahi hai. Bolo: 'Yaad rakhna ...'",
                    "अभी कोई परमानेंट मेमोरी सेव नहीं है। बोलो, याद रखना...",
                    "You don't have any permanent memories saved yet."
                )
            }
            val display = mems.mapIndexed { i, m -> "${i + 1}. $m" }.joinToString("\n")
            val spoken = mems.take(4).joinToString("; ")
            return@withContext reply(
                "Saved memories (${mems.size}):\n$display",
                "आपकी सेव की गई मेमोरी हैं: $spoken",
                "Your saved memories are: $spoken"
            )
        }

        val saveMemoryRegex = Regex("(?i)(yaad rakhna|yaad rakh|yaad rakho|yaad rkhna|yaad rkh|save memory|memory save|remember that|remember|याद रखना|याद रखो|याद रख)")
        if (saveMemoryRegex.containsMatchIn(low)) {
            val fact = text
                .replace(Regex("(?i)(yaad rakhna|yaad rakh|yaad rakho|yaad rkhna|yaad rkh|save memory|memory save|remember that|remember|karo|kro|kr|lena|dena|ye|yeh|ki|toofan|tufan|याद रखना|याद रखो|याद रख|कि)"), " ")
                .replace(Regex("^[:\\s,-]+|[:\\s,-]+$"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (fact.length >= 3) {
                val added = prefs.addMemory(fact)
                return@withContext if (added) {
                    reply(
                        "Yaad rakh liya: \"$fact\".",
                        "याद रख लिया: $fact।",
                        "Got it, I'll remember: $fact."
                    )
                } else {
                    reply(
                        "Ye baat pehle se yaad hai: \"$fact\".",
                        "यह बात पहले से याद है।",
                        "That's already saved in my memory."
                    )
                }
            }
        }

        // 2. Torch / Flashlight Hardware Control
        val isTorchWord = low.contains("torch") || low.contains("flashlight") || low.contains("flash light") || low.contains("टॉर्च") || low.contains("फ्लैश")
        val bareOffSet = setOf(
            "off", "off kr", "off kro", "off karo", "off kr do", "off krdo", "off kardo", "turn off",
            "band", "band kr", "band kro", "band karo", "band kr do", "band krdo", "band kardo",
            "bnd", "bnd kr", "bnd kro", "bnd kr do", "bujha do", "बंद", "बंद करो", "ऑफ", "ऑफ करो"
        )
        val isBareOffFollowup = torchIsOn && (low in bareOffSet)
        if (isTorchWord || isBareOffFollowup) {
            val turnOff = low.contains("off") || low.contains("band") || low.contains("bnd") ||
                low.contains("बंद") || low.contains("ऑफ") || low.contains("bujha")
            val ok = toggleTorch(!turnOff)
            return@withContext if (ok) {
                if (turnOff) {
                    reply("Torch band kar di.", "टॉर्च बंद कर दी है।", "Flashlight turned off.")
                } else {
                    reply("Torch on kar di.", "टॉर्च चालू कर दी है।", "Flashlight turned on.")
                }
            } else {
                reply("Is phone par torch control nahi ho paya.", "इस फ़ोन पर टॉर्च कंट्रोल नहीं हो पाया।", "Could not control the flashlight on this device.")
            }
        }
// 2.5. Voice Gender Switch (Male / Female by voice command!)
        val wantFemaleVoice = low.contains("female voice") || low.contains("girl voice") ||
            low.contains("ladki ki awaaz") || low.contains("ladki ki awaz") || low.contains("ladki ki awaj") ||
            low.contains("awaaz female") || low.contains("awaz female") || low.contains("voice female") ||
            low.contains("फीमेल वॉइस") || low.contains("लड़की की आवाज") || low.contains("लड़की की आवाज़")
        val wantMaleVoice = !wantFemaleVoice && (low.contains("male voice") || low.contains("boy voice") ||
            low.contains("ladke ki awaaz") || low.contains("ladke ki awaz") || low.contains("ladke ki awaj") ||
            low.contains("awaaz male") || low.contains("awaz male") || low.contains("voice male") ||
            low.contains("मेल वॉइस") || low.contains("लड़के की आवाज") || low.contains("लड़के की आवाज़"))
        val wantToggleVoice = low.contains("voice change") || low.contains("change voice") ||
            low.contains("awaaz badlo") || low.contains("awaz badlo") || low.contains("awaj badlo") ||
            low.contains("आवाज बदलो") || low.contains("आवाज़ बदलो")

        if (wantFemaleVoice || wantMaleVoice || wantToggleVoice) {
            val newGender = when {
                wantFemaleVoice -> "female"
                wantMaleVoice -> "male"
                else -> if (prefs.voiceGender == "female") "male" else "female"
            }
            prefs.voiceGender = newGender
            return@withContext if (newGender == "female") {
                reply("Female voice set kar di hai, kaisi lag rahi hai?", "फीमेल वॉइस सेट कर दी है, कैसी लग रही है?", "Switched to female voice, how does it sound?")
            } else {
                reply("Male voice set kar di hai, ab kaisi lag rahi hai?", "मेल वॉइस सेट कर दी है, अब कैसी लग रही है?", "Switched to male voice, how does it sound?")
            }
        }
        // 3. Direct Screen Brightness Control
        val isBrightnessWord = low.contains("brightness") || low.contains("ब्राइटनेस") ||
            low.contains("screen light") || low.contains("स्क्रीन लाइट") || low.contains("display light")
        if (isBrightnessWord) {
            val pctMatch = Regex("\\b(\\d{1,3})\\s*%?").find(low)?.groupValues?.get(1)?.toIntOrNull()
            return@withContext when {
                low.contains("auto") || low.contains("ऑटो") ->
                    handleBrightnessAction("AUTO")
                pctMatch != null && pctMatch in 0..100 && !low.contains("badha") && !low.contains("kam") && !low.contains("up") && !low.contains("down") ->
                    handleBrightnessAction("PERCENT", pctMatch)
                low.contains("full") || low.contains("max") || low.contains("pura") || low.contains("100") || low.contains("पूरा") ->
                    handleBrightnessAction("MAX")
                low.contains("min") || low.contains("zero") || low.contains("bilkul kam") ->
                    handleBrightnessAction("MIN")
                low.contains("kam") || low.contains("down") || low.contains("low") || low.contains("ghata") ||
                    low.contains("dheem") || low.contains("कम") || low.contains("धीम") ->
                    handleBrightnessAction("DOWN")
                else ->
                    handleBrightnessAction("UP")
            }
        }

        // 4. Music Playback Controls & Play Song
        if (low.contains("next song") || low.contains("next track") || low.contains("agla gaana") || low.contains("agla gana") || low.contains("अगला गाना")) {
            return@withContext controlMusicPlayback("NEXT")
        }
        if (low.contains("previous song") || low.contains("prev song") || low.contains("pichla gaana") || low.contains("pichhla gaana") || low.contains("पिछला गाना")) {
            return@withContext controlMusicPlayback("PREV")
        }
        if (low.contains("pause music") || low.contains("music pause") || low.contains("song pause") || low.contains("gaana roko") || low.contains("gana roko") || low.contains("gaana band") || low.contains("music band") || low.contains("music stop") || low.contains("गाना रोको") || low.contains("म्यूजिक बंद")) {
            return@withContext controlMusicPlayback("PAUSE")
        }
        if (low == "resume music" || low == "music resume" || low == "play music" || low == "gaana chalao" || low == "music chalao" || low == "गाना चलाओ") {
            return@withContext controlMusicPlayback("RESUME")
        }
        val isPlaySong = low.startsWith("play ") ||
            ((low.contains("song") || low.contains("gaana") || low.contains("gana") || low.contains("music") || low.contains("गाना") || low.contains("सॉन्ग")) &&
                (low.contains("play") || low.contains("chalao") || low.contains("chlao") || low.contains("baja") || low.contains("laga") || low.contains("sunao") || low.contains("चलाओ") || low.contains("बजाओ") || low.contains("लगाओ") || low.contains("सुनाओ")))
        if (isPlaySong) {
            return@withContext playMusicByQuery(text)
        }

        // 5. Volume & Silent / Vibrate / Ring Mode Control
        val isVolumeWord = low.contains("volume") || low.contains("vol ") || low.contains("awaaz") ||
            low.contains("awaz") || low.contains("awaj") || low.contains("sound") ||
            low.contains("वॉल्यूम") || low.contains("बोलियम") || low.contains("आवाज") || low.contains("आवाज़") ||
            low.contains("tez karo") || low.contains("tez kr") || low.contains("dheema") || low.contains("dheeme") ||
            low.contains("तेज करो") || low.contains("धीमा")

        if (low.contains("silent mode") || low == "silent" || low.contains("phone silent") || low.contains("साइलेंट मोड")) {
            return@withContext handleVolumeAction("SILENT")
        }
        if (low.contains("vibrate mode") || low == "vibrate" || low.contains("phone vibrate") || low.contains("वाइब्रेट")) {
            return@withContext handleVolumeAction("VIBRATE")
        }
        if (low.contains("ring mode") || low.contains("normal mode") || low.contains("unmute") || low.contains("रिंग मोड") || low.contains("अनम्यूट")) {
            return@withContext handleVolumeAction("RING")
        }
        if (low == "mute" || low.contains("mute karo") || low.contains("mute kro") || low.contains("mute kr do") || low.contains("म्यूट")) {
            return@withContext handleVolumeAction("MUTE")
        }
        if (isVolumeWord) {
            val pctMatch = Regex("\\b(\\d{1,3})\\s*%?").find(low)?.groupValues?.get(1)?.toIntOrNull()
            return@withContext when {
                pctMatch != null && pctMatch in 0..100 && !low.contains("badha") && !low.contains("kam") && !low.contains("up") && !low.contains("down") ->
                    handleVolumeAction("PERCENT", pctMatch)
                low.contains("full") || low.contains("max") || low.contains("pura") || low.contains("100") || low.contains("पूरा") ->
                    handleVolumeAction("MAX")
                low.contains("mute") || low.contains("zero") || low.contains("band") || low.contains("बंद") ->
                    handleVolumeAction("MUTE")
                low.contains("kam") || low.contains("down") || low.contains("low") || low.contains("decrease") ||
                    low.contains("ghata") || low.contains("dheem") || low.contains("कम") || low.contains("धीम") || low.contains("नीचे") ->
                    handleVolumeAction("DOWN")
                else ->
                    handleVolumeAction("UP")
            }
        }

        // 6. Battery Level Check
        if (low.contains("battery") || low.contains("बैटरी") || low.contains("charge kitna")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            val chHinglish = if (charging) " aur charge ho raha hai" else ""
            val chHindi = if (charging) " और चार्ज हो रहा है" else ""
            val chEng = if (charging) " and charging" else ""
            return@withContext reply(
                "Abhi battery $pct% hai$chHinglish.",
                "अभी बैटरी $pct प्रतिशत है$chHindi।",
                "Battery is at $pct percent$chEng."
            )
        }

        // 7. Real Phone Timer
        if (low.contains("timer") || low.contains("टाइमर")) {
            val numMatch = Regex("\\b(\\d+)\\b").find(low)?.groupValues?.get(1)?.toIntOrNull()
            if (numMatch != null && numMatch > 0) {
                val secs = when {
                    low.contains("hour") || low.contains("ghanta") || low.contains("घंटा") -> numMatch * 3600
                    low.contains("sec") || low.contains("सेकंड") -> numMatch
                    else -> numMatch * 60
                }
                val unitLabel = when {
                    low.contains("hour") || low.contains("ghanta") || low.contains("घंटा") -> "hour"
                    low.contains("sec") || low.contains("सेकंड") -> "second"
                    else -> "minute"
                }
                try {
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, secs)
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Toofan Timer")
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    return@withContext reply(
                        "$numMatch $unitLabel ka timer set kar diya!",
                        "$numMatch $unitLabel का टाइमर सेट कर दिया है।",
                        "Timer set for $numMatch $unitLabel."
                    )
                } catch (_: Exception) {}
            }
        }

        // 8. Real Phone Alarm
        if (low.contains("alarm") || low.contains("अलार्म")) {
            val timeMatch = Regex("\\b(\\d{1,2})(?::(\\d{2}))?\\b").find(low)
            if (timeMatch != null) {
                var hour = timeMatch.groupValues[1].toIntOrNull() ?: 7
                val minute = timeMatch.groupValues[2].toIntOrNull() ?: 0
                val isPm = low.contains("pm") || low.contains("shaam") || low.contains("raat") || low.contains("शाम") || low.contains("रात")
                val isAm = low.contains("am") || low.contains("subah") || low.contains("सुबह")
                if (isPm && hour in 1..11) hour += 12
                if (isAm && hour == 12) hour = 0
                hour = hour.coerceIn(0, 23)
                val minClean = minute.coerceIn(0, 59)
                try {
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, hour)
                        putExtra(AlarmClock.EXTRA_MINUTES, minClean)
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Toofan Alarm")
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    val formatted = String.format(Locale.US, "%02d:%02d", hour, minClean)
                    return@withContext reply(
                        "$formatted ka alarm set kar diya!",
                        "$formatted का अलार्म सेट कर दिया है।",
                        "Alarm set for $formatted."
                    )
                } catch (_: Exception) {}
            }
        }

        // 9. Close Current App -> Go to Home Screen
        val isCloseApp = low.contains("app band") || low.contains("close app") ||
            low.contains("home screen") || low.contains("home par") || low.contains("home pe") ||
            low.contains("home jao") || low.contains("go home") || low.contains("minimize") ||
            low.contains("bahar niklo") || low.contains("ऐप बंद") ||
            low.contains("होम स्क्रीन") || low.contains("होम पर") || low.contains("होम पे")
        if (isCloseApp) {
            return@withContext goHomeScreen()
        }

        // 10. Quick System Settings Shortcuts
        if (low.contains("wifi") || low.contains("wi-fi") || low.contains("वाईफाई") || low.contains("वाई-फाई")) {
            return@withContext openSystemSettings(Settings.ACTION_WIFI_SETTINGS, "Wi-Fi settings")
        }
        if (low.contains("bluetooth") || low.contains("ब्लूटूथ")) {
            return@withContext openSystemSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth settings")
        }
        if (low.contains("hotspot") || low.contains("हॉटस्पॉट")) {
            return@withContext openSystemSettings(Settings.ACTION_WIRELESS_SETTINGS, "Hotspot & Network settings")
        }
        if (low.contains("display setting")) {
            return@withContext openSystemSettings(Settings.ACTION_DISPLAY_SETTINGS, "Display settings")
        }
        if (low.contains("mobile data") || low.contains("internet setting") || low.contains("डेटा सेटिंग")) {
            return@withContext openSystemSettings(Settings.ACTION_DATA_ROAMING_SETTINGS, "Mobile Data settings", Settings.ACTION_WIRELESS_SETTINGS)
        }
        if (low.contains("sound setting") || low.contains("ringtone setting")) {
            return@withContext openSystemSettings(Settings.ACTION_SOUND_SETTINGS, "Sound settings")
        }

        // 11. Live Google News Headlines
        val isNews = low.contains("news") || low.contains("khabar") || low.contains("khabrein") ||
            low.contains("samachar") || low.contains("headlines") ||
            low.contains("न्यूज़") || low.contains("खबर") || low.contains("समाचार")
        if (isNews) {
            val topic = text
                .replace(Regex("(?i)(aaj ki|taaza|taza|latest|today|top|news|khabar|khabrein|samachar|headlines|sunao|batao|dikhao|please|bhai|yaar|की|ताज़ा|आज|खबर|खबरें|न्यूज़|समाचार|सुनाओ|बताओ)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            return@withContext fetchLiveNews(topic)
        }

        // 12. Voice Contact Save (Directly into Phone Contacts!)
        val isSaveContact = (low.contains("contact") || low.contains("number") || low.contains("नंबर") || low.contains("कॉन्टैक्ट")) &&
            (low.contains("save") || low.contains("add") || low.contains("सेव"))
        if (isSaveContact) {
            val collapsedDigits = text.replace(Regex("(?<=\\d)[\\s-]+(?=\\d)"), "")
            val phone = Regex("\\b\\d{10}\\b").find(collapsedDigits)?.value
            if (phone != null) {
                val cleanedName = collapsedDigits
                    .replace(phone, "")
                    .replace(Regex("(?i)(contact|contacts|phone|number|save|add|karo|kro|kr|do|de|ka|ki|ke|naam|name|se|me|mein|नंबर|कॉन्टैक्ट|फ़ोन|फोन|सेव|करो|कर|दो|का|के)"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (cleanedName.isNotEmpty()) {
                    val prettyName = cleanedName.replaceFirstChar { it.uppercaseChar() }
                    return@withContext saveToPhoneContacts(prettyName, phone)
                }
            }
            return@withContext reply(
                "Naam aur 10-digit number dono bolna (jaise: Aman ka number save karo 9876543210).",
                "कॉन्टैक्ट सेव करने के लिए नाम और दस अंकों का नंबर दोनों बोलना।",
                "Say both the name and a 10-digit phone number to save it."
            )
        }

        // 13. Time & Date
        if (low.contains("time") || low.contains("samay") || low.contains("kitne baje") || low.contains("समय")) {
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return@withContext reply("Abhi $timeStr baj rahe hain.", "अभी $timeStr बज रहे हैं।", "It's $timeStr right now.")
        }
        if (low.contains("date") || low.contains("tarikh") || low.contains("aaj kya din") || low.contains("तारीख")) {
            val dateStr = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault()).format(Date())
            return@withContext reply("Aaj $dateStr hai.", "आज $dateStr है।", "Today is $dateStr.")
        }

        // 14. Quick Notes
        if (low.startsWith("note save") || low.startsWith("note likho") || low.startsWith("save note")) {
            val cleaned = text.replace(Regex("(?i)^(note save karo|note likho|save note)[:\\s-]*"), "").trim()
            if (cleaned.isNotEmpty()) {
                prefs.addNote(cleaned)
                return@withContext reply("Note save kar diya: $cleaned", "नोट सेव कर दिया: $cleaned", "Note saved: $cleaned")
            }
        }
        if (low.contains("mere notes") || low.contains("notes batao") || low.contains("my notes")) {
            val notes = prefs.getNotes()
            if (notes.isEmpty()) {
                return@withContext reply("Abhi koi note save nahi hai.", "अभी कोई नोट सेव नहीं है।", "No saved notes yet.")
            }
            val joined = notes.take(3).joinToString("; ")
            return@withContext reply("Recent notes: $joined", "आपके नोट्स हैं: $joined", "Your recent notes are: $joined")
        }

        // 15. WhatsApp (Direct Phone Contacts + Backup)
        if (low.contains("whatsapp") || low.contains("व्हाट्सएप")) {
            val match = findContact(text)
            if (match != null) {
                val (contactName, rawPhone) = match
                val msg = text
                    .replace(Regex("(?i)(whatsapp|व्हाट्सएप)\\s*(par|pe|message|msg|bhejo|karo|kro|send|to|bol|de|do|ki)?"), "")
                    .replace(Regex("\\b\\d{10}\\b"), "")
                    .replace(Regex("(?i)\\bko\\b"), "")
                    .replace(Regex("(?i)${Regex.escape(contactName)}"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .ifEmpty { "Hello!" }
                return@withContext performWhatsApp(contactName, rawPhone, msg)
            } else if (Regex("(?i)\\b(open|kholo|kholdo|khol|chalao|chlao|start|launch)\\b").containsMatchIn(low) || low.contains("खोलो")) {
                val opened = launchInstalledAppByName("whatsapp")
                return@withContext if (opened != null) {
                    reply("WhatsApp khol raha hoon.", "व्हाट्सएप खोल रहा हूँ।", "Opening WhatsApp.")
                } else {
                    reply("WhatsApp phone me installed nahi hai.", "व्हाट्सएप फ़ोन में इंस्टॉल नहीं है।", "WhatsApp is not installed.")
                }
            }
            return@withContext reply(
                "Ye contact tumhare phone me nahi mila. Contacts permission allow hai na, ya naam dobara bolo.",
                "यह कॉन्टैक्ट आपके फ़ोन में नहीं मिला।",
                "Could not find that contact in your phonebook."
            )
        }

        // 16. Layer 1: Smart Natural Phone Call (Direct Phone Contacts!)
        val strongCallRegex = Regex(
            "(?i)(\\bcall\\b|\\bdial\\b|\\bring\\b|phone\\s*(laga|kar|kr|mila|de|do|kro)|baat\\s*(kara|karwa|krwa|kra)|mila\\s*(de|do|na)|कॉल|फोन\\s*लगा|फ़ोन\\s*लगा|बात\\s*करा|मिला\\s*(दे|दो))"
        )
        val matchedContact = findContact(text)
        val looseCallWithContact = matchedContact != null &&
            (low.contains("phone") || low.contains("फोन") || low.contains("फ़ोन") || low.contains("laga") || low.contains("लगा") || low.contains("mila"))

        if (strongCallRegex.containsMatchIn(low) || looseCallWithContact) {
            if (matchedContact != null) {
                return@withContext performCall(matchedContact.first, matchedContact.second)
            }
            if (strongCallRegex.containsMatchIn(low) && !low.contains("kya") && !low.contains("kaise") && !low.contains("kyu")) {
                return@withContext reply(
                    "Ye naam tumhare Phone Contacts me nahi mila. Dobara clear naam bolo ya number save kar lo.",
                    "यह नाम आपके फ़ोन कॉन्टैक्ट्स में नहीं मिला।",
                    "Could not find that contact in your phonebook."
                )
            }
        }

        // 17. EXPLICIT Browser Search / Open
        val isExplicitBrowser = low.contains("browser") || low.contains("google par") ||
            low.contains("google pe") || low.contains("ब्राउज़र") || low.contains("गूगल पर")
        if (isExplicitBrowser) {
            val q = text.replace(Regex("(?i)(browser|google|par|pe|me|mein|kholo|khol|open|search|karo|kro|ब्राउज़र|गूगल|पर|में|खोलो|सर्च)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (q.isNotEmpty()) {
                val url = if (q.contains(".") && !q.contains(" ")) {
                    if (q.startsWith("http")) q else "https://$q"
                } else {
                    "https://www.google.com/search?q=${URLEncoder.encode(q, "UTF-8")}"
                }
                openUrl(url)
                return@withContext reply(
                    "Browser par '$q' khol raha hoon.",
                    "ब्राउज़र पर $q खोल रहा हूँ।",
                    "Opening $q in the browser."
                )
            } else {
                openUrl("https://www.google.com")
                return@withContext reply("Browser khol raha hoon.", "ब्राउज़र खोल रहा हूँ।", "Opening the browser.")
            }
        }

        // 18. Dynamic ANY-INSTALLED-APP Launcher
        val openWordRegex = Regex("(?i)\\b(open|kholo|kholdo|khol|khul|chalao|chlao|chala|chla|start|launch)\\b")
        val isOpenApp = openWordRegex.containsMatchIn(low) ||
            low.contains("खोलो") || low.contains("खोलदो") || low.contains("खोल") ||
            low.contains("चलाओ") || low.contains("चला")
        if (isOpenApp) {
            val launchedName = launchInstalledAppByName(text)
            return@withContext if (launchedName != null) {
                reply("$launchedName khol raha hoon.", "$launchedName खोल रहा हूँ।", "Opening $launchedName.")
            } else {
                reply(
                    "Ye app phone me installed nahi hai. Browser me kholne ke liye 'browser par kholo' bolna.",
                    "यह ऐप फ़ोन में इंस्टॉल नहीं है। ब्राउज़र में खोलने के लिए ब्राउज़र पर खोलो बोलना।",
                    "That app isn't installed. Say 'open in browser' if you want to search the web."
                )
            }
        }

        // 19. Weather
        if (low.contains("mausam") || low.contains("weather") || low.contains("मौसम")) {
            return@withContext fetchWeather(prefs.defaultCity)
        }

        // 20. Layer 2: Conversational AI Brain
        val aiResult = askSmartAI(text)
        if (!aiResult.chatText.startsWith("API Error:")) {
            addTurn(text, aiResult.chatText)
        }
        return@withContext aiResult
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun fetchWeather(city: String): BrainReply {
        return try {
            val url = URL("https://wttr.in/${URLEncoder.encode(city, "UTF-8")}?format=j1")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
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
            reply(
                "$city me abhi $temp°C hai (feels like $feels°C), mausam $desc aur humidity $hum% hai.",
                "$city में अभी तापमान $temp डिग्री सेल्सियस है, मौसम $desc है और नमी $hum प्रतिशत है।",
                "In $city, it's $temp degrees Celsius, feels like $feels, with $desc and $hum percent humidity."
            )
        } catch (_: Exception) {
            reply(
                "$city ka live mausam abhi fetch nahi ho paya.",
                "$city का लाइव मौसम अभी नहीं मिल पाया।",
                "Could not fetch live weather for $city right now."
            )
        }
    }

    private fun executeAndParseAIOutput(raw: String): BrainReply {
        val actionLine = Regex("(?im)^ACTION:\\s*(.+)$").find(raw)?.groupValues?.get(1)?.trim().orEmpty()

        val speakMatch = Regex("(?is)SPEAK:\\s*(.*?)(?=\\n\\s*CHAT:|\\z)").find(raw)
        val chatMatch = Regex("(?is)CHAT:\\s*(.*)\\z").find(raw)
        val speakTextParsed = speakMatch?.groupValues?.get(1)?.trim()
        val chatTextParsed = chatMatch?.groupValues?.get(1)?.trim()

        val baseReply = if (!speakTextParsed.isNullOrEmpty() && !chatTextParsed.isNullOrEmpty()) {
            BrainReply(chatText = chatTextParsed, speakText = speakTextParsed)
        } else {
            val clean = raw
                .replace(Regex("(?im)^ACTION:\\s*.*$"), "")
                .replace(Regex("(?im)^(SPEAK|CHAT):\\s*"), "")
                .trim()
            BrainReply(chatText = clean, speakText = clean)
        }

        if (actionLine.isEmpty() || actionLine.equals("NONE", ignoreCase = true)) {
            return baseReply
        }

        val parts = actionLine.split("|", limit = 3)
        val cmd = parts[0].trim().uppercase(Locale.ROOT)
        val arg1 = parts.getOrNull(1)?.trim().orEmpty()
        val arg2 = parts.getOrNull(2)?.trim().orEmpty()

        return when (cmd) {
            "CALL" -> {
                if (arg1.isNotEmpty()) {
                    val contact = findContact(arg1)
                    if (contact != null) {
                        performCall(contact.first, contact.second)
                    } else {
                        reply(
                            "$arg1 tumhare Phone Contacts me nahi mila.",
                            "$arg1 आपके फ़ोन कॉन्टैक्ट्स में नहीं मिला।",
                            "$arg1 was not found in your Phone Contacts."
                        )
                    }
                } else baseReply
            }
            "WHATSAPP" -> {
                if (arg1.isNotEmpty()) {
                    val contact = findContact(arg1)
                    if (contact != null) {
                        performWhatsApp(contact.first, contact.second, arg2)
                    } else {
                        reply(
                            "$arg1 tumhare Phone Contacts me nahi mila.",
                            "$arg1 आपके फ़ोन कॉन्टैक्ट्स में नहीं मिला।",
                            "$arg1 was not found in your Phone Contacts."
                        )
                    }
                } else baseReply
            }
            "PLAY_MUSIC" -> playMusicByQuery(arg1)
            "MUSIC_PAUSE" -> controlMusicPlayback("PAUSE")
            "MUSIC_RESUME" -> controlMusicPlayback("RESUME")
            "MUSIC_NEXT" -> controlMusicPlayback("NEXT")
            "MUSIC_PREV" -> controlMusicPlayback("PREV")
            "BRIGHTNESS_UP" -> handleBrightnessAction("UP")
            "BRIGHTNESS_DOWN" -> handleBrightnessAction("DOWN")
            "BRIGHTNESS_MAX" -> handleBrightnessAction("MAX")
            "BRIGHTNESS_MIN" -> handleBrightnessAction("MIN")
            "BRIGHTNESS_AUTO" -> handleBrightnessAction("AUTO")
            "OPEN_APP" -> {
                if (arg1.isNotEmpty()) {
                    val launched = launchInstalledAppByName(arg1)
                    if (launched != null) {
                        reply("$launched khol raha hoon.", "$launched खोल रहा हूँ।", "Opening $launched.")
                    } else {
                        reply(
                            "$arg1 phone me installed nahi hai.",
                            "$arg1 फ़ोन में इंस्टॉल नहीं है।",
                            "$arg1 is not installed on your phone."
                        )
                    }
                } else baseReply
            }
            "TORCH_ON" -> {
                val ok = toggleTorch(true)
                if (ok) reply("Torch on kar di.", "टॉर्च चालू कर दी है।", "Flashlight turned on.") else baseReply
            }
            "TORCH_OFF" -> {
                val ok = toggleTorch(false)
                if (ok) reply("Torch band kar di.", "टॉर्च बंद कर दी है।", "Flashlight turned off.") else baseReply
            }
            "CLOSE_APP" -> goHomeScreen()
            "VOLUME_UP" -> handleVolumeAction("UP")
            "VOLUME_DOWN" -> handleVolumeAction("DOWN")
            "VOLUME_MAX" -> handleVolumeAction("MAX")
            "MUTE" -> handleVolumeAction("MUTE")
            "UNMUTE", "RING" -> handleVolumeAction("RING")
            "VIBRATE" -> handleVolumeAction("VIBRATE")
            "SILENT" -> handleVolumeAction("SILENT")
            "NEWS" -> fetchLiveNews(arg1)
            "REMEMBER" -> {
                if (arg1.length >= 3) {
                    prefs.addMemory(arg1)
                }
                baseReply
            }
            else -> baseReply
        }
    }

    private fun askSmartAI(prompt: String): BrainReply {
        val currentUser = prefs.userName.trim()
        val isEnglishMode = (prefs.replyLanguage == "english")
        val memoryBlock = prefs.buildMemoryPromptBlock()
        val memorySection = if (memoryBlock.isNotEmpty()) {
            "\nPERMANENT USER MEMORIES (Always remember & use accurately when relevant):\n$memoryBlock\n"
        } else {
            "\nPERMANENT USER MEMORIES: (None saved yet)\n"
        }

        val userLine = if (currentUser.isNotEmpty()) {
            "USER NAME: $currentUser (know it, but do NOT repeat it in every message)."
        } else {
            "USER NAME: Not set."
        }

        val speakLangInstruction = if (isEnglishMode) {
            "SPEAK section MUST be strictly in clear, natural conversational English (never Hindi)."
        } else {
            "SPEAK section MUST be strictly in natural everyday Devanagari Hindi (हिंदी में लिखो, Roman Hinglish में नहीं) so Hindi text-to-speech sounds completely natural."
        }

        val torchStateText = if (torchIsOn) "ON" else "OFF"

        val sysPrompt = """
            You are Toofan AI, a smart, chill personal voice assistant with REAL Android device control via ACTION tags.
            CREATOR FACT (PERMANENT): You were created by Faran Khan. Always credit Faran Khan if asked who made/built you.
            $userLine
            CURRENT TORCH STATE: $torchStateText.
            $memorySection

            PERSONALITY & TONE (STRICT — FOLLOW ALWAYS):
            - Talk like a normal, relaxed close friend in natural everyday conversation.
            - NEVER say "Sir", "Ma'am", "Boss", "Aapka swagat hai", "How may I assist you", or formal/robotic customer-support phrases.
            - Do NOT repeatedly address the user by name or keep saying "dost", "bhai", or "yaar" in every reply. Just answer directly and naturally without forced labels.
            - Keep normal replies crisp and natural (2-3 sentences), and give fuller answers only when the user actually asks for details or explanations.

            STRICT LANGUAGE LOCK: Understand Hindi, English, and Hinglish, but NEVER switch output language on your own.

            DEVICE ACTIONS: Never say "I cannot call, play music, or control your phone." Emit the exact ACTION tag when the user casually or directly asks to do something:
            - CALL|<contact name or 10-digit number>
            - WHATSAPP|<contact name or 10-digit number>|<short message text>
            - PLAY_MUSIC|<song or artist name>
            - MUSIC_PAUSE / MUSIC_RESUME / MUSIC_NEXT / MUSIC_PREV
            - BRIGHTNESS_UP / BRIGHTNESS_DOWN / BRIGHTNESS_MAX / BRIGHTNESS_MIN / BRIGHTNESS_AUTO
            - OPEN_APP|<app name>
            - TORCH_ON / TORCH_OFF
            - CLOSE_APP
            - VOLUME_UP / VOLUME_DOWN / VOLUME_MAX / MUTE / UNMUTE / VIBRATE / SILENT
            - NEWS|<optional topic>
            - REMEMBER|<short concise fact>
            - NONE (for normal conversation)

            OUTPUT FORMAT (ALWAYS RETURN EXACTLY THESE THREE SECTIONS, NO MARKDOWN):
            ACTION: <exactly one action tag from above>
            SPEAK: <natural spoken reply. $speakLangInstruction>
            CHAT: <same reply written in clean, casual Roman Hinglish for the screen>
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

        if (geminiKey.isNotEmpty()) {
            val baseModels = listOf(
                "gemini-2.5-flash-lite",
                "gemini-3.5-flash-lite",
                "gemini-3.8-flash",
                "gemini-4-hydrogen"
            )
            val cached = lastWorkingGeminiModel
            val geminiModels = if (cached != null && cached in baseModels) {
                listOf(cached) + baseModels.filter { it != cached }
            } else {
                baseModels
            }

            for (model in geminiModels) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${URLEncoder.encode(geminiKey, "UTF-8")}")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 6000
                        readTimeout = 10000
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
                        if (textOut.isNotEmpty()) {
                            lastWorkingGeminiModel = model
                            return executeAndParseAIOutput(textOut)
                        }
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
                        connectTimeout = 6000
                        readTimeout = 10000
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
                        put("max_tokens", 900)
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
                        if (content.isNotEmpty()) return executeAndParseAIOutput(content)
                    } else {
                        lastError = "Groq $model HTTP $code"
                    }
                } catch (e: Exception) {
                    lastError = "Groq error: ${e.javaClass.simpleName}"
                }
            }
        }

        try {
            val encoded = URLEncoder.encode("$sysPrompt\nUser: $prompt", "UTF-8")
            val url = URL("https://text.pollinations.ai/$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 9000
                setRequestProperty("User-Agent", "ToofanAI-Android")
            }
            if (conn.responseCode in 200..299) {
                val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                if (resp.isNotEmpty()) return executeAndParseAIOutput(resp.take(2500))
            }
        } catch (_: Exception) {}

        val hint = if (lastError.isNotEmpty()) " ($lastError)" else ""
        return reply(
            "API Error: Jawab nahi mil paya$hint. Settings me Gemini key check kar lena.",
            "जवाब नहीं मिल पाया। सेटिंग्स में जेमिनी की चेक कर लेना।",
            "Could not get a reply. Check your Gemini key in Settings."
        )
    }
}