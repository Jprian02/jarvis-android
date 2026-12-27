package com.jp.jarvis

import android.content.Context
import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig

/**
 * The stronger offline voice engine (Zipformer, through sherpa-onnx). It writes down whole sentences and can be
 * told which names to expect. It is big, so it is loaded only when needed and let go after two quiet minutes.
 */
object ClearVoice {

    private const val DIR = "hd"
    private const val KEEP_MS = 120_000L
    private var engine: OfflineRecognizer? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val letGo = Runnable { Thread({ unload() }, "jarvis-clear-free").start() }

    fun config(dir: String, threads: Int) = OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig("$dir/encoder.onnx", "$dir/decoder.onnx", "$dir/joiner.onnx"),
            tokens = "$dir/tokens.txt", numThreads = threads, modelingUnit = "bpe", bpeVocab = "$dir/bpe.vocab"
        ),
        decodingMethod = "modified_beam_search", maxActivePaths = 4, hotwordsScore = 2.5f
    )

    private fun key(ctx: Context) =
        "clear_tries_" + try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }

    /** Is it in this build, and has it not crashed twice on this phone? */
    fun available(ctx: Context): Boolean {
        val inside = try { ctx.assets.list(DIR).orEmpty().contains("encoder.onnx") } catch (e: Exception) { false }
        return inside && ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).getInt(key(ctx), 0) < 2
    }

    fun allowRetry(ctx: Context) = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().putInt(key(ctx), 0).apply()

    /** Loads the engine; takes a second or so the first time. Call off the main thread. */
    @Synchronized
    fun prepare(ctx: Context) {
        if (engine != null || !available(ctx)) return
        val p = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        p.edit().putInt(key(ctx), p.getInt(key(ctx), 0) + 1).commit()          // cleared again once it has loaded
        val assets: AssetManager = ctx.assets
        engine = OfflineRecognizer(assets, config(DIR, minOf(4, maxOf(2, Runtime.getRuntime().availableProcessors() / 2))))
        p.edit().putInt(key(ctx), 0).commit()
        main.removeCallbacks(letGo); main.postDelayed(letGo, KEEP_MS)
    }

    /** What was said, or null if this engine can't be used. */
    @Synchronized
    fun write(ctx: Context, voice: ShortArray, hints: String): String? {
        prepare(ctx)
        val e = engine ?: return null
        main.removeCallbacks(letGo)
        try { return write(e, voice, hints) } finally { main.postDelayed(letGo, KEEP_MS) }
    }

    fun write(e: OfflineRecognizer, voice: ShortArray, hints: String): String {
        val s = if (hints.isBlank()) e.createStream() else e.createStream(hints)
        try {
            s.acceptWaveform(FloatArray(voice.size) { voice[it] / 32768f }, 16000)
            e.decode(s)
            return e.getResult(s).text
        } finally { s.release() }
    }

    @Synchronized
    fun unload() { engine?.release(); engine = null }
}
