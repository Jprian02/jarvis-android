package com.jp.jarvis

import java.util.Calendar
import java.util.Locale

/** Small helpers that turn spoken phrases into numbers: clock times, durations and maths. */
object Parsers {

    private val wordNumbers = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11,
        "twelve" to 12, "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40,
        "forty five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90
    )

    private val numberPattern =
        "\\d+(?:\\.\\d+)?|forty five|" + wordNumbers.keys.filter { it != "forty five" }.joinToString("|")

    private val durationRegex = Regex(
        "\\b($numberPattern)\\s*(hours?|hrs?|hr|minutes?|mins?|min|seconds?|secs?|sec)\\b(\\s+and\\s+a\\s+half)?"
    )

    /** "5 minutes", "an hour and 30 minutes", "half an hour", "1.5 hours" -> seconds. */
    fun duration(text: String): Int? {
        val s = text.lowercase(Locale.ROOT)
        var total = 0.0
        var found = false
        if (Regex("\\bhalf an? hour\\b").containsMatchIn(s)) {
            total += 1800; found = true
        }
        for (m in durationRegex.findAll(s)) {
            val raw = m.groupValues[1]
            val n = raw.toDoubleOrNull() ?: wordNumbers[raw]?.toDouble() ?: continue
            val unit = when {
                m.groupValues[2].startsWith("h") -> 3600.0
                m.groupValues[2].startsWith("m") -> 60.0
                else -> 1.0
            }
            var value = n * unit
            if (m.groupValues[3].isNotEmpty()) value += unit / 2
            total += value
            found = true
        }
        return if (found && total > 0) total.toInt() else null
    }

    private val timeRegex =
        Regex("\\b(\\d{1,2})(?:[:.](\\d{2}))?\\s*(a\\.?\\s?m\\.?|p\\.?\\s?m\\.?)?(?=\\W|$)")

    /**
     * Finds a clock time like "6:30 am", "7 pm", "at 9", "18:45", "noon".
     * Returns hour (0-23) and minute.
     */
    fun time(text: String): Pair<Int, Int>? {
        val s = text.lowercase(Locale.ROOT)
        if (Regex("\\bnoon\\b").containsMatchIn(s)) return 12 to 0
        if (Regex("\\bmidnight\\b").containsMatchIn(s)) return 0 to 0

        for (m in timeRegex.findAll(s)) {
            val hasMinutes = m.groupValues[2].isNotEmpty()
            val ampm = m.groupValues[3].replace(".", "").replace(" ", "")
            val before = s.substring(0, m.range.first)
            val introduced = Regex("(at|for|to|by|till|until)\\s*$").containsMatchIn(before)
            // Skip numbers that are clearly not times ("in 5 minutes")
            val after = s.substring(m.range.last + 1)
            if (Regex("^\\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b").containsMatchIn(after)) continue
            if (!hasMinutes && ampm.isEmpty() && !introduced) continue

            var h = m.groupValues[1].toInt()
            val min = if (hasMinutes) m.groupValues[2].toInt() else 0
            if (h > 23 || min > 59) continue

            when {
                ampm == "pm" -> if (h < 12) h += 12
                ampm == "am" -> if (h == 12) h = 0
                h <= 12 && Regex("\\b(evening|night|tonight|afternoon)\\b").containsMatchIn(s) -> if (h < 12) h += 12
                h <= 12 && Regex("\\bmorning\\b").containsMatchIn(s) -> if (h == 12) h = 0
                h in 1..12 -> {
                    // No am/pm said: pick whichever of AM/PM comes next.
                    val now = Calendar.getInstance()
                    val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                    val amH = if (h == 12) 0 else h
                    val pmH = if (h == 12) 12 else h + 12
                    val amMin = amH * 60 + min
                    val pmMin = pmH * 60 + min
                    val amWait = (amMin - nowMin + 1440) % 1440
                    val pmWait = (pmMin - nowMin + 1440) % 1440
                    h = if (amWait <= pmWait) amH else pmH
                }
            }
            return h to min
        }
        return null
    }

    fun formatTime(h: Int, m: Int): String {
        val ampm = if (h < 12) "AM" else "PM"
        val h12 = when {
            h == 0 -> 12
            h > 12 -> h - 12
            else -> h
        }
        return String.format(Locale.US, "%d:%02d %s", h12, m, ampm)
    }

    fun spellDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        val parts = mutableListOf<String>()
        if (h > 0) parts += "$h hour" + if (h == 1) "" else "s"
        if (m > 0) parts += "$m minute" + if (m == 1) "" else "s"
        if (s > 0) parts += "$s second" + if (s == 1) "" else "s"
        return parts.joinToString(" and ")
    }

    fun formatNumber(v: Double): String {
        if (v == Math.floor(v) && Math.abs(v) < 1e15) return v.toLong().toString()
        return String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')
    }

    /** Evaluates + - * / ^ and brackets. Returns null if it isn't valid maths. */
    fun eval(expression: String): Double? = try {
        ExprParser(expression.replace(" ", "")).parse()
    } catch (e: Exception) {
        null
    }

    private class ExprParser(private val s: String) {
        private var i = 0

        fun parse(): Double {
            val v = expr()
            if (i != s.length) throw IllegalArgumentException("Unexpected input")
            return v
        }

        private fun expr(): Double {
            var v = term()
            while (i < s.length) {
                when (s[i]) {
                    '+' -> { i++; v += term() }
                    '-' -> { i++; v -= term() }
                    else -> return v
                }
            }
            return v
        }

        private fun term(): Double {
            var v = factor()
            while (i < s.length) {
                when (s[i]) {
                    '*' -> { i++; v *= factor() }
                    '/' -> {
                        i++
                        val d = factor()
                        if (d == 0.0) throw ArithmeticException("Divide by zero")
                        v /= d
                    }
                    else -> return v
                }
            }
            return v
        }

        private fun factor(): Double {
            val base = unary()
            if (i < s.length && s[i] == '^') {
                i++
                return Math.pow(base, factor())
            }
            return base
        }

        private fun unary(): Double {
            if (i < s.length && s[i] == '-') { i++; return -unary() }
            if (i < s.length && s[i] == '+') { i++; return unary() }
            return atom()
        }

        private fun atom(): Double {
            if (i < s.length && s[i] == '(') {
                i++
                val v = expr()
                if (i >= s.length || s[i] != ')') throw IllegalArgumentException("Missing )")
                i++
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) throw IllegalArgumentException("Expected a number")
            return s.substring(start, i).toDouble()
        }
    }
}
