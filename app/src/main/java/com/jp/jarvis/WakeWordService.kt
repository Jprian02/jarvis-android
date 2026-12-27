package com.jp.jarvis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
import android.widget.Toast
import java.util.Locale

/**
 * Jarvis's background brain:
 *  - Touchless: listens silently for "Jarvis" (offline), plays your Jarvis sound, then takes the command.
 *  - Bubble: the floating Jarvis orb over any app, with a Bixby-style answer card.
 *  - Routines: reacts to charger, headphones and low battery.
 */
class WakeWordService : Service(), Host, TextToSpeech.OnInitListener {

    companion object {
        private const val CHANNEL = "jarvis_touchless"
        private const val NOTIFICATION_ID = 7
        const val ACTION_STOP = "com.jp.jarvis.STOP_TOUCHLESS"

        @Volatile
        var instance: WakeWordService? = null
            private set

        fun wanted(prefs: SharedPreferences) =
            prefs.getBoolean("touchless", false) || prefs.getBoolean("bubble", false) || Routines.hasEventRoutines(prefs)

        /** Starts or stops the service to match the saved settings, and applies them. */
        fun refresh(context: Context) {
            val prefs = context.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
            if (Payments.isOff(context)) return          // stays closed until you open Jarvis again
            val running = instance
            if (!wanted(prefs)) {
                if (running != null) context.stopService(Intent(context, WakeWordService::class.java))
                return
            }
            // Calling this again while running is fine: it re-checks the microphone and applies the settings.
            try {
                context.startForegroundService(Intent(context, WakeWordService::class.java))
            } catch (e: Exception) {
                // Android may refuse to start it from the background; it starts next time Jarvis opens.
            }
        }

        fun start(context: Context) = refresh(context)
        fun stop(context: Context) = refresh(context)
    }

    override val ctx: Context get() = this
    override val prefs: SharedPreferences by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var brain: Brain
    private lateinit var executor: Executor
    private lateinit var overlay: BubbleOverlay
    private lateinit var wake: VoskWake
    private var recognizer: Ears? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var busy = false          // between "Jarvis" and the end of the answer
    private var pauses = 0            // the app screen asked us to stay quiet
    private var mutedByUs = false
    private var micForeground = false
    private var stopAfterSpeech = false

    /** When the Jarvis screen is open, commands are shown there instead. */
    @Volatile
    var screenListener: ((String) -> Unit)? = null

    // ---------------- Lifecycle ----------------

