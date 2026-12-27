package com.jp.jarvis

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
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
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * The pop-up assistant: a bar that slides up over whatever app is open (like Gemini's overlay),
 * instead of opening the full Jarvis window. Opened by the assistant button, "Jarvis", or the bubble.
 */
class AssistPopupActivity : Activity(), TextToSpeech.OnInitListener, Host {

    companion object {
        const val EXTRA_LISTEN = "listen"
        private const val REQ_AUDIO = 21
        private const val REQ_OTHER = 22

        fun open(ctx: Context, listen: Boolean = true) {
            val i = Intent(ctx, AssistPopupActivity::class.java).putExtra(EXTRA_LISTEN, listen)
            if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        }
    }

    override val ctx: Context get() = this
    override val prefs: SharedPreferences by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }

    private lateinit var card: LinearLayout
    private lateinit var heard: TextView
    private lateinit var reply: TextView
    private lateinit var input: EditText
    private lateinit var mic: ImageButton
    private lateinit var orb: JarvisOrb
    private lateinit var live: ImageButton

    private lateinit var brain: Brain
    private lateinit var executor: Executor
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: Ears? = null
    private val main = Handler(Looper.getMainLooper())

    private var listening = false
    private var liveMode = false
    private var holding = false        // stepped out of the way to act on the app behind
    private var visible = false
    private var pausedService = false
    private var mutedByUs = false
    private var pendingListen = false
    private var pendingCommand: String? = null
    private var listenAfterId: String? = null
    private var finishAfterId: String? = null

    // ---------------- Lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.popup_assist)
        card = findViewById(R.id.card)
        heard = findViewById(R.id.heard)
        reply = findViewById(R.id.reply)
        input = findViewById(R.id.input)
        mic = findViewById(R.id.mic)
        orb = findViewById(R.id.orb)
        live = findViewById(R.id.live)
        reply.movementMethod = ScrollingMovementMethod()

        brain = Brain(this)
        executor = Executor(
            ctx = this, prefs = prefs, brain = brain,
            show = { showReply(it) },
            speak = { text, again -> speak(text, again || liveMode) },
            beforeScreen = { holding = true; moveTaskToBack(true) },
            openUi = { part ->
                startActivity(Intent(this, MainActivity::class.java).putExtra("open", part))
                finish()
            },
            thinking = { on -> if (on) { setOrb(JarvisOrb.State.THINKING); reply.text = "…" } else setOrb(null) }
        )
        tts = TextToSpeech(this, this)

        // Tap above the bar to close, like Gemini.
        findViewById<View>(R.id.root).setOnClickListener { finish() }
        mic.setOnClickListener { startListening() }
        orb.setOnClickListener { stopListening() }
        live.setOnClickListener { toggleLive() }
        findViewById<ImageButton>(R.id.plus).setOnClickListener { showMore() }
        findViewById<View>(R.id.share).setOnClickListener { run("describe my screen", "Share screen with Jarvis") }
        findViewById<View>(R.id.vision).setOnClickListener { run("what is this", "Vision") }
        findViewById<View>(R.id.handle).setOnClickListener { openFullApp() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }
        Ears.warmUp(this)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        holding = false
        val assist = i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND
        if (assist || i?.getBooleanExtra(EXTRA_LISTEN, false) == true) {
            main.postDelayed({ openListening() }, 250)
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        // Keep the background "Jarvis" listener quiet while the pop-up is open.
        WakeWordService.instance?.let { if (!pausedService) { it.pause(); pausedService = true } }
    }

    override fun onPause() {
        super.onPause()
        visible = false
        if (listening && !holding) stopListening()
    }

    override fun onStop() {
        super.onStop()
        // Another app came to the front: close the pop-up once Jarvis has finished talking.
        if (!holding && !isChangingConfigurations) main.postDelayed({ if (!visible && !holding) finish() }, 4000)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (pausedService) { pausedService = false; WakeWordService.instance?.resume() }
        unmuteBeep()
        recognizer?.destroy(); recognizer = null
        tts?.stop(); tts?.shutdown()
        super.onDestroy()
    }

    // ---------------- UI ----------------

    private fun setOrb(state: JarvisOrb.State?) {
        if (state == null) {
            orb.visibility = View.GONE
            mic.visibility = View.VISIBLE
            orb.state = JarvisOrb.State.IDLE
        } else {
            mic.visibility = View.INVISIBLE
            orb.visibility = View.VISIBLE
            orb.state = state
        }
    }

    private fun showHeard(text: String) {
        card.visibility = View.VISIBLE
        heard.text = "“$text”"
        reply.text = "…"
    }

    private fun showReply(text: String) {
        if (text.isBlank()) return
        card.visibility = View.VISIBLE
        reply.text = text
    }

    private fun toggleLive() {
        liveMode = !liveMode
        live.background = if (liveMode) getDrawable(R.drawable.live_on) else null
        Toast.makeText(this, if (liveMode) "Jarvis Live: keep talking, I'll keep listening" else "Jarvis Live off", Toast.LENGTH_SHORT).show()
        if (liveMode && !listening) startListening()
    }

    private fun showMore() {
        val items = arrayOf("📷 Take a photo (Vision)", "🖥 Describe my screen", "⚡ Quick commands", "⏰ Routines", "🔊 Jarvis's voice", "↗ Open full Jarvis")
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> run("what is this", "Vision")
                    1 -> run("describe my screen", "Describe my screen")
                    2 -> { startActivity(Intent(this, MainActivity::class.java).putExtra("open", "quick")); finish() }
                    3 -> { startActivity(Intent(this, MainActivity::class.java).putExtra("open", "routines")); finish() }
                    4 -> { startActivity(Intent(this, MainActivity::class.java).putExtra("open", "voice")); finish() }
                    5 -> openFullApp()
                }
            }.show()
    }

    private fun openFullApp() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun sendTyped() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
        run(text)
    }

    private fun run(command: String, label: String = command) {
        showHeard(label)
        executor.run(command)
    }

    private fun openListening() {
        if (listening) return
        stopSpeaking()
        card.visibility = View.VISIBLE
        heard.text = ""
        reply.text = ""
        startListening()
    }

    // ---------------- Listening ----------------

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingListen = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        if (!Ears.available(this)) {
            showReply("" + Ears.HOW)
            setOrb(null)
            return
        }
        stopSpeaking()
        val r = recognizer ?: Ears(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        listening = true
        setOrb(JarvisOrb.State.LISTENING)
        if (heard.text.isNullOrBlank() || card.visibility != View.VISIBLE) { card.visibility = View.VISIBLE; heard.text = "Listening…" }
        muteBeep()
        try {
            r.startListening(i)
        } catch (e: Exception) {
            listening = false
            unmuteBeep()
            recognizer?.destroy(); recognizer = null
            setOrb(null)
        }
    }

    private fun stopListening() {
        recognizer?.cancel()
        listening = false
        unmuteBeep()
        setOrb(null)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { main.postDelayed({ unmuteBeep() }, 350) }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) { orb.level = rmsdB.coerceIn(0f, 10f) / 10f }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { muteBeep(); orb.state = JarvisOrb.State.THINKING }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let { heard.text = "“$it”" }
        }

        override fun onError(error: Int) {
            listening = false
            main.postDelayed({ unmuteBeep() }, 300)
            setOrb(null)
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                recognizer?.destroy(); recognizer = null
            }
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                if (liveMode) toggleLive() // silence ends a Live conversation
                if (reply.text.isNullOrBlank()) {
                    heard.text = ""
                    reply.text = "Tap the mic when you're ready."
                }
            } else {
                showReply(Ears.explain(error))
            }
        }

        override fun onResults(results: Bundle?) {
            listening = false
            main.postDelayed({ unmuteBeep() }, 300)
            setOrb(null)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (text.isNullOrBlank()) { reply.text = "I didn't catch that."; return }
            run(text)
        }
    }

    // ---------------- Speaking ----------------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val t = tts ?: return
        JarvisVoice.apply(t, prefs)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { main.post { setOrb(JarvisOrb.State.SPEAKING) } }
            override fun onDone(utteranceId: String?) { main.post { afterSpeech(utteranceId) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { afterSpeech(utteranceId) } }
        })
        ttsReady = true
    }

    private fun afterSpeech(id: String?) {
        setOrb(null)
        if (id != null && id == finishAfterId) { finish(); return }
        if (id != null && id == listenAfterId && !holding) { listenAfterId = null; startListening() }
    }

    private fun speak(text: String, thenListen: Boolean = false) {
        if (text.isBlank()) return
        val t = tts
        if (!ttsReady || t == null) return
        val id = "popup-" + System.nanoTime()
        listenAfterId = if (thenListen) id else null
        // After acting on another app, close quietly once the answer has been spoken.
        finishAfterId = if (holding) id else null
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    override fun stopSpeaking() {
        listenAfterId = null
        tts?.stop()
    }

    // ---------------- Hiding the speech engine's beep (never while music plays) ----------------

    private fun muteBeep() {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (mutedByUs || am.isMusicActive) return
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        mutedByUs = true
    }

    private fun unmuteBeep() {
        if (!mutedByUs) return
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        mutedByUs = false
    }

    // ---------------- Host ----------------

    override fun has(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun askPermissions(permissions: Array<String>, retryCommand: String) {
        pendingCommand = retryCommand
        requestPermissions(permissions, REQ_OTHER)
    }

    override fun setTouchless(on: Boolean): String {
        prefs.edit().putBoolean("touchless", on).apply()
        if (on && Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_OTHER)
        }
        WakeWordService.refresh(this)
        return if (on) "Touchless mode on. Say Jarvis from anywhere." else "Touchless mode off."
    }

    override fun setBubble(on: Boolean): String {
        if (on && !Settings.canDrawOverlays(this)) {
            prefs.edit().putBoolean("bubble", true).apply()
            try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (e: Exception) {}
            return "Turn on Display over other apps for Jarvis, then come back."
        }
        prefs.edit().putBoolean("bubble", on).apply()
        WakeWordService.refresh(this)
        return if (on) "Bubble on." else "Bubble off."
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_AUDIO -> {
                if (granted && pendingListen) startListening()
                else if (!granted) showReply("I need microphone access to hear you. You can still type.")
                pendingListen = false
            }
            REQ_OTHER -> {
                val cmd = pendingCommand
                pendingCommand = null
                if (granted && cmd != null) run(cmd)
            }
        }
    }
}
