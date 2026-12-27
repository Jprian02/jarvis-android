package com.jp.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Silent, offline "Jarvis" wake-word listener (Vosk). Unlike Google's speech engine it streams
 * the microphone continuously, so there is no beep every few seconds.
 * The English voice model comes inside the app, so it works without internet from the first launch.
 * A build made without the model downloads it once instead (about 40 MB).
 */
class VoskWake(
    private val ctx: Context,
    private val onWake: () -> Unit,
    private val onStatus: (String) -> Unit
) {

    companion object {
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        /** Similar words are listed so they aren't mistaken for the name. Same list as Jarvis Laptop. */
        private const val WORDS =
            "[\"jarvis\", \"hey jarvis\", \"service\", \"travis\", \"harvest\", \"nervous\", \"charles\", \"java\", \"[unk]\"]"
        private const val SURE = 0.65

        fun modelDir(ctx: Context) = File(ctx.filesDir, "vosk-model")
        fun isModelReady(ctx: Context) = File(modelDir(ctx), ".ready").exists() || bundled(ctx)

        private const val ASSET = "model-en-us"
        private fun bundled(ctx: Context) = try { !ctx.assets.list(ASSET).isNullOrEmpty() } catch (e: Exception) { false }

        /** Copies the bundled model to a real folder the first time (a few seconds). Call off the main thread. */
        fun unpack(ctx: Context) {
            val dir = modelDir(ctx)
            if (File(dir, ".ready").exists() || !bundled(ctx)) return
            dir.deleteRecursively()
            fun copy(from: String, to: File) {
                val inside = ctx.assets.list(from).orEmpty()
                if (inside.isEmpty()) {
                    to.parentFile?.mkdirs()
                    ctx.assets.open(from).use { i -> FileOutputStream(to).use { i.copyTo(it) } }
                } else inside.forEach { copy("$from/$it", File(to, it)) }
            }
            copy(ASSET, dir)
            File(dir, ".ready").writeText("ok")
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    @Volatile private var turn = 0           // a new number stops the loop that is running
    private var running = false
    private var loading = false
    private var wanted = false
    private var lastWake = 0L

    init {
        try { LibVosk.setLogLevel(LogLevel.WARNINGS) } catch (e: Throwable) {}
    }

    val isRunning: Boolean get() = running

    fun start() {
        wanted = true
        if (running) return
        if (model == null) { load(); return }
        running = true
        val me = ++turn
        Thread({ listen(me) }, "jarvis-wake").start()
    }

    fun stop() {
        wanted = false
        running = false
        turn++
    }

    fun release() {
        stop()
        model = null      // shared with Ears, so it stays loaded
    }

    // ---------------- Model download ----------------

    private fun load() {
        if (loading) return
        loading = true
        Thread {
            try {
                val dir = modelDir(ctx)
                if (!isModelReady(ctx)) download(dir)
                val m = Ears.model(ctx)
                main.post {
                    loading = false
                    model = m
                    onStatus("")
                    if (wanted) start()
                }
            } catch (e: Throwable) {
                main.post {
                    loading = false
                    onStatus("The offline voice did not start. Open Setup and tap Offline voice to try again. (${e.message})")
                }
            }
        }.start()
    }

    private fun download(dir: File) {
        main.post { onStatus("Downloading the Jarvis wake word, about 40 MB. One time only…") }
        dir.deleteRecursively()
        dir.mkdirs()
        val zip = File(ctx.cacheDir, "vosk-model.zip")
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode !in 200..299) throw java.io.IOException("HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(zip).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct >= lastPct + 10) {
                                lastPct = pct
                                main.post { onStatus("Downloading the Jarvis wake word… $pct%") }
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        // Unzip, dropping the zip's top-level folder.
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val rel = e.name.substringAfter('/', "")
                if (rel.isEmpty() || rel.contains("..")) continue
                val out = File(dir, rel)
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { zin.copyTo(it) }
                }
            }
        }
        zip.delete()
        File(dir, ".ready").writeText("ok")
    }

    // ---------------- Hearing ----------------

    /**
     * Listens for the name. While the room is silent the speech engine rests, which saves battery,
     * and soft voices are turned up before it hears them.
     */
    @SuppressLint("MissingPermission")
    private fun listen(me: Int) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        var rec: AudioRecord? = null
        var engine: Recognizer? = null
        var problem = false
        var holding = false
        try {
            val m = Ears.take(ctx)
            holding = true
            val r = Recognizer(m, 16000f, WORDS).apply { setWords(true) }
            engine = r
            val size = maxOf(AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 32000)
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("microphone busy")
            rec.startRecording()
            val gate = WakeGate()
            val block = ShortArray(1600)
            while (turn == me) {
                val got = rec.read(block, 0, block.size)
                if (got <= 0) throw IllegalStateException("microphone stopped")
                var called = false
                for (b in gate.feed(if (got == block.size) block else block.copyOf(got)))
                    if (r.acceptWaveForm(b, b.size) && named(r.result)) called = true
                if (gate.pass == WakeGate.Pass.ENDED && named(r.finalResult)) called = true
                if (called) { main.post { if (turn == me) fire() }; break }
            }
        } catch (e: Throwable) {
            problem = true
        } finally {
            try { rec?.stop() } catch (e: Exception) {}
            rec?.release()
            try { engine?.close() } catch (e: Exception) {}
            if (holding) Ears.giveBack()
        }
        // Another app may have taken the microphone: try again shortly.
        if (problem) main.postDelayed({ if (turn == me) { running = false; if (wanted) start() } }, 2000)
    }

    private fun named(json: String): Boolean {
        val words = runCatching { JSONObject(json).optJSONArray("result") }.getOrNull() ?: return false
        return (0 until words.length()).any { words.getJSONObject(it).let { w -> w.optString("word") == "jarvis" && w.optDouble("conf", 0.0) >= SURE } }
    }

    private fun fire() {
        val now = System.currentTimeMillis()
        if (now - lastWake < 1500) { running = false; if (wanted) start(); return }
        lastWake = now
        stop()
        onWake()
    }
}
