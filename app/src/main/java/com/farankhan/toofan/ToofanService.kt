package com.farankhan.toofan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

object ToofanBus {
    var isRunning: Boolean = false
    var isSpeaking: Boolean = false
    var onStatus: ((String) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null
    var onOrbState: ((ToofanOrbView.OrbState) -> Unit)? = null
}

class ToofanService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val CHANNEL_ID = "toofan_bg_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.farankhan.toofan.STOP"
        const val ACTION_STOP_SPEAKING = "com.farankhan.toofan.STOP_SPEAKING"
        const val ACTION_TEXT_CMD = "com.farankhan.toofan.TEXT_CMD"
        const val EXTRA_TEXT = "extra_text"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: ToofanPrefs
    private lateinit var brain: ToofanBrain

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var startupSpoken = false
    private var isSpeaking = false
    private var isProcessingQuery = false
    private var conversationActiveUntil = 0L
    private var isDestroyed = false

    private var speechSessionId = 0L
    private var lastChunkUtteranceId: String? = null

    private val speakingWatchdog = Runnable {
        if (!isDestroyed && isSpeaking) {
            finishSpeakingAndResume(500L)
        }
    }

    private val startupMicFallback = Runnable {
        if (!isDestroyed && ToofanBus.isRunning && !isSpeaking && !isProcessingQuery) {
            startupSpoken = true
            conversationActiveUntil = System.currentTimeMillis() + 30_000L
            scheduleListening(150L)
        }
    }

    private val listeningWatchdog = Runnable {
        if (!isDestroyed && !isSpeaking && !isProcessingQuery && ToofanBus.isRunning) {
            destroyRecognizer()
            startListening()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = ToofanPrefs(this)
        brain = ToofanBrain(this)
        tts = TextToSpeech(this, this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP_SPEAKING) {
            interruptSpeech()
            conversationActiveUntil = System.currentTimeMillis() + 30_000L
            ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.LISTENING)
            scheduleListening(300L)
            return START_STICKY
        }

        if (intent?.action == ACTION_TEXT_CMD) {
            val cmd = intent.getStringExtra(EXTRA_TEXT)?.trim().orEmpty()
            if (cmd.isNotEmpty()) {
                interruptSpeech()
                conversationActiveUntil = System.currentTimeMillis() + 30_000L
                handleUserQuery(cmd)
            }
            return START_STICKY
        }

        startForegroundSafely()
        ToofanBus.isRunning = true
        conversationActiveUntil = System.currentTimeMillis() + 30_000L
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.LISTENING)
        notifyStatus("LISTENING • SPEAK DIRECTLY...")

