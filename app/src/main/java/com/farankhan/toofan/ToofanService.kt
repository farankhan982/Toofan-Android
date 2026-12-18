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
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

    // Auto-recovery watchdogs so Toofan NEVER freezes or stays silent
    private val speakingWatchdog = Runnable {
        if (!isDestroyed && isSpeaking) {
            finishSpeakingAndResume(500L)
        }
    }

    private val listeningWatchdog = Runnable {
        if (!isDestroyed && !isSpeaking && !isProcessingQuery && ToofanBus.isRunning) {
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
            ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.LISTENING)
            scheduleListening(300L)
            return START_STICKY
        }

        if (intent?.action == ACTION_TEXT_CMD) {
            val cmd = intent.getStringExtra(EXTRA_TEXT)?.trim().orEmpty()
            if (cmd.isNotEmpty()) {
                // Always interrupt any stuck/ongoing speech when user sends a typed command
                interruptSpeech()
                conversationActiveUntil = System.currentTimeMillis() + 25_000L
                handleUserQuery(cmd)
            }
            return START_STICKY
        }

        startForegroundSafely()
        ToofanBus.isRunning = true
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.STANDBY)
        notifyStatus("ACTIVE • SAY '${prefs.wakeWord.uppercase()}'")

        if (ttsReady && !startupSpoken) {
            speakStartupGreeting()
        } else if (startupSpoken && !isSpeaking && !isProcessingQuery) {
            scheduleListening(400L)
        }
        return START_STICKY
    }

    private fun interruptSpeech() {
        mainHandler.removeCallbacks(speakingWatchdog)
        try { tts?.stop() } catch (_: Exception) {}
        isSpeaking = false
        ToofanBus.isSpeaking = false
    }

    private fun finishSpeakingAndResume(delayMs: Long) {
        mainHandler.removeCallbacks(speakingWatchdog)
        isSpeaking = false
        ToofanBus.isSpeaking = false
        if (!isDestroyed && ToofanBus.isRunning) {
            if (conversationActiveUntil > 0L) {
                conversationActiveUntil = System.currentTimeMillis() + 25_000L
            }
            scheduleListening(delayMs)
        }
    }

    private fun speakStartupGreeting() {
        startupSpoken = true
        val chatMsg = ToofanCustomConfig.STARTUP_MESSAGE_CHAT
        val speakMsg = ToofanCustomConfig.STARTUP_MESSAGE_SPEAK
        if (speakMsg.isNotBlank()) {
            speak(chatMsg, speakMsg)
        } else {
            scheduleListening(400L)
        }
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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.setSpeechRate(1.0f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        isSpeaking = true
                        ToofanBus.isSpeaking = true
                        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.SPEAKING)
                    }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        finishSpeakingAndResume(450L)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        finishSpeakingAndResume(700L)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post {
                        finishSpeakingAndResume(700L)
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    mainHandler.post {
                        if (!interrupted) {
                            finishSpeakingAndResume(500L)
                        }
                    }
                }
            })
            ttsReady = true
            if (ToofanBus.isRunning && !startupSpoken) {
                speakStartupGreeting()
            }
        } else {
            ttsReady = false
            if (ToofanBus.isRunning) {
                scheduleListening(500L)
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
            .take(450)
    }

    private fun speak(chatText: String, speakText: String) {
        ToofanBus.onLog?.invoke("Toofan: $chatText")
        val clean = sanitizeForSpeech(speakText)
        if (!prefs.voiceReplyEnabled || !ttsReady || clean.isEmpty()) {
            finishSpeakingAndResume(600L)
            return
        }

        stopListening()
        mainHandler.removeCallbacks(speakingWatchdog)
        isSpeaking = true
        ToofanBus.isSpeaking = true
        notifyStatus("SPEAKING • TAP ORB TO STOP")
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.SPEAKING)

        // Strictly use the user's selected language (Hindi or English)
        val targetLocale = if (prefs.replyLanguage == "english") Locale("en", "IN") else Locale("hi", "IN")
        try {
            val res = tts?.setLanguage(targetLocale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.US)
            }
            val result = tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "toofan_${System.currentTimeMillis()}")
            if (result != TextToSpeech.SUCCESS) {
                finishSpeakingAndResume(600L)
                return
            }
            // Watchdog: if Android TTS drops onDone(), auto-recover mic so Toofan never stays silent
            val maxSpeakMs = (clean.length * 110L).coerceIn(6000L, 28000L)
            mainHandler.postDelayed(speakingWatchdog, maxSpeakMs)
        } catch (_: Exception) {
            finishSpeakingAndResume(600L)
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

    private fun stopListening() {
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(listeningWatchdog)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun isInConversation(): Boolean = System.currentTimeMillis() < conversationActiveUntil

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            notifyStatus("SPEECH RECOGNITION UNAVAILABLE")
            return
        }
        stopListening()

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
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
                        if (!isDestroyed && !isSpeaking && !isProcessingQuery && ToofanBus.isRunning) {
                            val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200L else 650L
                            scheduleListening(backoff)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        mainHandler.removeCallbacks(listeningWatchdog)
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val heard = matches?.firstOrNull()?.trim() ?: ""
                        if (heard.isNotEmpty()) {
                            processSpokenText(heard)
                        } else {
                            scheduleListening(600L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            speechRecognizer?.startListening(intent)
            // Watchdog: restart SpeechRecognizer if Android silently freezes it after ~20s
            mainHandler.postDelayed(listeningWatchdog, 20_000L)
        } catch (_: Exception) {
            scheduleListening(1200L)
        }
    }

    private fun processSpokenText(heard: String) {
        val low = heard.lowercase(Locale.ROOT)
        val wake = prefs.wakeWord.lowercase(Locale.ROOT)
        val wakeAliases = listOf(wake, "toofan", "tufan", "tu fan", "तूफान", "तूफ़ान")
        val matchedWake = wakeAliases.firstOrNull { low.contains(it) }

        if (isInConversation() && (low == "bye" || low.contains("sleep") || low.contains("chup ho ja") || low.contains("shant ho ja") || low.contains("बाय"))) {
            conversationActiveUntil = 0L
            ToofanBus.onLog?.invoke("You: $heard")
            val speakBye = if (prefs.replyLanguage == "english") {
                "Okay, going on standby. Just say Toofan whenever you need me."
            } else {
                "ठीक है, मैं स्टैंडबाय पर जा रहा हूँ। ज़रूरत हो तो तूफ़ान बोलना।"
            }
            speak("Theek hai, standby par ja raha hoon. Zaroorat ho toh Toofan bolna.", speakBye)
            return
        }

        if (isInConversation()) {
            val cleaned = if (matchedWake != null) {
                heard.replace(Regex("(?i)${Regex.escape(matchedWake)}"), "").trim().ifEmpty { heard }
            } else heard
            conversationActiveUntil = System.currentTimeMillis() + 25_000L
            handleUserQuery(cleaned)
            return
        }

        if (matchedWake != null) {
            conversationActiveUntil = System.currentTimeMillis() + 25_000L
            val cleaned = heard.replace(Regex("(?i)${Regex.escape(matchedWake)}"), "").trim()
            if (cleaned.length >= 2) {
                handleUserQuery(cleaned)
            } else {
                ToofanBus.onLog?.invoke("You: $heard")
                val name = prefs.userName
                val chatGreet = if (name.isNotEmpty()) "Ji $name, bataiye kya kaam hai?" else "Ji, bataiye kya kaam hai?"
                val speakGreet = if (prefs.replyLanguage == "english") {
                    if (name.isNotEmpty()) "Yes $name, how can I help you?" else "Yes, how can I help you?"
                } else {
                    if (name.isNotEmpty()) "जी $name, बताइए क्या काम है?" else "जी, बताइए क्या काम है?"
                }
                speak(chatGreet, speakGreet)
            }
        } else {
            scheduleListening(600L)
        }
    }

    private fun handleUserQuery(query: String) {
        ToofanBus.onLog?.invoke("You: $query")
        notifyStatus("THINKING...")
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.THINKING)
        stopListening()
        isProcessingQuery = true
        serviceScope.launch {
            try {
                val reply = brain.processCommand(query)
                isProcessingQuery = false
                speak(reply.chatText, reply.speakText)
            } catch (e: Exception) {
                isProcessingQuery = false
                val msg = "Ek chhoti dikkat aa gayi (${e.javaClass.simpleName}), dobara boliye."
                speak(msg, "एक छोटी दिक्कत आ गई, कृपया दोबारा बोलिए।")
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
        ToofanBus.onOrbState?.invoke(ToofanOrbView.OrbState.OFF)
        notifyStatus("STANDBY • TAP ORB TO START")
        stopListening()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}