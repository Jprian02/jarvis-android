package com.jp.jarvis

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener, Host {

    companion object {
        private const val REQ_AUDIO = 1
        private const val REQ_OTHER = 2
        private const val REQ_TOUCHLESS = 3
    }

    override val ctx: Context get() = this
    override val prefs: SharedPreferences by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }

    private lateinit var chat: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var orb: JarvisOrb
    private lateinit var input: EditText

    private lateinit var brain: Brain
    private lateinit var executor: Executor
    private var recognizer: Ears? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private var pendingListen = false
    private var pendingCommand: String? = null
    private var listenAfterId: String? = null
    private var typingBubble: TextView? = null
    private var pausedForSpeech = false
    private var pausedForMic = false
    private val main = Handler(Looper.getMainLooper())

    // ---------------- Lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        chat = findViewById(R.id.chat)
        scroll = findViewById(R.id.scroll)
        status = findViewById(R.id.status)
        orb = findViewById(R.id.mic)
        orb.showLabel = true
        input = findViewById(R.id.input)
        brain = Brain(this)
        executor = Executor(
            ctx = this, prefs = prefs, brain = brain,
            show = { addBubble(it, user = false) },
            speak = { text, again -> speak(text, again) },
            beforeScreen = { moveTaskToBack(true) },
            openUi = { openPart(it) },
            thinking = { on ->
                if (on) { showTyping(); orb.state = JarvisOrb.State.THINKING; setStatus("Thinking…") }
                else { hideTyping(); orb.state = JarvisOrb.State.IDLE; setStatus(idleStatus()) }
            }
        )
        tts = TextToSpeech(this, this)
        QuickCommands.ensureExamples(prefs)

        orb.setOnClickListener { if (listening) stopListening() else startListening() }
        findViewById<ImageButton>(R.id.send).setOnClickListener { sendTyped() }
        findViewById<ImageButton>(R.id.settings).setOnClickListener { showSettings() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }
        buildChips()
        CrashReport.lastNativeCrash(this)?.let { CrashReport.open(this, it); finish(); return }
        main.postDelayed({ Ears.warmUp(this) }, 3000)

        val hello = "Hello ${userName()}. What is it you are trying to achieve today? Tap the ring, or say Jarvis if touchless mode is on."
        addBubble(hello, user = false)
        if (JarvisAccessibilityService.instance == null) {
            main.postDelayed({ if (!isFinishing && !prefs.getBoolean("setup_seen", false)) askName { showSetup() } }, 700)
            addBubble("Tip: say \"set up\" so I can control your screen, \"touchless on\" to wake me by saying Jarvis, and \"bubble on\" for the floating orb.", user = false)
        }
        setStatus(idleStatus())
        if (isVoiceLaunch(intent)) main.postDelayed({ startListening() }, 300)
        intent.getStringExtra("open")?.let { main.postDelayed({ openPart(it) }, 300) }
    }

    override fun onResume() {
        super.onResume()
        Games.wakeUp()          // you opened Jarvis, so you are not playing
        if (Payments.isOff(this)) {
            val needsYou = Payments.comeBack(this)
            addBubble("I'm back.", user = false)
            if (needsYou) dialog().setTitle("Turn screen control back on?")
                .setMessage("I switched it off for your payment app. Open Accessibility, tap Jarvis and turn it on.")
                .setPositiveButton("Open Accessibility") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setNegativeButton("Later", null).show()
        }
        WakeWordService.refresh(this)
        main.postDelayed({
            // While this screen is open, commands heard after "Jarvis" show up here.
            WakeWordService.instance?.screenListener = { heard -> process(heard) }
        }, 600)
        setStatus(idleStatus())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isVoiceLaunch(intent)) main.postDelayed({ startListening() }, 300)
        intent.getStringExtra("open")?.let { main.postDelayed({ openPart(it) }, 300) }
    }

    override fun onPause() {
        super.onPause()
        WakeWordService.instance?.screenListener = null
        if (listening) stopListening()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun isVoiceLaunch(i: Intent?): Boolean =
        i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND

    private fun userName() = prefs.getString("name", "").orEmpty().ifBlank { "sir" }

    private fun idleStatus(): String =
        if (prefs.getBoolean("touchless", false)) "Say \"Jarvis\", or tap the ring" else "Tap the ring and speak"

    // ---------------- Bixby-style shortcut chips ----------------

    private fun buildChips() {
        val row = findViewById<LinearLayout>(R.id.chips)
        row.removeAllViews()
        fun chip(label: String, action: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                setTextColor(0xFFE6F7FF.toInt())
                textSize = 14f
                setBackgroundResource(R.drawable.chip_bg)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { action() }
            }
            row.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        chip("✅ Setup") { showSetup() }
        chip("🔢 Screen numbers") { process("show numbers", showUser = false) }
        chip("🎓 Briefing") { process("briefing", showUser = false) }
        chip("👁 Vision") { process("what is this", showUser = false) }
        chip("📄 Read screen") { process("describe my screen", showUser = false) }
        chip("⚡ Quick commands") { showQuickCommands() }
        chip("⏰ Routines") { showRoutines() }
        chip(if (prefs.getBoolean("bubble", false)) "◉ Bubble off" else "◉ Bubble on") {
            process(if (prefs.getBoolean("bubble", false)) "bubble off" else "bubble on", showUser = false)
        }
        chip(if (prefs.getBoolean("touchless", false)) "🎙 Touchless off" else "🎙 Touchless on") {
            process(if (prefs.getBoolean("touchless", false)) "touchless off" else "touchless on", showUser = false)
        }
    }

    private fun openPart(part: String) {
        when (part) {
            "routines" -> showRoutines()
            "quick" -> showQuickCommands()
            "settings" -> showSettings()
            "voice" -> showVoices()
        }
    }

    // ---------------- Voice output ----------------

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) return
        val t = tts ?: return
        JarvisVoice.apply(t, prefs)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { main.post { orb.state = JarvisOrb.State.SPEAKING } }
            override fun onDone(utteranceId: String?) {
                main.post {
                    orb.state = JarvisOrb.State.IDLE
                    resumeAfterSpeech()
                    if (utteranceId != null && utteranceId == listenAfterId) {
                        listenAfterId = null
                        startListening()
                    }
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { orb.state = JarvisOrb.State.IDLE; resumeAfterSpeech() }
            }
        })
        ttsReady = true
    }

    private fun speak(text: String, thenListen: Boolean = false) {
        if (text.isBlank()) return
        val t = tts
        if (!ttsReady || t == null) {
            if (thenListen) main.postDelayed({ startListening() }, 500)
            return
        }
        val id = "jarvis-" + System.nanoTime()
        listenAfterId = if (thenListen) id else null
        val bg = WakeWordService.instance
        if (bg != null && !pausedForSpeech) { bg.pause(); pausedForSpeech = true }
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun resumeAfterSpeech() {
        if (pausedForSpeech) {
            pausedForSpeech = false
            WakeWordService.instance?.resume()
        }
    }

    override fun stopSpeaking() {
        listenAfterId = null
        tts?.stop()
        resumeAfterSpeech()
    }

    // ---------------- Voice input ----------------

    private fun startListening() {
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            pendingListen = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        if (!Ears.available(this)) {
            addBubble("" + Ears.HOW + " You can still type.", user = false)
            return
        }
        stopSpeaking()
        WakeWordService.instance?.let { if (!pausedForMic) { it.pause(); pausedForMic = true } }
        val r = recognizer ?: Ears(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        listening = true
        setStatus("Listening…")
        orb.state = JarvisOrb.State.LISTENING
        r.startListening(i)
    }

    private fun stopListening() {
        recognizer?.cancel()
        listening = false
        resumeAfterMic()
        orb.state = JarvisOrb.State.IDLE
        setStatus(idleStatus())
    }

    private fun resumeAfterMic() {
        if (pausedForMic) {
            pausedForMic = false
            WakeWordService.instance?.resume()
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) { orb.level = rmsdB.coerceIn(0f, 10f) / 10f }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { setStatus("Thinking…"); orb.state = JarvisOrb.State.THINKING }
        override fun onError(error: Int) {
            listening = false
            resumeAfterMic()
            orb.state = JarvisOrb.State.IDLE
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) { recognizer?.destroy(); recognizer = null }
            val msg = Ears.explain(error) + " Tap the ring to talk."
            setStatus(msg)
        }
        override fun onResults(results: Bundle?) {
            listening = false
            resumeAfterMic()
            orb.state = JarvisOrb.State.IDLE
            setStatus(idleStatus())
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) setStatus("I didn't catch that. Tap the ring to try again.")
            else process(text)
        }
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let { setStatus("“$it”") }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // ---------------- Commands ----------------

    private fun sendTyped() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
        process(text)
    }

    private fun process(text: String, showUser: Boolean = true) {
        if (showUser) addBubble(text, user = true)
        executor.run(text)
        main.postDelayed({ buildChips() }, 800)
    }

    // ---------------- Permissions and modes (Host) ----------------

    override fun has(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun askPermissions(permissions: Array<String>, retryCommand: String) {
        pendingCommand = retryCommand
        requestPermissions(permissions, REQ_OTHER)
    }

    override fun setTouchless(on: Boolean): String {
        prefs.edit().putBoolean("touchless", on).apply()
        if (!on) {
            WakeWordService.refresh(this)
            return "Touchless mode off. Tap the ring when you need me."
        }
        val needed = mutableListOf<String>()
        if (!has(Manifest.permission.RECORD_AUDIO)) needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) needed += Manifest.permission.POST_NOTIFICATIONS
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_TOUCHLESS)
            if (!has(Manifest.permission.RECORD_AUDIO)) return "Allow the microphone and touchless mode will start."
        }
        WakeWordService.refresh(this)
        val firstTime = if (!VoskWake.isModelReady(this)) " The first time, I download a 40 megabyte voice model, so give me a minute." else ""
        return "Touchless mode on. Say Jarvis from anywhere, then give your command when you see Listening.$firstTime"
    }

    override fun setBubble(on: Boolean): String {
        if (on && !Settings.canDrawOverlays(this)) {
            prefs.edit().putBoolean("bubble", true).apply()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {}
            return "Turn on Display over other apps for Jarvis, then come back. The bubble will appear."
        }
        prefs.edit().putBoolean("bubble", on).apply()
        if (on && Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_TOUCHLESS)
        }
        WakeWordService.refresh(this)
        return if (on) "Bubble on. Tap the orb to talk to me from any app. Drag it to move it, hold it to open me."
        else "Bubble off."
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_AUDIO -> {
                if (granted && pendingListen) startListening()
                else if (!granted) addBubble("I need microphone access to hear you. You can still type commands.", user = false)
                pendingListen = false
            }
            REQ_TOUCHLESS -> WakeWordService.refresh(this)
            REQ_OTHER -> {
                val cmd = pendingCommand
                pendingCommand = null
                if (granted && cmd != null) process(cmd, showUser = false)
            }
        }
    }

    // ---------------- Chat UI ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun setStatus(text: String) { status.text = text }

    private fun addBubble(text: String, user: Boolean): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(if (user) 0xFF02131C.toInt() else 0xFFE6F7FF.toInt())
            setBackgroundResource(if (user) R.drawable.bubble_user else R.drawable.bubble_jarvis)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
            setTextIsSelectable(true)
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (user) Gravity.END else Gravity.START
            topMargin = dp(5)
            bottomMargin = dp(5)
        }
        chat.addView(tv, lp)
        while (chat.childCount > 80) chat.removeViewAt(0)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        return tv
    }

    private fun showTyping() {
        hideTyping()
        typingBubble = addBubble("…", user = false)
    }

    private fun hideTyping() {
        typingBubble?.let { chat.removeView(it) }
        typingBubble = null
    }

    // ---------------- Dialog helpers ----------------

    private fun dialog() = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)

    private fun formBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
    }

    private fun LinearLayout.label(t: String) = TextView(this@MainActivity).apply {
        text = t
        setTextColor(0xFF7A93A8.toInt())
        setPadding(0, dp(10), 0, 0)
    }.also { addView(it) }

    private fun LinearLayout.field(value: String, hint: String = "", password: Boolean = false, multiLine: Boolean = false) =
        EditText(this@MainActivity).apply {
            setText(value)
            this.hint = hint
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT
            }
            if (multiLine) { minLines = 3; isSingleLine = false } else isSingleLine = true
        }.also { addView(it) }

    // ---------------- Settings ----------------

    private fun showSettings() {
        val box = formBox()
        box.label("Your name")
        val nameField = box.field(prefs.getString("name", "").orEmpty())
        box.label("Gemini API key (for Vision, and questions when your laptop is off)")
        val geminiField = box.field(prefs.getString("gemini_key", "").orEmpty(), password = true)
        box.label("Gemini model")
        val geminiModelField = box.field(prefs.getString("gemini_model", Gemini.DEFAULT_MODEL).orEmpty())
        box.label("Get a free key at aistudio.google.com → Get API key.")
        box.label("Laptop address (shown by Jarvis Laptop)")
        val laptopField = box.field(prefs.getString("laptop_addr", "").orEmpty(), hint = "192.168.1.5:8765")
        box.label("Laptop pairing code")
        val laptopCodeField = box.field(prefs.getString("laptop_code", "").orEmpty(), hint = "6 digits", password = true)
        val offlineBox = android.widget.CheckBox(this).apply {
            text = "Always listen offline (nothing you say leaves this phone)"
            setTextColor(0xFFE6F7FF.toInt())
            isChecked = prefs.getBoolean("offline_only", false)
        }
        box.addView(offlineBox)
        val payBox = android.widget.CheckBox(this).apply {
            text = "Shut down completely when a payment app opens"
            setTextColor(0xFFE6F7FF.toInt())
            isChecked = Payments.isOn(this@MainActivity)
        }
        box.addView(payBox)
        box.label("Other apps to shut down for (names, with commas)")
        val payField = box.field(prefs.getString("pay_names", "").orEmpty())
        val gameBox = android.widget.CheckBox(this).apply {
            text = "Rest while a game is open"
            setTextColor(0xFFE6F7FF.toInt())
            isChecked = Games.isOn(this@MainActivity)
        }
        box.addView(gameBox)
        box.label("Other games to rest for (names, with commas)")
        val gameField = box.field(prefs.getString("game_names", "").orEmpty())
        box.label("Minimum attendance, percent")
        val attendField = box.field(prefs.getInt("attendance_min", 75).toString())
        box.label("Claude API key (optional, used only if no Gemini key)")
        val keyField = box.field(prefs.getString("api_key", "").orEmpty(), password = true)
        box.label("Claude model")
        val modelField = box.field(prefs.getString("model", Claude.DEFAULT_MODEL).orEmpty())

        dialog().setTitle("Jarvis settings").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString("name", nameField.text.toString().trim())
                    .putString("api_key", keyField.text.toString().trim())
                    .putString("model", modelField.text.toString().trim().ifBlank { Claude.DEFAULT_MODEL })
                    .putString("gemini_key", geminiField.text.toString().trim())
                    .putString("gemini_model", geminiModelField.text.toString().trim().ifBlank { Gemini.DEFAULT_MODEL })
                    .putString("laptop_addr", laptopField.text.toString().trim())
                    .putBoolean("offline_only", offlineBox.isChecked)
                    .putBoolean("pay_shutdown", payBox.isChecked)
                    .putBoolean("game_rest", gameBox.isChecked)
                    .putString("game_names", gameField.text.toString().trim())
                    .putStringSet("game_extra", Payments.packagesFor(this, gameField.text.toString()))
                    .putString("pay_names", payField.text.toString().trim())
                    .putStringSet("pay_extra", Payments.packagesFor(this, payField.text.toString()).also { Guard.extra = it })
                    .putInt("attendance_min", attendField.text.toString().trim().toIntOrNull()?.coerceIn(1, 99) ?: 75)
                    .putString("laptop_code", laptopCodeField.text.toString().trim())
                    .apply()
                Games.forget()
                Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Setup") { _, _ -> showSetup() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Asked once, the first time Jarvis opens. */
    private fun askName(then: () -> Unit) {
        if (prefs.contains("name")) { then(); return }
        val box = formBox()
        val field = box.field("")
        dialog().setTitle("What should I call you?").setView(box).setCancelable(false)
            .setPositiveButton("Next") { _, _ ->
                val n = field.text.toString().trim()
                prefs.edit().putString("name", n).apply()
                if (n.isNotEmpty()) addBubble("Nice to meet you, $n.", user = false)
                then()
            }.show()
    }

    /** Everything Jarvis needs, with a tick for what is already done. Tap a line to fix it. */
    private fun showSetup() {
        prefs.edit().putBoolean("setup_seen", true).apply()
        fun go(vararg tries: Intent) { for (t in tries) try { startActivity(t); return } catch (e: Exception) {} }
        val pkg = Uri.parse("package:$packageName")
        val power = getSystemService(android.os.PowerManager::class.java)
        val items = listOf<Triple<String, Boolean, () -> Unit>>(
            Triple("Microphone", has(Manifest.permission.RECORD_AUDIO)) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO) },
            Triple("Screen control (Accessibility)", JarvisAccessibilityService.instance != null) { go(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            Triple("Offline voice", VoskWake.isModelReady(this) && Ears.usable(this)) {
                Ears.allowRetry(this); ClearVoice.allowRetry(this); process("touchless on", showUser = false) },
            Triple("Wake by saying \"Jarvis\"", prefs.getBoolean("touchless", false)) { process("touchless on", showUser = false) },
            Triple("Show over other apps", Settings.canDrawOverlays(this)) { go(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg)) },
            Triple("Keep running (battery)", power.isIgnoringBatteryOptimizations(packageName)) {
                go(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), Intent(Settings.ACTION_SETTINGS)) },
            Triple("Contacts and calls", has(Manifest.permission.READ_CONTACTS) && has(Manifest.permission.CALL_PHONE)) {
                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE), REQ_OTHER) },
            Triple("Brightness", Settings.System.canWrite(this)) { go(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkg)) },
            Triple("Floating bubble", prefs.getBoolean("bubble", false)) { process(if (prefs.getBoolean("bubble", false)) "bubble off" else "bubble on", showUser = false) },
            Triple("Exact times for routines", Build.VERSION.SDK_INT < 31 || getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms()) {
                if (Build.VERSION.SDK_INT >= 31) go(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)) },
            Triple("Open with the power or home button", false) { go(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS), Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        )
        val box = formBox()
        val d = dialog().setTitle("Set up Jarvis").setView(ScrollView(this).apply { addView(box) }).setPositiveButton("Close", null).create()
        for ((name, ok, act) in items) {
            box.addView(TextView(this).apply {
                text = (if (ok) "✅  " else "⬜  ") + name
                textSize = 17f
                setTextColor(if (ok) 0xFF7A93A8.toInt() else 0xFFE6F7FF.toInt())
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener { d.dismiss(); act() }
            })
        }
        box.label("Screen control greyed out? Open Settings, Apps, Jarvis, then the three dots, and choose Allow restricted settings.")
        d.setButton(android.content.DialogInterface.BUTTON_NEUTRAL, "Jarvis's voice") { _, _ -> showVoices() }
        d.setButton(android.content.DialogInterface.BUTTON_NEGATIVE, "Clear chat") { _, _ -> chat.removeAllViews(); ClaudeChat.clear() }
        d.show()
    }

    // ---------------- Voice ----------------

    private fun showVoices() {
        val t = tts
        if (!ttsReady || t == null) {
            Toast.makeText(this, "The voice engine is still starting. Try again in a moment.", Toast.LENGTH_SHORT).show()
            return
        }
        val voices = JarvisVoice.englishVoices(t)
        if (voices.isEmpty()) {
            addBubble("No English voices found. Install them in Settings → Text-to-speech → Google → Install voice data.", user = false)
            return
        }
        val current = t.voice?.name
        val labels = voices.map { (if (it.name == current) "✓ " else "") + JarvisVoice.label(it) }.toTypedArray()
        dialog().setTitle("Jarvis's voice")
            .setItems(labels) { _, which ->
                prefs.edit().putString("voice", voices[which].name).apply()
                JarvisVoice.apply(t, prefs)
                WakeWordService.refresh(this)
                speak("Voice selected. At your service, ${userName()}.")
                main.postDelayed({ showVoices() }, 2500)
            }
            .setPositiveButton("Deeper") { _, _ ->
                prefs.edit().putFloat("voice_pitch", (prefs.getFloat("voice_pitch", JarvisVoice.PITCH) - 0.05f).coerceAtLeast(0.6f)).apply()
                JarvisVoice.apply(t, prefs); WakeWordService.refresh(this)
                speak("How is this, ${userName()}?")
            }
            .setNeutralButton("Reset") { _, _ ->
                prefs.edit().remove("voice").remove("voice_pitch").remove("voice_rate").apply()
                JarvisVoice.apply(t, prefs); WakeWordService.refresh(this)
                speak("Back to my usual voice.")
            }
            .setNegativeButton("Done", null)
            .show()
    }

    // ---------------- Quick commands ----------------

    private fun showQuickCommands() {
        val list = QuickCommands.load(prefs)
        val labels = list.map { "\"${it.phrase}\"  →  ${it.actions.joinToString(", ")}" }.toTypedArray()
        dialog().setTitle("Quick commands")
            .setItems(if (labels.isEmpty()) arrayOf("No quick commands yet") else labels) { _, which ->
                if (list.isEmpty()) editQuickCommand(null) else quickCommandOptions(list[which])
            }
            .setPositiveButton("Add") { _, _ -> editQuickCommand(null) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun quickCommandOptions(q: QuickCommand) {
        dialog().setTitle("\"${q.phrase}\"")
            .setItems(arrayOf("Run now", "Edit", "Delete")) { _, which ->
                when (which) {
                    0 -> process(q.phrase)
                    1 -> editQuickCommand(q)
                    2 -> { QuickCommands.remove(prefs, q.phrase); showQuickCommands() }
                }
            }.show()
    }

    private fun editQuickCommand(q: QuickCommand?) {
        val box = formBox()
        box.label("When I say")
        val phrase = box.field(q?.phrase ?: "", hint = "good night")
        box.label("Jarvis does (one command per line)")
        val actions = box.field(q?.actions?.joinToString("\n") ?: "", hint = "set an alarm for 6:30 am\nvolume 20 percent\ndo not disturb on", multiLine = true)
        dialog().setTitle(if (q == null) "New quick command" else "Edit quick command").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val p = phrase.text.toString().trim()
                val a = QuickCommands.splitActions(actions.text.toString())
                if (p.isEmpty() || a.isEmpty()) {
                    Toast.makeText(this, "Add a phrase and at least one command.", Toast.LENGTH_LONG).show()
                } else {
                    if (q != null && QuickCommands.norm(q.phrase) != QuickCommands.norm(p)) QuickCommands.remove(prefs, q.phrase)
                    QuickCommands.add(prefs, p, a)
                    addBubble("Saved. Say \"$p\" and I'll do: ${a.joinToString(", ")}.", user = false)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------- Routines ----------------

    private fun showRoutines() {
        val list = Routines.load(prefs)
        val labels = list.map { (if (it.enabled) "● " else "○ ") + "${it.name}\n   If: ${Routines.label(it)}\n   Then: ${it.actions.joinToString(", ")}" }.toTypedArray()
        dialog().setTitle("Routines")
            .setItems(if (labels.isEmpty()) arrayOf("No routines yet. Tap Add.") else labels) { _, which ->
                if (list.isEmpty()) editRoutine(null) else routineOptions(list[which])
            }
            .setPositiveButton("Add") { _, _ -> editRoutine(null) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun routineOptions(r: Routine) {
        dialog().setTitle(r.name)
            .setItems(arrayOf(if (r.enabled) "Turn off" else "Turn on", "Run now", "Edit", "Delete")) { _, which ->
                val list = Routines.load(prefs)
                when (which) {
                    0 -> { Routines.save(this, prefs, list.map { if (it.id == r.id) it.copy(enabled = !r.enabled) else it }); showRoutines() }
                    1 -> executor.execute(Reply("Running ${r.name}.", steps = r.actions))
                    2 -> editRoutine(r)
                    3 -> { Routines.save(this, prefs, list.filter { it.id != r.id }); showRoutines() }
                }
            }.show()
    }

    private fun editRoutine(r: Routine?) {
        val box = formBox()
        box.label("Name")
        val name = box.field(r?.name ?: "", hint = "Good morning")
        box.label("If")
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Routines.TRIGGER_LABELS)
        spinner.setSelection(Routines.TRIGGERS.indexOf(r?.trigger ?: "time").coerceAtLeast(0))
        box.addView(spinner)
        var hour = r?.hour ?: 7
        var minute = r?.minute ?: 0
        val timeButton = Button(this).apply { text = "Time: ${Parsers.formatTime(hour, minute)}" }
        timeButton.setOnClickListener {
            TimePickerDialog(this, android.R.style.Theme_Material_Dialog_Alert, { _, h, m ->
                hour = h; minute = m
                timeButton.text = "Time: ${Parsers.formatTime(h, m)}"
            }, hour, minute, false).show()
        }
        box.addView(timeButton)
        box.label("Then (one command per line)")
        val actions = box.field(r?.actions?.joinToString("\n") ?: "", hint = "do not disturb off\nvolume 60 percent\nplay lofi music", multiLine = true)

        dialog().setTitle(if (r == null) "New routine" else "Edit routine").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val acts = QuickCommands.splitActions(actions.text.toString())
                val trig = Routines.TRIGGERS[spinner.selectedItemPosition]
                if (acts.isEmpty()) {
                    Toast.makeText(this, "Add at least one command.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val list = Routines.load(prefs)
                val routine = Routine(
                    id = r?.id ?: Routines.nextId(list),
                    name = name.text.toString().trim().ifBlank { Routines.TRIGGER_LABELS[spinner.selectedItemPosition] },
                    trigger = trig, hour = hour, minute = minute, actions = acts, enabled = true
                )
                Routines.save(this, prefs, list.filter { it.id != routine.id } + routine)
                if (trig != "time" && Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_TOUCHLESS)
                }
                addBubble("Routine saved: if ${Routines.label(routine).lowercase()}, I'll ${acts.joinToString(", ")}.", user = false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
