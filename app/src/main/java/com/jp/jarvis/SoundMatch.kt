package com.jp.jarvis

import java.util.Locale

/**
 * Finds the command that sounds most like what was heard, so "tab twenty tree" still means "tap twenty three".
 * It works on sounds, not spelling, and gives up when two commands sound equally close.
 */
class SoundMatch(phrases: Collection<String>) {

    class Hit(val phrase: String, val distance: Float, val margin: Float)

    private val said = phrases.distinct()
    private val sounds = Array(said.size) { sound(said[it]) }

    companion object {
        // Sounds that speech engines and accents mix up. Cheap to swap; everything else costs a full point.
        private val GROUPS = arrayOf("pb", "td", "kg", "sz", "sj", "zj", "fv", "vw", "mn", "lr", "fp", "tj", "bv", "kh")
        private val COST = Array(128) { a -> FloatArray(128) { b -> swap(a.toChar(), b.toChar()) } }

        private fun vowel(c: Char) = c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y'
        private fun swap(a: Char, b: Char): Float = when {
            a == b -> 0f
            vowel(a) && vowel(b) -> 0.3f
            GROUPS.any { a in it && b in it } -> 0.45f
            vowel(a) != vowel(b) -> 1.2f
            else -> 1f
        }
        private fun gap(c: Char): Float = if (vowel(c)) 0.35f else if (c == 'h' || c == 'w' || c == 'r') 0.55f else 0.9f

        /** Rough pronunciation: silent letters gone, one letter per sound, no spaces. */
        fun sound(text: String): String {
            var s = " " + text.lowercase(Locale.ROOT).replace(Regex("[^a-z ]"), " ") + " "
            for ((a, b) in RULES) s = s.replace(a, b)
            val out = StringBuilder()
            for (c in s) if (c != ' ' && (out.isEmpty() || out[out.length - 1] != c)) out.append(c)
            return out.toString()
        }

        private val RULES = listOf(
            "tion" to "shun", "ph" to "f", "ght" to "t", "gh" to "g", " kn" to " n", " wr" to " r", " wh" to " w", "ck" to "k",
            "sch" to "sk", "sh" to "j", "ch" to "j", "th" to "t", "ce" to "se", "ci" to "si", "cy" to "si", "ge " to "j ", "c" to "k", "q" to "k",
            "x" to "ks", "ee" to "i", "ea" to "i", "oo" to "u", "ou" to "u", "ai" to "e", "ay " to "e ", "igh" to "i", "e " to " "
        )

        /** Weighted edit distance divided by length: 0 is identical, about 1 is unrelated. */
        fun distance(a: String, b: String, stopAt: Float = Float.MAX_VALUE): Float {
            if (a.isEmpty() || b.isEmpty()) return 1f
            val size = maxOf(a.length, b.length).toFloat()
            var prev = FloatArray(b.length + 1); var cur = FloatArray(b.length + 1)
            for (j in 1..b.length) prev[j] = prev[j - 1] + gap(b[j - 1])
            for (i in 1..a.length) {
                cur[0] = prev[0] + gap(a[i - 1])
                var low = cur[0]
                val row = COST[a[i - 1].code]
                for (j in 1..b.length) {
                    val v = minOf(prev[j - 1] + row[b[j - 1].code], prev[j] + gap(a[i - 1]), cur[j - 1] + gap(b[j - 1]))
                    cur[j] = v
                    if (v < low) low = v
                }
                if (low / size > stopAt) return 1f
                val t = prev; prev = cur; cur = t
            }
            return prev[b.length] / size
        }
    }

    /** The closest phrase, and how far behind the next different one is. */
    fun best(heard: String): Hit? {
        val h = sound(heard)
        if (h.length < 2) return null
        var at = -1; var first = 1f; var second = 1f
        for (i in sounds.indices) {
            val d = distance(h, sounds[i], second)
            if (d < first) { second = first; first = d; at = i } else if (d < second) second = d
        }
        return if (at < 0) null else Hit(said[at], first, second - first)
    }
}