    override fun onCreate() {
        super.onCreate()
        instance = this
        brain = Brain(this)
        overlay = BubbleOverlay(this) { onBubbleTap() }
        wake = VoskWake(this, onWake = { onWake() }, onStatus = { status(it) })
        executor = Executor(
            ctx = this, prefs = prefs, brain = brain,
            show = { overlay.panelReply(it) },
            speak = { text, again -> say(text, again) },
            beforeScreen = { overlay.removePanel() },
            openUi = { part ->
                startActivity(Intent(this, MainActivity::class.java).putExtra("open", part).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
            thinking = { on -> overlay.setState(if (on) JarvisOrb.State.THINKING else JarvisOrb.State.IDLE) }
        )
        tts = TextToSpeech(this, this)
        registerTriggers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.edit().putBoolean("touchless", false).putBoolean("bubble", false).apply()
            if (!wanted(prefs)) { stopSelf(); return START_NOT_STICKY }
        }
        startAsForeground()
        if (Payments.isOff(this)) { stopSelf(); return START_NOT_STICKY }
        applySettings()
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        unregisterTriggers()
        wake.release()
        recognizer?.destroy()
        recognizer = null
        unmuteBeep()
        overlay.release()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun applySettings() {
        if (!wanted(prefs)) { stopSelf(); return }
        tts?.let { if (ttsReady) JarvisVoice.apply(it, prefs) }
        if (Games.resting) {
            recognizer?.cancel(); tts?.stop()
            if (busy) finishTurn()
            overlay.removePanel(); overlay.hideBubble(); wake.stop(); updateNotification()
            return
        }
        if (prefs.getBoolean("bubble", false) && overlay.canDraw()) overlay.showBubble() else overlay.hideBubble()
        if (prefs.getBoolean("touchless", false) && micForeground && hasMic()) resumeWake() else wake.stop()
        updateNotification()
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun notificationText(): String {
        if (Games.resting) return "Resting while you play"
        val parts = mutableListOf<String>()
        if (prefs.getBoolean("touchless", false)) parts += if (micForeground) "listening for jarvis" else "Open Jarvis once to start listening"
        if (prefs.getBoolean("bubble", false)) parts += "Bubble on"
        if (Routines.hasEventRoutines(prefs)) parts += "Routines active"
        return parts.joinToString(" · ").ifBlank { "Ready" }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Jarvis")
            .setContentText(notificationText())
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun updateNotification() {
        try { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification()) } catch (e: Exception) {}
    }

    private fun startAsForeground() {
        val n = buildNotification()
        // Try with the microphone (needed for "Jarvis"); Android only allows this when the app is open.
        micForeground = false
        if (hasMic()) {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIFICATION_ID, n)
                }
                micForeground = true
                return
            } catch (e: Exception) {}
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION_ID, n)
        } catch (e: Exception) {
            stopSelf()
        }
    }

    private fun status(text: String) {
        if (text.isBlank()) { updateNotification(); return }
        try {
            val n = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Jarvis").setContentText(text).setOngoing(true).build()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
        } catch (e: Exception) {}
    }

    // ---------------- Pausing (the app screen is using the mic or talking) ----------------

    fun pause() {
        pauses++
        wake.stop()
        recognizer?.cancel()
    }

    fun resume() {
        if (pauses > 0) pauses--
        if (pauses == 0 && !busy) main.postDelayed({ resumeWake() }, 400)
    }

    fun allowFollowUp() {}

    /** Lets go of the voice engine; it loads again when listening restarts. */
    fun forgetEngine() { recognizer?.destroy(); recognizer = null; wake.release() }

    private fun resumeWake() {
        if (pauses > 0 || busy || Games.resting) return
        if (prefs.getBoolean("touchless", false) && micForeground && hasMic()) wake.start()
    }

    // ---------------- "Jarvis" heard / bubble tapped ----------------

    /** The Gemini-style pop-up can open over other apps once Jarvis may float or control the screen. */
    private fun canOpenPopup() =
        screenListener == null && (android.provider.Settings.canDrawOverlays(this) || JarvisAccessibilityService.instance != null)

    private fun openPopup() {
        wake.stop()
        try { AssistPopupActivity.open(this, listen = true) } catch (e: Exception) {}
        // If Android didn't let the pop-up open, go back to listening for "Jarvis".
        main.postDelayed({ if (pauses == 0 && !busy) resumeWake() }, 4000)
    }

    private fun onWake() {
        if (busy || pauses > 0) return
        if (canOpenPopup()) { openPopup(); return }
        busy = true
        wake.stop()
        overlay.setState(JarvisOrb.State.LISTENING)
        overlay.panelListening()
        main.postDelayed({ if (busy) listenForCommand() }, 200)      // the microphone needs a moment to be free
    }

    private fun onBubbleTap() {
        if (busy) {
            // Tap again to cancel.
            recognizer?.cancel(); tts?.stop(); finishTurn(); return
        }
        if (!hasMic()) {
            Toast.makeText(this, "Open Jarvis and allow the microphone first.", Toast.LENGTH_LONG).show()
            return
        }
        if (canOpenPopup()) { openPopup(); return }
        busy = true
        wake.stop()
        overlay.setState(JarvisOrb.State.LISTENING)
        overlay.panelListening()
        main.postDelayed({ if (busy) listenForCommand() }, 200)      // the microphone needs a moment to be free
    }

    // ---------------- Taking the command (Google speech, beep hidden) ----------------

    private fun listenForCommand() {
        if (!Ears.available(this)) {
            say(Ears.HOW)
            return
        }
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
        muteBeep()
        try {
            r.startListening(i)
        } catch (e: Exception) {
            recognizer?.destroy(); recognizer = null
            unmuteBeep()
            finishTurn()
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { main.postDelayed({ unmuteBeep() }, 350) }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) { overlay.setLevel(rmsdB.coerceIn(0f, 10f) / 10f) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { muteBeep(); overlay.setState(JarvisOrb.State.THINKING) }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let { overlay.panelHeard(it) }
        }

        override fun onError(error: Int) {
            main.postDelayed({ unmuteBeep() }, 300)
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                recognizer?.destroy(); recognizer = null
            }
            overlay.panelReply(Ears.explain(error))
            finishTurn()
        }

        override fun onResults(results: Bundle?) {
            main.postDelayed({ unmuteBeep() }, 300)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (text.isNullOrBlank()) { overlay.panelReply("I didn't catch that."); finishTurn(); return }
            overlay.panelHeard(text)
            val forward = screenListener
            if (forward != null) {
                overlay.removePanel()
                forward(text)
                finishTurn()
            } else {
                executor.run(text)
                // If nothing was spoken, finish now; otherwise speech end finishes the turn.
                main.postDelayed({ if (tts?.isSpeaking != true) finishTurn() }, 2500)
            }
        }
    }

    private fun finishTurn() {
        busy = false
        overlay.setState(JarvisOrb.State.IDLE)
        main.postDelayed({ resumeWake() }, 500)
    }

    // ---------------- Speaking ----------------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val t = tts ?: return
        JarvisVoice.apply(t, prefs)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { afterSpeech(utteranceId) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { afterSpeech(utteranceId) } }
        })
        ttsReady = true
    }

    private fun afterSpeech(id: String?) {
        if (stopAfterSpeech) { stopSelf(); return }
        if (id != null && id.endsWith("-again")) {
            overlay.setState(JarvisOrb.State.LISTENING)
            overlay.panelListening()
            listenForCommand()     // a question was asked: listen for the answer, no wake word needed
        } else {
            finishTurn()
        }
    }

    private fun say(text: String, listenAgain: Boolean = false) {
        if (text.isBlank()) return
        overlay.panelReply(text)
        if (!ttsReady) {
            if (!overlay.canDraw()) Toast.makeText(this, "Jarvis: $text", Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        wake.stop()
        overlay.setState(JarvisOrb.State.SPEAKING)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-" + System.nanoTime() + if (listenAgain) "-again" else "")
    }

    // ---------------- Routines from the service ----------------

    fun runRoutine(r: Routine) {
        overlay.panelHeard("Routine: ${r.name}")
        executor.execute(Reply("Running ${r.name}.", steps = r.actions))
    }

    private var lastHeadphones: Boolean? = null

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val trigger = when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> "charger_on"
                Intent.ACTION_POWER_DISCONNECTED -> "charger_off"
                Intent.ACTION_BATTERY_LOW -> "battery_low"
                else -> return
            }
            Routines.forTrigger(prefs, trigger).forEach { runRoutine(it) }
        }
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = checkHeadphones()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = checkHeadphones()
    }

    private fun headphonesConnected(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val types = mutableSetOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_USB_HEADSET
        )
        if (Build.VERSION.SDK_INT >= 31) types += AudioDeviceInfo.TYPE_BLE_HEADSET
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
    }

    private fun checkHeadphones() {
        val now = headphonesConnected()
        val before = lastHeadphones
        lastHeadphones = now
        if (before == null || before == now) return
        Routines.forTrigger(prefs, if (now) "headphones_on" else "headphones_off").forEach { runRoutine(it) }
    }

    private fun registerTriggers() {
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(powerReceiver, f)
        lastHeadphones = headphonesConnected()
        (getSystemService(AUDIO_SERVICE) as AudioManager).registerAudioDeviceCallback(audioCallback, main)
    }

    private fun unregisterTriggers() {
        try { unregisterReceiver(powerReceiver) } catch (e: Exception) {}
        try { (getSystemService(AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(audioCallback) } catch (e: Exception) {}
    }

    // ---------------- Hiding Google's beep (only around one command, never while music plays) ----------------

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

    // ---------------- Host (what Brain needs) ----------------

    override fun has(permission: String): Boolean = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun askPermissions(permissions: Array<String>, retryCommand: String) {}

    override fun stopSpeaking() { tts?.stop() }

    override fun setTouchless(on: Boolean): String {
        prefs.edit().putBoolean("touchless", on).apply()
        if (!on && !wanted(prefs)) stopAfterSpeech = true else main.postDelayed({ applySettings() }, 3000)
        return if (on) "Touchless mode is on. Just say Jarvis." else "Touchless mode off."
    }

    override fun setBubble(on: Boolean): String {
        if (on && !overlay.canDraw()) return "Open Jarvis and say bubble on, so I can ask for permission to float over apps."
        prefs.edit().putBoolean("bubble", on).apply()
        if (!on && !wanted(prefs)) stopAfterSpeech = true else main.post { applySettings() }
        return if (on) "Bubble on." else "Bubble off."
    }
}
