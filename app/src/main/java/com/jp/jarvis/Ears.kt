package com.jp.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.FutureTask
import kotlin.math.ln

/**
 * Turns your voice into words. With internet it uses Google (Indian English); without it, or with
 * "Always offline" on, it uses the speech model stored on this phone. Same callbacks either way.
 */
class Ears(private val ctx: Context) {

    companion object {
        private const val RATE = 16000

        fun online(ctx: Context): Boolean = try { checkOnline(ctx) } catch (e: Exception) { false }

        private fun checkOnline(ctx: Context): Boolean {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            val c = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
            return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }

        private fun offlineOnly(ctx: Context) =
            ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).getBoolean("offline_only", false)

        /** How many recordings are using the engine right now. */
        private val using = java.util.concurrent.atomic.AtomicInteger()

        /** Frees the engine's memory, unless it is being used this moment. */
        @Synchronized
        fun unload() {
            if (using.get() > 0) return
            try { shared?.close() } catch (e: Throwable) {}
            shared = null
        }

        /** The engine, which can't be freed until [giveBack] is called. */
        @Synchronized
        fun take(ctx: Context): Model { val m = model(ctx); using.incrementAndGet(); return m }
        fun giveBack() { using.decrementAndGet() }

        /** Counts crashes while loading. Starts again at zero whenever Jarvis is updated. */
        private fun triesKey(ctx: Context) =
            "voice_tries_" + try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }

        /** False after the offline voice has crashed twice while loading. */
        fun usable(ctx: Context) = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).getInt(triesKey(ctx), 0) < 2

        /** Setup uses this to try the offline voice again. */
        fun allowRetry(ctx: Context) {
            ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().putInt(triesKey(ctx), 0).apply()
        }

        private fun useOffline(ctx: Context) =
            VoskWake.isModelReady(ctx) && usable(ctx) && (offlineOnly(ctx) || !online(ctx) || !SpeechRecognizer.isRecognitionAvailable(ctx))

        /** What went wrong, in words. */
        fun explain(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH -> "I heard you, but didn't catch the words. Say it once more."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't hear anything."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> "The internet is too weak for online listening."
            SpeechRecognizer.ERROR_AUDIO -> "Another app is using the microphone."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow the microphone for Jarvis first."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The listener was busy. Try again."
            else -> "Listening didn't start. Try again."
        }

        /** Can Jarvis hear you right now, one way or the other? */
        fun available(ctx: Context) = VoskWake.isModelReady(ctx) || SpeechRecognizer.isRecognitionAvailable(ctx)

        const val HOW = "I need the offline voice for that. Connect to the internet once, then tap Setup and choose Offline voice."

        private var shared: Model? = null

        /** One copy of the speech model for the whole app (it takes a lot of memory). */
        @Synchronized
        fun model(ctx: Context): Model = shared ?: run {
            val p = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
            // Two crashes in a row while loading: leave the offline voice off instead of crashing again.
            val key = triesKey(ctx)
            val tries = p.getInt(key, 0)
            if (tries >= 2) throw IllegalStateException("The offline voice doesn't run on this phone yet.")
            VoskWake.unpack(ctx)
            p.edit().putInt(key, tries + 1).commit()
            val m = Model(VoskWake.modelDir(ctx).absolutePath)
            p.edit().putInt(key, 0).commit()
            if (m.pointer == null) throw IllegalStateException("The offline voice files didn't load.")
            m.also { shared = it }
        }

        /** Gets the offline voice ready in the background, so the first command isn't slow. */
        fun warmUp(ctx: Context) {
            val app = ctx.applicationContext
            Thread {
                try { Commands.get(app) } catch (e: Throwable) {}
                try { if (shared == null && useOffline(app)) model(app) } catch (e: Throwable) {}
            }.start()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var google: SpeechRecognizer? = null
    private var client: RecognitionListener? = null
    @Volatile private var run = 0          // a new number cancels the recording that is under way

    fun setRecognitionListener(l: RecognitionListener) { client = l }

    fun startListening(i: Intent) {
        cancel()
        if (useOffline(ctx)) { startOffline(); return }
        val g = google ?: SpeechRecognizer.createSpeechRecognizer(ctx).also { google = it }
        g.setRecognitionListener(GoogleListener())
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        g.startListening(i)
        watch()
    }

    /** Google sometimes never answers on a weak connection. After ten silent seconds, listen offline instead. */
    private val stuck = Runnable {
        google?.destroy(); google = null
        if (VoskWake.isModelReady(ctx) && usable(ctx)) startOffline() else client?.onError(SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
    }
    private fun watch() { main.removeCallbacks(stuck); main.postDelayed(stuck, 10_000) }

    fun cancel() {
        main.removeCallbacks(stuck)
        run++
        google?.cancel()
    }

    fun destroy() {
        main.removeCallbacks(stuck)
        run++
        google?.destroy()
        google = null
        client = null
    }

    /** Passes Google's callbacks on; if the network fails, listens again with the offline voice. */
    private inner class GoogleListener : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { watch(); client?.onReadyForSpeech(params) }
        override fun onBeginningOfSpeech() { watch(); client?.onBeginningOfSpeech() }
        override fun onRmsChanged(rmsdB: Float) { client?.onRmsChanged(rmsdB) }
        override fun onBufferReceived(buffer: ByteArray?) { client?.onBufferReceived(buffer) }
        override fun onEndOfSpeech() { watch(); client?.onEndOfSpeech() }
        override fun onError(error: Int) {
            main.removeCallbacks(stuck)
            val network = error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                error == SpeechRecognizer.ERROR_SERVER
            if (network && VoskWake.isModelReady(ctx) && usable(ctx)) startOffline() else client?.onError(error)
        }
        override fun onResults(results: Bundle?) {
            main.removeCallbacks(stuck)
            val me = run
            val guesses = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().toList()
            // Google gives its best guesses; choose the one that is really a command.
            Thread {
                val best = try { Commands.get(ctx).pick(guesses) } catch (e: Exception) { guesses.firstOrNull().orEmpty() }
                main.post { if (run == me) client?.onResults(bundle(best)) }
            }.start()
        }
        override fun onPartialResults(partialResults: Bundle?) { watch(); client?.onPartialResults(partialResults) }
        override fun onEvent(eventType: Int, params: Bundle?) { client?.onEvent(eventType, params) }
    }

    // ---------------- Offline ----------------

    private fun bundle(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    @SuppressLint("MissingPermission")       // every screen checks the microphone permission first
    private fun startOffline() {
        val me = ++run
        fun tell(what: (RecognitionListener) -> Unit) = main.post { if (run == me) client?.let(what) }
        Thread({
            var rec: AudioRecord? = null
            var engine: Recognizer? = null
            var holding = false
            var making: FutureTask<Pair<Commands, Recognizer>>? = null
            try {
                val m = take(ctx)                             // loaded before the microphone opens
                holding = true
                val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), RATE * 4)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
                if (rec.state != AudioRecord.STATE_INITIALIZED) { tell { it.onError(SpeechRecognizer.ERROR_AUDIO) }; return@Thread }
                rec.startRecording()
                tell { it.onReadyForSpeech(null) }

                // Get the command list ready while you are still talking.
                val ready = FutureTask {
                    val c = Commands.get(ctx)
                    c to Recognizer(m, RATE.toFloat(), JSONArray(c.spoken.keys + "[unk]").toString()).apply { setWords(true) }
                }
                making = ready
                Thread(ready, "jarvis-commands").start()
                Thread({ try { ClearVoice.prepare(ctx) } catch (e: Throwable) {} }, "jarvis-clear").start()

                val all = ShortArray(RATE * 14)
                var n = 0
                val block = ShortArray(RATE / 10)
                val talk = TalkDetector()
                while (run == me && n + block.size <= all.size) {
                    val got = rec.read(block, 0, block.size)
                    if (got <= 0) break
                    System.arraycopy(block, 0, all, n, got); n += got
                    val before = talk.state
                    val rms = Loudness.rms(block, got)
                    val now = talk.feed(rms)
                    if (before == TalkDetector.State.WAITING && now == TalkDetector.State.TALKING) tell { it.onBeginningOfSpeech() }
                    tell { it.onRmsChanged((3 * ln(rms / 60f + 1f)).coerceIn(0f, 10f)) }
                    if (now == TalkDetector.State.DONE || now == TalkDetector.State.NOTHING) break
                }
                rec.stop()
                rec.release(); rec = null
                tell { it.onEndOfSpeech() }
                val (commands, first) = ready.get()
                engine = first; making = null
                if (run != me) return@Thread
                if (talk.state == TalkDetector.State.WAITING || talk.state == TalkDetector.State.NOTHING) {
                    tell { it.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }; return@Thread
                }

                // Soft and loud voices are made equally strong, then checked against the commands first.
                val voice = Loudness.level(all, n)
                val (heard, sure) = hear(first, voice)
                var text = commands.certain(heard, sure)
                if (text == null && run == me) {
                    val written = try { ClearVoice.write(ctx, voice, commands.hints) } catch (e: Throwable) { null }
                    text = if (written != null) commands.decide(heard, sure, written) else commands.fromCommands(heard, sure)
                }
                if (text == null && run == me) {
                    // This build or phone has no stronger engine: let the quick one write it down.
                    first.close(); engine = null
                    val free = Recognizer(m, RATE.toFloat()); engine = free
                    text = commands.fromDictation(hear(free, voice).first, heard, sure)
                }
                val said = text.orEmpty()
                if (said.isBlank()) tell { it.onError(SpeechRecognizer.ERROR_NO_MATCH) } else tell { it.onResults(bundle(said)) }
            } catch (e: Throwable) {
                tell { it.onError(SpeechRecognizer.ERROR_CLIENT) }
            } finally {
                try { rec?.release() } catch (e: Exception) {}
                try { making?.get()?.second?.close() } catch (e: Exception) {}
                try { engine?.close() } catch (e: Exception) {}
                if (holding) giveBack()
            }
        }, "jarvis-ears").start()
    }

    /** Runs a whole recording through the engine: the words, and how sure it is (0 to 1). */
    private fun hear(r: Recognizer, voice: ShortArray): Pair<String, Double> {
        val words = StringBuilder(); var total = 0.0; var count = 0
        fun take(json: String) {
            val o = JSONObject(json)
            words.append(' ').append(o.optString("text"))
            val list = o.optJSONArray("result") ?: return
            for (k in 0 until list.length()) { total += list.getJSONObject(k).optDouble("conf", 0.0); count++ }
        }
        var at = 0
        while (at < voice.size) {
            val end = minOf(at + 8000, voice.size)
            if (r.acceptWaveForm(voice.copyOfRange(at, end), end - at)) take(r.result)
            at = end
        }
        take(r.finalResult)
        return words.toString().replace(Regex("\\s+"), " ").trim() to (if (count == 0) 0.0 else total / count)
    }
}
