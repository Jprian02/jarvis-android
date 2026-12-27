package com.jp.jarvis

import android.content.SharedPreferences
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Picks Jarvis's speaking voice: a calm, deep British English male voice by default
 * (the closest to a classic "Jarvis" sound that the phone's built-in voices offer).
 */
object JarvisVoice {

    // Google text-to-speech British/Indian/US male voices, best first.
    private val PREFERRED = listOf(
        "en-gb-x-rjs", "en-gb-x-gbd", "en-gb-x-gbb",
        "en-in-x-ene", "en-in-x-end", "en-us-x-iom", "en-us-x-iol"
    )

    const val PITCH = 0.85f
    const val RATE = 1.15f

    fun englishVoices(tts: TextToSpeech): List<Voice> =
        (try { tts.voices } catch (e: Exception) { null }).orEmpty()
            .filter { it.locale.language == "en" && !it.features.orEmpty().contains("notInstalled") }
            .sortedBy { (if (it.locale.country != "GB") "1" else "0") + (if (it.isNetworkConnectionRequired) "1" else "0") + it.name }

    /** Applies the saved voice, or the best Jarvis-like one. */
    fun apply(tts: TextToSpeech, prefs: SharedPreferences) {
        val voices = englishVoices(tts)
        val saved = prefs.getString("voice", "").orEmpty()
        val pick = voices.firstOrNull { it.name == saved }
            ?: PREFERRED.firstNotNullOfOrNull { p ->
                voices.firstOrNull { it.name.startsWith(p) && !it.isNetworkConnectionRequired }
                    ?: voices.firstOrNull { it.name.startsWith(p) }
            }
            ?: voices.firstOrNull { it.locale.country == "GB" && !it.isNetworkConnectionRequired }
        try {
            if (pick != null) tts.voice = pick else tts.language = Locale.UK
        } catch (e: Exception) {
            tts.language = Locale.US
        }
        tts.setPitch(prefs.getFloat("voice_pitch", PITCH))
        tts.setSpeechRate(prefs.getFloat("voice_rate", RATE))
    }

    /** A friendly name for the voice list, e.g. "British · rjs (offline)". */
    fun label(v: Voice): String {
        val country = when (v.locale.country) {
            "GB" -> "British"; "IN" -> "Indian"; "US" -> "American"; "AU" -> "Australian"
            else -> v.locale.displayCountry.ifBlank { "English" }
        }
        val id = v.name.substringAfter("-x-", v.name).substringBefore("-")
        val where = if (v.isNetworkConnectionRequired) "online" else "offline"
        return "$country · $id ($where)"
    }
}
