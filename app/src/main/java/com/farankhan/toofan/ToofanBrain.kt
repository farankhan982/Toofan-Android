package com.farankhan.toofan

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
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

    companion object {
        private val history = mutableListOf<Pair<String, String>>()

        @Volatile
        private var torchIsOn: Boolean = false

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

    private fun reply(hinglishChat: String, hindiSpeak: String, englishSpeak: String): BrainReply {
        val speak = if (prefs.replyLanguage == "english") englishSpeak else hindiSpeak
        return BrainReply(chatText = hinglishChat, speakText = speak)
    }

    private fun findPrivateContact(rawText: String): Pair<String, String>? {
        val low = rawText.lowercase(Locale.ROOT)
        val saved = prefs.getContacts()
        val matched = saved.entries.firstOrNull { low.contains(it.key.lowercase(Locale.ROOT)) }
        if (matched != null) return matched.key to matched.value

        val digitsOnly = rawText.replace(Regex("[\\s-]"), "")
        val numMatch = Regex("\\b\\d{10}\\b").find(digitsOnly)?.value
        if (numMatch != null) return numMatch to numMatch

        return null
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

    // Bulletproof Installed-App Launcher (case-insensitive, word-order free, NEVER opens browser!)
    private fun launchInstalledAppByName(rawQuery: String): String? {
        val cleaned = rawQuery.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?]+"), " ")
            .replace(
                Regex("(?i)\\b(open|kholo|khol|chalao|chala|start|launch|karo|kro|kr|kardo|krdo|do|please|pls|app|bhai|yaar|sir|toofan|tufan|mere|mera|phone|me|mein|par|pe|zara|ko)\\b"),
                " "
            )
            .replace(Regex("(जरा|खोलो|खोल|चलाओ|करो|ऐप|भाई|यार|दो)"), " ")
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

        // Pass 1: Known popular packages (100% instant & exact)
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

        // Pass 2: Full scan of ALL installed apps on the phone (case-insensitive)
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

    suspend fun processCommand(rawInput: String): BrainReply = withContext(Dispatchers.IO) {
        val text = rawInput.trim()
        if (text.isEmpty()) {
            return@withContext reply(
                "Kuch sunayi nahi diya, dobara boliye.",
                "कुछ सुनाई नहीं दिया, दोबारा बोलिए।",
                "I didn't catch that, please say it again."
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
                "Mujhe Faran Khan ne banaya hai! Unhone mujhe ek smart personal AI voice assistant ke taur par tayar kiya hai.",
                "मुझे फ़रान खान ने बनाया है! उन्होंने मुझे एक स्मार्ट पर्सनल ए आई वॉइस असिस्टेंट के तौर पर तैयार किया है।",
                "I was created by Faran Khan! He built me as a smart personal AI voice assistant."
            )
        }

        // 1. Torch / Flashlight Hardware Control (also handles follow-up "off kro" / "band karo"!)
        val isTorchWord = low.contains("torch") || low.contains("flashlight") || low.contains("flash light") || low.contains("टॉर्च") || low.contains("फ्लैश")
        val isBareOffFollowup = torchIsOn && (
            low == "off" || low == "off kro" || low == "off karo" || low == "turn off" ||
            low == "band" || low == "band kro" || low == "band karo" || low == "bujha do" ||
            low == "बंद करो" || low == "ऑफ करो"
        )
        if (isTorchWord || isBareOffFollowup) {
            val turnOff = low.contains("off") || low.contains("band") || low.contains("बंद") || low.contains("ऑफ") || low.contains("bujha")
            val ok = toggleTorch(!turnOff)
            return@withContext if (ok) {
                if (turnOff) {
                    reply("Torch band kar di hai.", "टॉर्च बंद कर दी है।", "Flashlight turned off.")
                } else {
                    reply("Torch on kar di hai.", "टॉर्च चालू कर दी है।", "Flashlight turned on.")
                }
            } else {
                reply("Is phone par torch control nahi ho paya.", "इस फ़ोन पर टॉर्च कंट्रोल नहीं हो पाया।", "Could not control the flashlight on this device.")
            }
        }

        // 2. Battery Level Check
        if (low.contains("battery") || low.contains("बैटरी") || low.contains("charge kitna")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            val chHinglish = if (charging) " aur phone charge ho raha hai" else ""
            val chHindi = if (charging) " और फ़ोन चार्ज हो रहा है" else ""
            val chEng = if (charging) " and currently charging" else ""
            return@withContext reply(
                "Abhi battery $pct% hai$chHinglish.",
                "अभी बैटरी $pct प्रतिशत है$chHindi।",
                "Battery is currently at $pct percent$chEng."
            )
        }

        // 3. Real Phone Timer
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
                        "$numMatch $unitLabel ka timer set kar diya hai!",
                        "$numMatch $unitLabel का टाइमर सेट कर दिया है।",
                        "Timer set for $numMatch $unitLabel."
                    )
                } catch (_: Exception) {}
            }
        }

        // 4. Real Phone Alarm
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
                        "$formatted ka alarm set kar diya hai!",
                        "$formatted का अलार्म सेट कर दिया है।",
                        "Alarm set for $formatted."
                    )
                } catch (_: Exception) {}
            }
        }

        // 5. Close Current App -> Go to Home Screen
        val isCloseApp = low.contains("app band") || low.contains("close app") ||
            low.contains("home screen") || low.contains("home par jao") ||
            low.contains("bahar niklo") || low.contains("ऐप बंद") || low.contains("होम स्क्रीन")
        if (isCloseApp) {
            try {
                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(homeIntent)
                return@withContext reply(
                    "App minimize karke Home Screen par le aaya hoon.",
                    "ऐप बंद करके होम स्क्रीन पर ले आया हूँ।",
                    "Returned to the home screen."
                )
            } catch (_: Exception) {}
        }

        // 6. Voice Contact Save
        val isSaveContact = (low.contains("contact") || low.contains("number") || low.contains("नंबर") || low.contains("कॉन्टैक्ट")) &&
            (low.contains("save") || low.contains("add") || low.contains("सेव"))
        if (isSaveContact) {
            val collapsedDigits = text.replace(Regex("(?<=\\d)[\\s-]+(?=\\d)"), "")
            val phone = Regex("\\b\\d{10}\\b").find(collapsedDigits)?.value
            if (phone != null) {
                val cleanedName = collapsedDigits
                    .replace(phone, "")
                    .replace(Regex("(?i)(contact|number|save|add|karo|kro|ka|ki|ke|naam|name|se|नंबर|कॉन्टैक्ट|सेव|करो|का)"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (cleanedName.isNotEmpty()) {
                    val prettyName = cleanedName.replaceFirstChar { it.uppercaseChar() }
                    prefs.saveContact(prettyName, phone)
                    return@withContext reply(
                        "Contact save kar diya: $prettyName ($phone). Ab aap seedha call ya WhatsApp bol sakte ho!",
                        "$prettyName का नंबर सेव कर दिया है। अब आप सीधा कॉल या व्हाट्सएप बोल सकते हैं।",
                        "Saved $prettyName's number. You can now call or WhatsApp them directly."
                    )
                }
            }
            return@withContext reply(
                "Contact save karne ke liye naam aur 10-digit number dono bolein (jaise: Contact save karo Rahul 9876543210).",
                "कॉन्टैक्ट सेव करने के लिए नाम और दस अंकों का नंबर दोनों बोलें।",
                "Please say both the contact name and a 10-digit phone number to save it."
            )
        }

        // 7. Time & Date
        if (low.contains("time") || low.contains("samay") || low.contains("kitne baje") || low.contains("समय")) {
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return@withContext reply("Abhi $timeStr baj rahe hain.", "अभी $timeStr बज रहे हैं।", "The current time is $timeStr.")
        }
        if (low.contains("date") || low.contains("tarikh") || low.contains("aaj kya din") || low.contains("तारीख")) {
            val dateStr = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault()).format(Date())
            return@withContext reply("Aaj $dateStr hai.", "आज $dateStr है।", "Today is $dateStr.")
        }

        // 8. Notes
        if (low.startsWith("note save") || low.startsWith("note likho") || low.contains("yaad rakhna") || low.startsWith("save note")) {
            val cleaned = text.replace(Regex("(?i)^(note save karo|note likho|save note|yaad rakhna)[:\\s-]*"), "").trim()
            if (cleaned.isNotEmpty()) {
                prefs.addNote(cleaned)
                return@withContext reply("Note save kar diya: $cleaned", "नोट सेव कर दिया गया है: $cleaned", "Note saved: $cleaned")
            }
        }
        if (low.contains("mere notes") || low.contains("notes batao") || low.contains("my notes")) {
            val notes = prefs.getNotes()
            if (notes.isEmpty()) {
                return@withContext reply("Abhi koi note save nahi hai.", "अभी कोई नोट सेव नहीं है।", "You don't have any saved notes yet.")
            }
            val joined = notes.take(3).joinToString("; ")
            return@withContext reply("Aapke recent notes: $joined", "आपके हाल के नोट्स हैं: $joined", "Your recent notes are: $joined")
        }

        // 9. WhatsApp (ONLY Private Saved Contacts or Open App)
        if (low.contains("whatsapp") || low.contains("व्हाट्सएप")) {
            val match = findPrivateContact(text)
            if (match != null) {
                val (contactName, rawPhone) = match
                val digits = rawPhone.replace(Regex("\\D"), "")
                val waPhone = if (digits.length == 10) "91$digits" else digits
                var msg = text
                    .replace(Regex("(?i)(whatsapp|व्हाट्सएप)\\s*(par|pe|message|msg|bhejo|karo|kro|send|to)?"), "")
                    .replace(Regex("\\b\\d{10}\\b"), "")
                    .replace(Regex("(?i)\\bko\\b"), "")
                    .replace(Regex("(?i)${Regex.escape(contactName)}"), "")
                    .trim()
                    .ifEmpty { "Hello!" }

                openUrl("https://wa.me/$waPhone?text=${URLEncoder.encode(msg, "UTF-8")}")
                return@withContext reply(
                    "$contactName ke liye WhatsApp khol diya hai.",
                    "$contactName के लिए व्हाट्सएप खोल दिया है।",
                    "Opening WhatsApp for $contactName."
                )
            } else if (Regex("(?i)\\b(open|kholo|khol|chalao|start|launch)\\b").containsMatchIn(low) || low.contains("खोलो")) {
                val opened = launchInstalledAppByName("whatsapp")
                return@withContext if (opened != null) {
                    reply("WhatsApp khol raha hoon.", "व्हाट्सएप खोल रहा हूँ।", "Opening WhatsApp.")
                } else {
                    reply("WhatsApp aapke phone me installed nahi hai.", "व्हाट्सएप आपके फ़ोन में इंस्टॉल नहीं है।", "WhatsApp is not installed on your phone.")
                }
            }
            return@withContext reply(
                "Ye number aapke Toofan Contacts me save nahi hai. Pehle bolo 'Contact save karo [Naam] [Number]'.",
                "यह नंबर आपके तूफ़ान कॉन्टैक्ट्स में सेव नहीं है। पहले कॉन्टैक्ट सेव करें।",
                "This contact is not saved in Toofan yet. Please save the contact first."
            )
        }

        // 10. DIRECT Phone Call
        val isCallIntent = low.contains("call lagao") || low.contains("call karo") || low.contains("call kro") ||
            low.startsWith("call ") || low.contains("phone lagao") ||
            low.contains("कॉल लगाओ") || low.contains("कॉल करो") || low.contains("फोन लगाओ")

        if (isCallIntent) {
            val match = findPrivateContact(text)
            if (match != null) {
                val (contactName, rawPhone) = match
                val cleanNum = rawPhone.replace(Regex("[^+\\d]"), "")
                val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
                val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
                try {
                    val intent = Intent(action, Uri.parse("tel:$cleanNum")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    return@withContext if (hasCallPerm) {
                        reply("$contactName ko direct call laga raha hoon.", "$contactName को कॉल लगा रहा हूँ।", "Calling $contactName now.")
                    } else {
                        reply(
                            "$contactName ka dialer khol diya hai. Direct call ke liye Phone permission allow karein.",
                            "$contactName का डायलर खोला है। सीधी कॉल के लिए फ़ोन परमिशन दें।",
                            "Opening dialer for $contactName. Please allow Phone permission for direct calling."
                        )
                    }
                } catch (_: Exception) {}
            }
            return@withContext reply(
                "Ye contact Toofan me saved nahi hai. Bolo 'Contact save karo [Naam] [Number]' ya Contacts me add karo.",
                "यह कॉन्टैक्ट तूफ़ान में सेव नहीं है। पहले कॉन्टैक्ट सेव करें।",
                "That contact is not saved in Toofan. Please save it first."
            )
        }

        // 11. EXPLICIT Browser Search / Open (ONLY when user says "browser" or "google par")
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

        // 12. Dynamic ANY-INSTALLED-APP Launcher (Matches word ANYWHERE, case-insensitive, NEVER opens browser!)
        val openWordRegex = Regex("(?i)\\b(open|kholo|khol|chalao|chala|start|launch)\\b")
        val isOpenApp = openWordRegex.containsMatchIn(low) ||
            low.contains("खोलो") || low.contains("खोल") || low.contains("चलाओ")
        if (isOpenApp) {
            val launchedName = launchInstalledAppByName(text)
            return@withContext if (launchedName != null) {
                reply("$launchedName khol raha hoon.", "$launchedName खोल रहा हूँ।", "Opening $launchedName.")
            } else {
                reply(
                    "Ye app aapke phone me download nahi hai. Browser me kholne ke liye 'browser par kholo' bolein.",
                    "यह ऐप आपके फ़ोन में इंस्टॉल नहीं है। ब्राउज़र में खोलने के लिए ब्राउज़र पर खोलो बोलें।",
                    "That app is not installed on your phone. Say 'open in browser' if you want to search the web."
                )
            }
        }

        // 13. Weather
        if (low.contains("mausam") || low.contains("weather") || low.contains("मौसम")) {
            return@withContext fetchWeather(prefs.defaultCity)
        }

        // 14. Conversational AI Brain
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
            reply(
                "$city me abhi $temp°C hai (feels like $feels°C), mausam $desc aur humidity $hum% hai.",
                "$city में अभी तापमान $temp डिग्री सेल्सियस है, मौसम $desc है और नमी $hum प्रतिशत है।",
                "In $city, it is currently $temp degrees Celsius, feels like $feels degrees, with $desc and $hum percent humidity."
            )
        } catch (_: Exception) {
            reply(
                "$city ka live mausam abhi fetch nahi ho paya.",
                "$city का लाइव मौसम अभी नहीं मिल पाया।",
                "Could not fetch live weather for $city right now."
            )
        }
    }

    private fun parseDualOutput(raw: String): BrainReply {
        val speakLine = Regex("(?im)^SPEAK:\\s*(.+)$").find(raw)?.groupValues?.get(1)?.trim()
        val chatLine = Regex("(?im)^CHAT:\\s*(.+)$").find(raw)?.groupValues?.get(1)?.trim()
        return if (!speakLine.isNullOrEmpty() && !chatLine.isNullOrEmpty()) {
            BrainReply(chatText = chatLine, speakText = speakLine)
        } else {
            val clean = raw.replace(Regex("(?im)^(SPEAK|CHAT):\\s*"), "").trim()
            BrainReply(chatText = clean, speakText = clean)
        }
    }

    private fun askSmartAI(prompt: String): BrainReply {
        val currentUser = prefs.userName.ifEmpty { "Dost" }
        val isEnglishMode = (prefs.replyLanguage == "english")

        val speakLangInstruction = if (isEnglishMode) {
            "SPEAK line MUST be strictly in clear, natural English (never Hindi)."
        } else {
            "SPEAK line MUST be strictly in clean, natural Devanagari Hindi script (हिंदी में लिखो, Roman Hinglish में नहीं) so Hindi text-to-speech pronounces it perfectly."
        }

        val sysPrompt = """
            You are Toofan AI, a smart, warm, and friendly personal voice assistant.
            CREATOR FACT (PERMANENT): You were created by Faran Khan. Always credit Faran Khan if asked who made/built you.
            CURRENT USER: You are talking to $currentUser.
            STRICT LANGUAGE LOCK: Understand Hindi, English, and Hinglish, but NEVER switch language on your own.
            OUTPUT FORMAT (ALWAYS RETURN EXACTLY TWO LINES, NO MARKDOWN):
            SPEAK: <2-3 natural spoken sentences. $speakLangInstruction>
            CHAT: <exact same reply written in clean, easy-to-read Roman Hinglish for the screen>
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
                        if (textOut.isNotEmpty()) return parseDualOutput(textOut)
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
                        put("max_tokens", 280)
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
                        if (content.isNotEmpty()) return parseDualOutput(content)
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
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("User-Agent", "ToofanAI-Android")
            }
            if (conn.responseCode in 200..299) {
                val resp = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }.trim()
                if (resp.isNotEmpty()) return parseDualOutput(resp.take(500))
            }
        } catch (_: Exception) {}

        val hint = if (lastError.isNotEmpty()) " ($lastError)" else ""
        return reply(
            "API Error: Jawab nahi mil paya$hint. Settings me Gemini key check karein.",
            "जवाब नहीं मिल पाया। कृपया सेटिंग्स में अपनी जेमिनी की चेक करें।",
            "Could not get a reply. Please check your Gemini key in Settings."
        )
    }
}