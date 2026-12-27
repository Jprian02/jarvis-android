package com.jp.jarvis

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper

/**
 * One shared conversation with Jarvis's AI brain, used by both the app screen and the touchless listener.
 * Asks Ollama on your laptop first when it's connected, then Gemini, then Claude.
 */
object ClaudeChat {

    private val history = mutableListOf<Pair<String, String>>()
    private val main = Handler(Looper.getMainLooper())

    fun usesGemini(prefs: SharedPreferences): Boolean = prefs.getString("gemini_key", "").orEmpty().isNotBlank()

    fun hasKey(prefs: SharedPreferences): Boolean =
        usesGemini(prefs) || prefs.getString("api_key", "").orEmpty().isNotBlank()

    /** Questions can be answered by the laptop's Ollama, or by Gemini or Claude with a key. */
    fun canAnswer(prefs: SharedPreferences): Boolean = Laptop.isSet(prefs) || hasKey(prefs)

    @Volatile private var laptopAwayUntil = 0L

    private fun answer(prefs: SharedPreferences, history: List<Pair<String, String>>): String {
        if (Laptop.isSet(prefs) && System.currentTimeMillis() > laptopAwayUntil) {
            try {
                return Laptop.askBlocking(prefs, history)
            } catch (e: Exception) {
                if (!hasKey(prefs)) throw java.io.IOException("your laptop didn't answer. Check that Jarvis Laptop is open and on the same Wi-Fi.")
                laptopAwayUntil = System.currentTimeMillis() + 120_000   // don't wait for it on every question
            }
        }
        if (!hasKey(prefs)) throw java.io.IOException("your laptop isn't connected right now.")
        return askBlocking(prefs, history)
    }

    fun brainName(prefs: SharedPreferences): String = if (usesGemini(prefs)) "Gemini" else "Claude"

    fun clear() = synchronized(history) { history.clear() }

    /** Blocking text question to whichever brain is set up. Call off the main thread. */
    fun askBlocking(prefs: SharedPreferences, history: List<Pair<String, String>>): String {
        val name = prefs.getString("name", "").orEmpty().ifBlank { "sir" }
        val system = Claude.systemPrompt(name)
        return if (usesGemini(prefs)) {
            val model = prefs.getString("gemini_model", Gemini.DEFAULT_MODEL).orEmpty().ifBlank { Gemini.DEFAULT_MODEL }
            Gemini.ask(prefs.getString("gemini_key", "").orEmpty().trim(), model, history, system)
        } else {
            val model = prefs.getString("model", Claude.DEFAULT_MODEL).orEmpty().ifBlank { Claude.DEFAULT_MODEL }
            Claude.ask(prefs.getString("api_key", "").orEmpty().trim(), model, history, name)
        }
    }

    /** Blocking photo question to whichever brain is set up. Call off the main thread. */
    fun askVisionBlocking(prefs: SharedPreferences, jpeg: ByteArray, prompt: String): String {
        val name = prefs.getString("name", "").orEmpty().ifBlank { "sir" }
        return if (usesGemini(prefs)) {
            val model = prefs.getString("gemini_model", Gemini.DEFAULT_MODEL).orEmpty().ifBlank { Gemini.DEFAULT_MODEL }
            Gemini.askVision(prefs.getString("gemini_key", "").orEmpty().trim(), model, jpeg, prompt, Claude.systemPrompt(name))
        } else {
            val model = prefs.getString("model", Claude.DEFAULT_MODEL).orEmpty().ifBlank { Claude.DEFAULT_MODEL }
            Claude.askVision(prefs.getString("api_key", "").orEmpty().trim(), model, jpeg, prompt, name)
        }
    }

    /** Asks the brain in the background and calls [onDone] on the main thread with the spoken reply. */
    fun ask(prefs: SharedPreferences, text: String, onDone: (String) -> Unit) {
        val snapshot = synchronized(history) {
            while (history.size >= 16) { history.removeAt(0); history.removeAt(0) }
            history.add("user" to text)
            history.toList()
        }
        val brain = if (hasKey(prefs)) brainName(prefs) else "Ollama"
        Thread {
            val result = runCatching { answer(prefs, snapshot) }
            synchronized(history) {
                result.onSuccess { history.add("assistant" to it.ifBlank { "Okay." }) }
                result.onFailure { if (history.isNotEmpty() && history.last().first == "user") history.removeAt(history.size - 1) }
            }
            val reply = result.fold(
                onSuccess = { it.ifBlank { "I don't have an answer for that." } },
                onFailure = { "I couldn't reach $brain: ${it.message}" }
            )
            main.post { onDone(reply) }
        }.start()
    }
}
