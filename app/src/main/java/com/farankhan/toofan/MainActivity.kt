package com.farankhan.toofan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ToofanPrefs
    private lateinit var brain: ToofanBrain
    private lateinit var orbView: ToofanOrbView
    private lateinit var tvStatus: TextView
    private lateinit var tvChatLog: TextView
    private lateinit var scrollChat: ScrollView
    private lateinit var chatDrawer: LinearLayout
    private lateinit var btnToggleService: Button
    private lateinit var btnToggleChat: Button
    private lateinit var etCommand: EditText

    private val permRequestCode = 2001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = ToofanPrefs(this)
        brain = ToofanBrain(this)

        orbView = findViewById(R.id.orbView)
        tvStatus = findViewById(R.id.tvStatus)
        tvChatLog = findViewById(R.id.tvChatLog)
        scrollChat = findViewById(R.id.scrollChat)
        chatDrawer = findViewById(R.id.chatDrawer)
        btnToggleService = findViewById(R.id.btnToggleService)
        btnToggleChat = findViewById(R.id.btnToggleChat)
        etCommand = findViewById(R.id.etCommand)

        val orbTapZone: View = findViewById(R.id.orbTapZone)
        val btnSend: Button = findViewById(R.id.btnSend)
        val btnSettings: Button = findViewById(R.id.btnSettings)
        val btnContacts: Button = findViewById(R.id.btnContacts)
        val btnBattery: Button = findViewById(R.id.btnBattery)
        val btnClearLog: Button = findViewById(R.id.btnClearLog)

        ToofanBus.onStatus = { status ->
            runOnUiThread {
                tvStatus.text = status
                syncToggleButton()
            }
        }
        ToofanBus.onLog = { line ->
            runOnUiThread {
                appendLog(line)
            }
        }
        ToofanBus.onOrbState = { orbState ->
            runOnUiThread {
                orbView.setOrbState(orbState)
            }
        }

        // Tap Golden Orb: if speaking -> stop speech; else start/stop listening!
        orbTapZone.setOnClickListener {
            if (ToofanBus.isSpeaking) {
                val stopSpeech = Intent(this, ToofanService::class.java).apply {
                    action = ToofanService.ACTION_STOP_SPEAKING
                }
                startService(stopSpeech)
            } else {
                toggleListening()
            }
        }

        btnToggleService.setOnClickListener { toggleListening() }

        btnToggleChat.setOnClickListener {
            if (chatDrawer.visibility == View.VISIBLE) {
                chatDrawer.visibility = View.GONE
                btnToggleChat.text = "Chat"
            } else {
                chatDrawer.visibility = View.VISIBLE
                btnToggleChat.text = "Hide Chat"
                scrollChat.post { scrollChat.fullScroll(View.FOCUS_DOWN) }
            }
        }

        btnSend.setOnClickListener {
            val cmd = etCommand.text.toString().trim()
            if (cmd.isNotEmpty()) {
                etCommand.setText("")
                chatDrawer.visibility = View.VISIBLE
                btnToggleChat.text = "Hide Chat"
                if (ToofanBus.isRunning) {
                    val intent = Intent(this, ToofanService::class.java).apply {
                        action = ToofanService.ACTION_TEXT_CMD
                        putExtra(ToofanService.EXTRA_TEXT, cmd)
                    }
                    startService(intent)
                } else {
                    appendLog("You: $cmd")
                    tvStatus.text = "THINKING..."
                    orbView.setOrbState(ToofanOrbView.OrbState.THINKING)
                    CoroutineScope(Dispatchers.Main).launch {
                        val reply = brain.processCommand(cmd)
                        appendLog("Toofan: $reply")
                        tvStatus.text = "STANDBY • TAP ORB TO START"
                        orbView.setOrbState(ToofanOrbView.OrbState.OFF)
                    }
                }
            }
        }

        btnSettings.setOnClickListener { showSettingsDialog() }
        btnContacts.setOnClickListener { showContactsDialog() }
        btnClearLog.setOnClickListener {
            ToofanBrain.clearMemory()
            tvChatLog.text = "Toofan: Chat aur memory clear ho gayi.\n"
        }
        btnBattery.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
                Toast.makeText(this, "Battery -> Unrestricted select karein", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {}
        }

        syncToggleButton()
        orbView.setOrbState(if (ToofanBus.isRunning) ToofanOrbView.OrbState.STANDBY else ToofanOrbView.OrbState.OFF)
    }

    private fun toggleListening() {
        if (ToofanBus.isRunning) {
            stopToofanService()
        } else {
            if (hasRequiredPermissions()) {
                startToofanService()
            } else {
                requestRequiredPermissions()
            }
        }
    }

    private fun appendLog(line: String) {
        tvChatLog.append("\n$line\n")
        scrollChat.post { scrollChat.fullScroll(View.FOCUS_DOWN) }
    }

    private fun syncToggleButton() {
        if (ToofanBus.isRunning) {
            btnToggleService.text = "Stop Mic"
            btnToggleService.backgroundTintList = ContextCompat.getColorStateList(this, android.R.color.holo_red_dark)
        } else {
            btnToggleService.text = "Start Mic"
            btnToggleService.backgroundTintList = ContextCompat.getColorStateList(this, android.R.color.holo_orange_dark)
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        return mic && notif
    }

    private fun requestRequiredPermissions() {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, list.toTypedArray(), permRequestCode)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permRequestCode && hasRequiredPermissions()) {
            startToofanService()
        } else {
            Toast.makeText(this, "Mic aur Notification permission zaroori hai", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startToofanService() {
        val intent = Intent(this, ToofanService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        syncToggleButton()
    }

    private fun stopToofanService() {
        stopService(Intent(this, ToofanService::class.java))
        ToofanBus.isRunning = false
        orbView.setOrbState(ToofanOrbView.OrbState.OFF)
        tvStatus.text = "STANDBY • TAP ORB TO START"
        syncToggleButton()
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val etGemini = EditText(this).apply {
            hint = "Gemini API Key (AIza...)"
            setText(prefs.geminiApiKey)
        }
        val etGroq = EditText(this).apply {
            hint = "Groq API Key (Optional - gsk_...)"
            setText(prefs.groqApiKey)
        }
        val etCity = EditText(this).apply {
            hint = "Default City (e.g. Ambala)"
            setText(prefs.defaultCity)
        }
        val etWake = EditText(this).apply {
            hint = "Wake Word (e.g. toofan)"
            setText(prefs.wakeWord)
        }
        val cbVoice = CheckBox(this).apply {
            text = "Voice Reply Enabled (Bolkar jawab do)"
            isChecked = prefs.voiceReplyEnabled
        }

        layout.addView(etGemini)
        layout.addView(etGroq)
        layout.addView(etCity)
        layout.addView(etWake)
        layout.addView(cbVoice)

        AlertDialog.Builder(this)
            .setTitle("Toofan Settings")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                prefs.geminiApiKey = etGemini.text.toString()
                prefs.groqApiKey = etGroq.text.toString()
                prefs.defaultCity = etCity.text.toString()
                prefs.wakeWord = etWake.text.toString()
                prefs.voiceReplyEnabled = cbVoice.isChecked
                syncToggleButton()
                Toast.makeText(this, "Settings saved!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showContactsDialog() {
        val contacts = prefs.getContacts()
        val summary = if (contacts.isEmpty()) {
            "Abhi koi contact saved nahi hai."
        } else {
            contacts.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val tvList = TextView(this).apply {
            text = summary
            setPadding(0, 0, 0, 20)
        }
        val etName = EditText(this).apply { hint = "Contact Name (e.g. Papa)" }
        val etPhone = EditText(this).apply { hint = "10-digit Phone Number" }

        layout.addView(tvList)
        layout.addView(etName)
        layout.addView(etPhone)

        AlertDialog.Builder(this)
            .setTitle("Saved Contacts (WhatsApp / Call)")
            .setView(layout)
            .setPositiveButton("Add Contact") { _, _ ->
                val n = etName.text.toString().trim()
                val p = etPhone.text.toString().trim()
                if (n.isNotEmpty() && p.isNotEmpty()) {
                    prefs.saveContact(n, p)
                    Toast.makeText(this, "$n saved!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }
}