        if (ttsReady && !startupSpoken) {
            speakStartupGreeting()
        } else if (startupSpoken && !isSpeaking && !isProcessingQuery) {
            scheduleListening(250L)
        } else {
            mainHandler.removeCallbacks(startupMicFallback)
            mainHandler.postDelayed(startupMicFallback, 2200L)
        }
        return START_STICKY
    }

    private fun interruptSpeech() {
        speechSessionId++
        lastChunkUtteranceId = null
        mainHandler.removeCallbacks(speakingWatchdog)
        try { tts?.stop() } catch (_: Exception) {}
        isSpeaking = false
        ToofanBus.isSpeaking = false
    }

    private fun finishSpeakingAndResume(delayMs: Long) {
        mainHandler.removeCallbacks(speakingWatchdog)
        lastChunkUtteranceId = null
        isSpeaking = false
        ToofanBus.isSpeaking = false
        if (!isDestroyed && ToofanBus.isRunning) {
            if (conversationActiveUntil > 0L) {
                conversationActiveUntil = System.currentTimeMillis() + 30_000L
            }
            scheduleListening(delayMs)
        }
    }

    private fun speakStartupGreeting() {
        mainHandler.removeCallbacks(startupMicFallback)
        startupSpoken = true
        conversationActiveUntil = System.currentTimeMillis() + 30_000L

        val isEnglish = prefs.replyLanguage == "english"
        val chatMsg = if (isEnglish) "Hey, what's up?" else ToofanCustomConfig.STARTUP_MESSAGE_CHAT
        val speakMsg = if (isEnglish) "Hey, what's up?" else ToofanCustomConfig.STARTUP_MESSAGE_SPEAK
        speak(chatMsg, speakMsg)
    }

    private fun startForegroundSafely() {
        val notification = buildNotification("Say '${prefs.wakeWord}' anytime...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Toofan Background Listener",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Lightweight background listening for wake word Toofan"
                setSound(null, null)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ToofanService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Toofan AI Active")
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_toofan)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun configureVoice(targetLocale: Locale) {
        val engine = tts ?: return
        val res = engine.setLanguage(targetLocale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale.US)
        }

        val wantFemale = prefs.voiceGender == "female"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val allVoices: Set<Voice> = engine.voices ?: emptySet()
                val langVoices = allVoices.filter {
                    it.locale.language.equals(targetLocale.language, ignoreCase = true)
                }

                val hints = if (wantFemale) {
                    if (targetLocale.language.equals("hi", ignoreCase = true)) {
                        listOf("hia", "hic", "cfn", "female")
                    } else {
                        listOf("ahp", "ena", "enc", "female")
                    }
                } else {
                    if (targetLocale.language.equals("hi", ignoreCase = true)) {
                        listOf("hid", "hie", "male")
                    } else {
                        listOf("end", "ene", "iom", "rjs", "tpd", "male")
                    }
                }

                val matched = langVoices
                    .filter { v ->
                        val n = v.name.lowercase(Locale.ROOT)
                        hints.any { hint -> n.contains(hint) }
                    }
                    .sortedWith(
                        compareByDescending<Voice> { it.locale.country.equals("IN", ignoreCase = true) }
                            .thenBy { it.isNetworkConnectionRequired }
                    )
                    .firstOrNull()

                if (matched != null) {
                    engine.voice = matched
                    engine.setPitch(if (wantFemale) 1.03f else 0.95f)
                    engine.setSpeechRate(1.0f)
                    return
                }
            } catch (_: Exception) {}
        }

        // Pitch fallback if device only has 1 voice pack installed
        engine.setPitch(if (wantFemale) 1.12f else 0.85f)
        engine.setSpeechRate(1.0f)
    }

    override fun onInit(status: Int) {
        mainHandler.removeCallbacks(startupMicFallback)
        if (status == TextToSpeech.SUCCESS) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        if (isDestroyed) return@post
                        isSpeaking = true
                        ToofanBus.isSpeaking = true
                        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.SPEAKING)
                        mainHandler.removeCallbacks(speakingWatchdog)
                        mainHandler.postDelayed(speakingWatchdog, 22_000L)
                    }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        if (isDestroyed) return@post
                        if (utteranceId == null || utteranceId == lastChunkUtteranceId) {
                            finishSpeakingAndResume(550L)
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        if (!isDestroyed && (utteranceId == null || utteranceId == lastChunkUtteranceId)) {
                            finishSpeakingAndResume(650L)
                        }
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post {
                        if (!isDestroyed && (utteranceId == null || utteranceId == lastChunkUtteranceId)) {
                            finishSpeakingAndResume(650L)
                        }
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    mainHandler.post {
                        if (!isDestroyed && !interrupted && (utteranceId == null || utteranceId == lastChunkUtteranceId)) {
                            finishSpeakingAndResume(550L)
                        }
                    }
                }
            })
            ttsReady = true
            val initialLocale = if (prefs.replyLanguage == "english") Locale("en", "IN") else Locale("hi", "IN")
            configureVoice(initialLocale)

            if (ToofanBus.isRunning && !startupSpoken) {
                speakStartupGreeting()
            } else if (ToofanBus.isRunning && !isSpeaking && !isProcessingQuery) {
                scheduleListening(300L)
            }
        } else {
            ttsReady = false
            if (ToofanBus.isRunning) {
                scheduleListening(350L)
            }
        }
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("[*_`#]"), "")
            .replace(Regex("\\bAPI\\b", RegexOption.IGNORE_CASE), "A P I")
            .replace(Regex("\\bAI\\b", RegexOption.IGNORE_CASE), "A I")
            .replace(Regex("\\bPDF\\b", RegexOption.IGNORE_CASE), "P D F")
            .replace(Regex("\\bOTP\\b", RegexOption.IGNORE_CASE), "O T P")
            .replace(Regex("\\bAPK\\b", RegexOption.IGNORE_CASE), "A P K")
            .replace(Regex("\\bURL\\b", RegexOption.IGNORE_CASE), "U R L")
            .replace(Regex("\\bCPU\\b", RegexOption.IGNORE_CASE), "C P U")
            .replace(Regex("\\bWiFi\\b", RegexOption.IGNORE_CASE), "Wi Fi")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun splitIntoSpeechChunks(text: String, maxChunkLen: Int = 260): List<String> {
        if (text.length <= maxChunkLen) return listOf(text)

        val sentences = text.split(Regex("(?<=[.।?!\\n])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (sentence in sentences) {
            if (sentence.length > maxChunkLen) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                val words = sentence.split(" ")
                val sub = StringBuilder()
                for (w in words) {
                    if (sub.length + w.length + 1 > maxChunkLen && sub.isNotEmpty()) {
                        chunks.add(sub.toString().trim())
                        sub.clear()
                    }
                    if (sub.isNotEmpty()) sub.append(' ')
                    sub.append(w)
                }
                if (sub.isNotEmpty()) chunks.add(sub.toString().trim())
            } else {
                if (current.length + sentence.length + 1 > maxChunkLen && current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(sentence)
            }
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
        }
        return if (chunks.isEmpty()) listOf(text) else chunks
    }

    private fun speak(chatText: String, speakText: String) {
        ToofanBus.onLog?.invoke("Toofan: $chatText")
        val clean = sanitizeForSpeech(speakText)
        if (!prefs.voiceReplyEnabled || !ttsReady || clean.isEmpty()) {
            finishSpeakingAndResume(450L)
            return
        }

        pauseListening()
        mainHandler.removeCallbacks(speakingWatchdog)
        speechSessionId++
        val sessionId = speechSessionId

        isSpeaking = true
        ToofanBus.isSpeaking = true
        notifyStatus("SPEAKING • TAP ORB TO STOP")
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.SPEAKING)

        val targetLocale = if (prefs.replyLanguage == "english") Locale("en", "IN") else Locale("hi", "IN")
        try {
            configureVoice(targetLocale)

            val chunks = splitIntoSpeechChunks(clean, 260)
            lastChunkUtteranceId = "toofan_${sessionId}_${chunks.lastIndex}"

            for ((idx, chunk) in chunks.withIndex()) {
                val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val uttId = "toofan_${sessionId}_$idx"
                val result = tts?.speak(chunk, queueMode, null, uttId)
                if (result != TextToSpeech.SUCCESS && idx == 0) {
                    finishSpeakingAndResume(500L)
                    return
                }
            }
            mainHandler.postDelayed(speakingWatchdog, 22_000L)
        } catch (_: Exception) {
            finishSpeakingAndResume(500L)
        }
    }

    private fun scheduleListening(delayMs: Long) {
        mainHandler.removeCallbacks(listenRunnable)
        if (!isDestroyed && !isSpeaking && !isProcessingQuery && ToofanBus.isRunning) {
            mainHandler.postDelayed(listenRunnable, delayMs)
        }
    }

    private val listenRunnable = Runnable {
        if (!isDestroyed && !isSpeaking && !isProcessingQuery && ToofanBus.isRunning) {
            startListening()
        }
    }

    private fun pauseListening() {
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(listeningWatchdog)
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
    }

    private fun destroyRecognizer() {
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(listeningWatchdog)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun isInConversation(): Boolean = System.currentTimeMillis() < conversationActiveUntil

    private fun ensureRecognizer(): SpeechRecognizer {
        speechRecognizer?.let { return it }
        return SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (isInConversation()) {
                        notifyStatus("LISTENING • SPEAK DIRECTLY...")
                        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.LISTENING)
                    } else {
                        notifyStatus("ACTIVE • SAY '${prefs.wakeWord.uppercase()}'")
                        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.STANDBY)
                    }
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    mainHandler.removeCallbacks(listeningWatchdog)
                    if (isDestroyed || isSpeaking || isProcessingQuery || !ToofanBus.isRunning) return

                    val fatalError = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                    if (fatalError) {
                        destroyRecognizer()
                        scheduleListening(1100L)
                    } else {
                        scheduleListening(450L)
                    }
                }

                override fun onResults(results: Bundle?) {
                    mainHandler.removeCallbacks(listeningWatchdog)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        .orEmpty()
                    if (matches.isNotEmpty()) {
                        processSpokenMatches(matches)
                    } else {
                        scheduleListening(450L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }.also { speechRecognizer = it }
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            notifyStatus("SPEECH RECOGNITION UNAVAILABLE")
            return
        }
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(listeningWatchdog)

        try {
            val recognizer = ensureRecognizer()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            recognizer.startListening(intent)
            mainHandler.postDelayed(listeningWatchdog, 20_000L)
        } catch (_: Exception) {
            destroyRecognizer()
            scheduleListening(1000L)
        }
    }

    private fun processSpokenMatches(matches: List<String>) {
        val wake = prefs.wakeWord.lowercase(Locale.ROOT)
        val wakeAliases = listOf(wake, "toofan", "tufan", "tu fan", "tofan", "तूफान", "तूफ़ान", "तुफान", "टूफान")

        var chosen = matches.first()
        var matchedWake: String? = null
        for (m in matches) {
            val lowM = m.lowercase(Locale.ROOT)
            val w = wakeAliases.firstOrNull { lowM.contains(it) }
            if (w != null) {
                chosen = m
                matchedWake = w
                break
            }
        }

        val heard = chosen
        val low = heard.lowercase(Locale.ROOT)

        if (isInConversation() && (low == "bye" || low.contains("sleep") || low.contains("chup ho ja") || low.contains("shant ho ja") || low.contains("बाय"))) {
            conversationActiveUntil = 0L
            ToofanBus.onLog?.invoke("You: $heard")
            val speakBye = if (prefs.replyLanguage == "english") {
                "Okay, going on standby. Just call me whenever you need anything."
            } else {
                "ठीक है, मैं स्टैंडबाय पर जा रहा हूँ। ज़रूरत हो तो बुला लेना।"
            }
            speak("Theek hai, standby par ja raha hoon. Zaroorat ho to bula lena.", speakBye)
            return
        }

        if (isInConversation()) {
            val cleaned = if (matchedWake != null) {
                heard.replace(Regex("(?i)${Regex.escape(matchedWake)}"), "").trim().ifEmpty { heard }
            } else heard
            conversationActiveUntil = System.currentTimeMillis() + 30_000L
            handleUserQuery(cleaned)
            return
        }

        if (matchedWake != null) {
            conversationActiveUntil = System.currentTimeMillis() + 30_000L
            val cleaned = heard.replace(Regex("(?i)${Regex.escape(matchedWake)}"), "").trim()
            if (cleaned.length >= 2) {
                handleUserQuery(cleaned)
            } else {
                ToofanBus.onLog?.invoke("You: $heard")
                val isEng = prefs.replyLanguage == "english"
                speak(
                    if (isEng) "Yeah, tell me?" else "Haan, bolo?",
                    if (isEng) "Yeah, tell me?" else "हाँ, बोलो?"
                )
            }
        } else {
            scheduleListening(450L)
        }
    }

    private fun handleUserQuery(query: String) {
        ToofanBus.onLog?.invoke("You: $query")
        notifyStatus("THINKING...")
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.THINKING)
        pauseListening()
        isProcessingQuery = true
        serviceScope.launch {
            try {
                val reply = withTimeoutOrNull(18_000L) {
                    brain.processCommand(query)
                } ?: BrainReply(
                    chatText = "Network thoda slow tha, ek baar dobara bolna.",
                    speakText = if (prefs.replyLanguage == "english") {
                        "The network was a bit slow, say that once more."
                    } else {
                        "नेटवर्क थोड़ा धीमा था, एक बार दोबारा बोलना।"
                    }
                )
                isProcessingQuery = false
                speak(reply.chatText, reply.speakText)
            } catch (e: Exception) {
                isProcessingQuery = false
                val msg = "Ek chhoti dikkat aa gayi (${e.javaClass.simpleName}), dobara bolna."
                speak(msg, "एक छोटी दिक्कत आ गई, दोबारा बोलना।")
            }
        }
    }

    private fun notifyStatus(text: String) {
        ToofanBus.onStatus?.invoke(text)
    }

    override fun onDestroy() {
        isDestroyed = true
        ToofanBus.isRunning = false
        ToofanBus.isSpeaking = false
        isProcessingQuery = false
        conversationActiveUntil = 0L
        mainHandler.removeCallbacks(speakingWatchdog)
        mainHandler.removeCallbacks(listeningWatchdog)
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(startupMicFallback)
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.OFF)
        notifyStatus("STANDBY • TAP ORB TO START")
        destroyRecognizer()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}