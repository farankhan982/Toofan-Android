package com.farankhan.toofan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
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

        styleGlassPill(btnContacts, Color.parseColor("#26FFB703"), Color.parseColor("#80FFB703"), 24f)
        styleGlassPill(btnSettings, Color.parseColor("#26FFB703"), Color.parseColor("#80FFB703"), 24f)
        styleGlassPill(btnToggleChat, Color.parseColor("#26FFB703"), Color.parseColor("#80FFB703"), 24f)
        styleGlassPill(btnBattery, Color.parseColor("#26FFB703"), Color.parseColor("#80FFB703"), 24f)
        styleGlassPill(btnClearLog, Color.parseColor("#26FB8500"), Color.parseColor("#80FB8500"), 18f)
        styleGlassPill(chatDrawer, Color.parseColor("#DE0B0804"), Color.parseColor("#66FFB703"), 20f)
        styleGlassPill(etCommand, Color.parseColor("#E616110A"), Color.parseColor("#66FFB703"), 24f)
        styleGlassPill(btnSend, Color.parseColor("#D97706"), Color.parseColor("#FFB703"), 24f)

        tvChatLog.text = "Toofan: Haan, bolo kya kaam hai?\n"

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
                        appendLog("Toofan: ${reply.chatText}")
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

    private fun styleGlassPill(view: View, fillColor: Int, strokeColor: Int, radiusDp: Float) {
        val density = resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fillColor)
            setStroke((1.2f * density).toInt().coerceAtLeast(1), strokeColor)
        }
        view.backgroundTintList = null
        view.background = bg
    }

    private fun toggleListening() {
        if (ToofanBus.isRunning) {
            stopToofanService()
        } else {
            if (hasAllPermissions()) {
                startToofanService()
            } else {
                requestAllPermissions()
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
            styleGlassPill(btnToggleService, Color.parseColor("#B91C1C"), Color.parseColor("#F87171"), 24f)
        } else {
            btnToggleService.text = "Start Mic"
            styleGlassPill(btnToggleService, Color.parseColor("#D97706"), Color.parseColor("#FDE68A"), 24f)
        }
    }

    private fun hasCorePermissions(): Boolean {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        return mic && notif
    }

    private fun hasAllPermissions(): Boolean {
        val call = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val readContacts = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val writeContacts = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED
        return hasCorePermissions() && call && readContacts && writeContacts
    }

    private fun requestAllPermissions() {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, list.toTypedArray(), permRequestCode)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permRequestCode && hasCorePermissions()) {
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

        val etUserName = EditText(this).apply {
            hint = "Your Name (e.g. Faran / Rahul)"
            setText(prefs.userName)
        }

        val tvLangLabel = TextView(this).apply {
            text = "Speaking Language (Fixed):"
            setPadding(0, 16, 0, 4)
        }
        val rbHindi = RadioButton(this).apply { text = "Hindi (Chat in Hinglish)"; id = View.generateViewId() }
        val rbEnglish = RadioButton(this).apply { text = "English (Chat in Hinglish)"; id = View.generateViewId() }
        val rgLang = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(rbHindi)
            addView(rbEnglish)
            check(if (prefs.replyLanguage == "english") rbEnglish.id else rbHindi.id)
        }

        val tvVoiceLabel = TextView(this).apply {
            text = "Toofan Voice:"
            setPadding(0, 14, 0, 4)
        }
        val rbMale = RadioButton(this).apply { text = "Male Voice"; id = View.generateViewId() }
        val rbFemale = RadioButton(this).apply { text = "Female Voice"; id = View.generateViewId() }
        val rgVoice = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(rbMale)
            addView(rbFemale)
            check(if (prefs.voiceGender == "female") rbFemale.id else rbMale.id)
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

        layout.addView(etUserName)
        layout.addView(tvLangLabel)
        layout.addView(rgLang)
        layout.addView(tvVoiceLabel)
        layout.addView(rgVoice)
        layout.addView(etGemini)
        layout.addView(etGroq)
        layout.addView(etCity)
        layout.addView(etWake)
        layout.addView(cbVoice)

        AlertDialog.Builder(this)
            .setTitle("Toofan Settings (Built by Faran Khan)")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                prefs.userName = etUserName.text.toString()
                prefs.replyLanguage = if (rgLang.checkedRadioButtonId == rbEnglish.id) "english" else "hindi"
                prefs.voiceGender = if (rgVoice.checkedRadioButtonId == rbFemale.id) "female" else "male"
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

        val etUserName = EditText(this).apply {
            hint = "Your Name (e.g. Faran / Rahul)"
            setText(prefs.userName)
        }

        val tvLangLabel = TextView(this).apply {
            text = "Speaking Language (Fixed):"
            setPadding(0, 16, 0, 4)
        }
        val rbHindi = RadioButton(this).apply { text = "Hindi (Chat in Hinglish)"; id = View.generateViewId() }
        val rbEnglish = RadioButton(this).apply { text = "English (Chat in Hinglish)"; id = View.generateViewId() }
        val rgLang = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(rbHindi)
            addView(rbEnglish)
            check(if (prefs.replyLanguage == "english") rbEnglish.id else rbHindi.id)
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

        layout.addView(etUserName)
        layout.addView(tvLangLabel)
        layout.addView(rgLang)
        layout.addView(etGemini)
        layout.addView(etGroq)
        layout.addView(etCity)
        layout.addView(etWake)
        layout.addView(cbVoice)

        AlertDialog.Builder(this)
            .setTitle("Toofan Settings (Built by Faran Khan)")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                prefs.userName = etUserName.text.toString()
                prefs.replyLanguage = if (rgLang.checkedRadioButtonId == rbEnglish.id) "english" else "hindi"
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
            "Ab Toofan seedha aapke Phone Contacts se bhi call karta hai!\nTip: Bolo 'Aman ka number save karo 9876543210'"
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
        val etName = EditText(this).apply { hint = "Contact Name (Add ya Delete ke liye)" }
        val etPhone = EditText(this).apply { hint = "10-digit Phone Number (Add ke liye)" }

        layout.addView(tvList)
        layout.addView(etName)
        layout.addView(etPhone)

        AlertDialog.Builder(this)
            .setTitle("Quick Contacts (Phonebook + Backup)")
            .setView(layout)
            .setPositiveButton("Add Contact") { _, _ ->
                val n = etName.text.toString().trim()
                val p = etPhone.text.toString().trim()
                if (n.isNotEmpty() && p.isNotEmpty()) {
                    prefs.saveContact(n, p)
                    Toast.makeText(this, "$n saved!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Delete") { _, _ ->
                val n = etName.text.toString().trim()
                if (n.isNotEmpty()) {
                    prefs.deleteContact(n)
                    Toast.makeText(this, "$n deleted!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }
}