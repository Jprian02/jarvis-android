package com.jp.jarvis

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Deadlines, timetable and attendance. Saved on this phone; works offline. */
class Student(private val prefs: SharedPreferences, private val today: () -> LocalDate = { LocalDate.now() }) {

    private val days = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
    private val months = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
    private val monthPattern = months.joinToString("|") { "$it|${it.take(3)}" }
    private val dayPattern = days.joinToString("|")

    private fun load() = try { JSONObject(prefs.getString("student", "{}").orEmpty()) } catch (e: Exception) { JSONObject() }
    private fun save(o: JSONObject) = prefs.edit().putString("student", o.toString()).apply()
    private fun JSONObject.obj(k: String) = optJSONObject(k) ?: JSONObject().also { put(k, it) }
    private fun JSONObject.list(k: String) = optJSONArray(k) ?: JSONArray().also { put(k, it) }

    /** Finds a day in words. Returns it with the rest of the sentence. */
    fun parseDate(t: String): Pair<LocalDate, String>? {
        val lead = "(?:(?:due|is|by|on|for|before) )*"
        val now = today()
        fun rest(m: MatchResult) = (t.substring(0, m.range.first) + " " + t.substring(m.range.last + 1)).replace(Regex("\\s+"), " ").trim()
        Regex("\\b$lead(day after tomorrow|tomorrow|today|tonight)\\b").find(t)?.let {
            return now.plusDays(when (it.groupValues[1]) { "tomorrow" -> 1L; "day after tomorrow" -> 2L; else -> 0L }) to rest(it)
        }
        Regex("\\b$lead(?:in|after) (\\d+|a) (day|week)s?\\b").find(t)?.let {
            val n = it.groupValues[1].toLongOrNull() ?: 1L
            return now.plusDays(if (it.groupValues[2] == "week") n * 7 else n) to rest(it)
        }
        val a = Regex("\\b$lead(?:the )?(\\d{1,2})(?:st|nd|rd|th)?(?: of)? ($monthPattern)\\b").find(t)
        val b = if (a == null) Regex("\\b$lead($monthPattern) (\\d{1,2})(?:st|nd|rd|th)?\\b").find(t) else null
        (a ?: b)?.let { m ->
            val d = m.groupValues[if (a != null) 1 else 2].toInt()
            val mo = months.indexOfFirst { it.startsWith(m.groupValues[if (a != null) 2 else 1].take(3)) } + 1
            return try {
                val x = LocalDate.of(now.year, mo, d)
                (if (x.isBefore(now)) x.plusYears(1) else x) to rest(m)
            } catch (e: Exception) { null }
        }
        Regex("\\b$lead(?:next |this )?($dayPattern)\\b").find(t)?.let {
            val ahead = Math.floorMod(days.indexOf(it.groupValues[1]) + 1 - now.dayOfWeek.value, 7).let { x -> if (x == 0) 7 else x }
            return now.plusDays(ahead.toLong()) to rest(it)
        }
        return null
    }

    private fun whenText(d: LocalDate): String {
        val n = ChronoUnit.DAYS.between(today(), d)
        return when {
            n == 0L -> "today"
            n == 1L -> "tomorrow"
            n < 0 -> "${-n} day${if (n < -1) "s" else ""} late"
            n < 7 -> "in $n days, on ${d.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}"
            else -> "in $n days, on ${d.dayOfMonth} ${d.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}"
        }
    }

    fun dueText(within: Long = 60): String {
        val l = load().list("due")
        val items = (0 until l.length()).map { l.getJSONObject(it) }
            .map { LocalDate.parse(it.getString("date")) to it.getString("what") }
            .filter { ChronoUnit.DAYS.between(today(), it.first) <= within }.sortedBy { it.first }
        return if (items.isEmpty()) "" else "Coming up: " + items.take(6).joinToString(". ") { "${it.second}, ${whenText(it.first)}" } + "."
    }

    private fun classesText(d: LocalDate, name: String): String {
        val l = load().obj("timetable").optJSONArray(days[d.dayOfWeek.value - 1]) ?: return ""
        return if (l.length() == 0) "" else "Classes $name: " + (0 until l.length()).joinToString(", ") { l.getString(it) } + "."
    }

    private val need get() = prefs.getInt("attendance_min", 75) / 100.0

    private fun attendanceLine(o: JSONObject, s: String): String {
        val x = o.obj("attendance").getJSONArray(s)
        val a = x.getInt(0); val t = x.getInt(1)
        val line = "$s ${if (t == 0) 0 else (100.0 * a / t).roundToInt()} percent, $a of $t"
        if (t > 0 && a.toDouble() / t >= need) {
            val spare = floor(a / need - t + 1e-9).toInt()
            return line + if (spare > 0) ", you can miss $spare more" else ", don't miss the next one"
        }
        return line + ", attend the next ${ceil((need * t - a) / (1 - need) - 1e-9).toInt()} to reach ${(need * 100).roundToInt()}"
    }

    private fun subject(o: JSONObject, name: String): String {
        val n = name.trim().replace(Regex("^(my|the) | (class|period|lecture)$"), "")
        return o.obj("attendance").keys().asSequence().firstOrNull { it == n || it.startsWith(n) || n.startsWith(it) } ?: n
    }

    /** Subjects you have told Jarvis about. */
    fun subjects(): List<String> = load().obj("attendance").keys().asSequence().toList()

    /** Today's classes in the morning, tomorrow's later on, then what is due this week. */
    fun briefing(): String {
        val later = LocalTime.now().hour >= 14
        val o = load().obj("attendance")
        val low = o.keys().asSequence().filter { o.getJSONArray(it).let { x -> x.getInt(1) > 0 && x.getDouble(0) / x.getInt(1) < need } }.toList()
        return listOf(
            classesText(if (later) today().plusDays(1) else today(), if (later) "tomorrow" else "today"),
            dueText(7),
            if (low.isEmpty()) "" else "Low attendance in ${low.joinToString(", ")}."
        ).filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** Returns what to say, or null if this isn't about college. */
    fun handle(t: String): String? {
        val o = load()
        // Attendance
        Regex("^(?:set )?(?:my |the )?(.+?) attendance (?:is|to|as) (\\d+) (?:out of|of|by) (\\d+)$").find(t)?.let {
            val a = it.groupValues[2].toInt(); val n = it.groupValues[3].toInt()
            if (n == 0 || a > n) return "That doesn't add up. Say it like: maths attendance is 18 out of 24."
            val s = subject(o, it.groupValues[1])
            o.obj("attendance").put(s, JSONArray(listOf(a, n))); save(o)
            return "Saved. " + attendanceLine(o, s) + "."
        }
        Regex("^i (?:have )?(attended|went to|missed|skipped|bunked) (?:the |my |today's )?(.+?)(?: (?:class|period|lecture))?(?: today)?$").find(t)?.let {
            val s = subject(o, it.groupValues[2])
            val all = o.obj("attendance")
            // "I missed my bus" isn't a class.
            if (all.has(s) || Regex("\\b(class|period|lecture)\\b").containsMatchIn(t)) {
                val x = all.optJSONArray(s) ?: JSONArray(listOf(0, 0))
                val there = it.groupValues[1] == "attended" || it.groupValues[1] == "went to"
                all.put(s, JSONArray(listOf(x.getInt(0) + (if (there) 1 else 0), x.getInt(1) + 1))); save(o)
                return attendanceLine(o, s) + "."
            }
        }
        Regex("^(?:what(?:'s| is)|how(?:'s| is)|check|show|tell me)?(?: ?my)? ?(?:(.+?) )?attendance$").find(t)?.let {
            val names = o.obj("attendance").keys().asSequence().toList()
            if (names.isEmpty()) return "Tell me a subject first, like: maths attendance is 18 out of 24."
            val s = it.groupValues[1].takeIf { x -> x.isNotEmpty() }?.let { x -> subject(o, x) }
            return (if (s in names) listOf(s!!) else names).joinToString(". ") { x -> attendanceLine(o, x) } + "."
        }
        // Timetable
        Regex("^(?:on |every )?($dayPattern)s? (?:i have|classes are|timetable is) (.+)$").find(t)?.let {
            val items = it.groupValues[2].replace(Regex("\\b([ap])\\.? ?m\\b\\.?"), "$1m").split(Regex(", ?| and then | and | then ")).filter { x -> x.isNotBlank() }.map { part ->
                val m = Regex("^(.+?) at (\\d{1,2})(?:[:. ](\\d{2}))? ?(am|pm)?$").find(part.trim())
                if (m == null) part.trim() else {
                    val h = m.groupValues[2].toInt()
                    val half = m.groupValues[4].ifEmpty { if (h in 7..11) "am" else "pm" }
                    "${m.groupValues[1]} at $h${if (m.groupValues[3].isEmpty()) "" else ":" + m.groupValues[3]} ${half.uppercase()}"
                }
            }
            o.obj("timetable").put(it.groupValues[1], JSONArray(items)); save(o)
            return "Saved for ${it.groupValues[1].replaceFirstChar { c -> c.uppercase() }}: ${items.joinToString(", ")}."
        }
        Regex("^(?:what|which|do i have(?: any)?|show)?(?: are)?(?: my| the)? ?(?:class(?:es)?|timetable)(?: do i have)?(?: (?:on |for )?(today|tomorrow|$dayPattern))?$").find(t)?.let {
            val w = it.groupValues[1].ifEmpty { "today" }
            val d = when (w) {
                "today" -> today()
                "tomorrow" -> today().plusDays(1)
                else -> today().plusDays(Math.floorMod(days.indexOf(w) + 1 - today().dayOfWeek.value, 7).toLong())
            }
            return classesText(d, if (w == "today" || w == "tomorrow") w else "on $w").ifEmpty { "No classes saved for that day. Say: on Monday I have maths at 9 and physics at 11." }
        }
        // Deadlines
        if (Regex("^(what(?:'s| is| are|s)|show|list|any|when(?:'s| is| are))(?: my| the)?(?: next)? ?(due|deadlines?|assignments?|exams?|tests?)( due)?$").matches(t))
            return dueText().ifEmpty { "Nothing is due. Say: DBMS assignment due Friday." }
        Regex("^(?:i (?:have )?(?:finished|submitted|completed)|done with)(?: my| the)? (.+)$").find(t)?.let {
            val l = o.list("due"); val words = it.groupValues[1]
            for (i in 0 until l.length()) {
                val what = l.getJSONObject(i).getString("what")
                if (what.contains(words) || words.contains(what)) { l.remove(i); save(o); return "Nice work. $what is off your list." }
            }
        }
        if (Regex("\\b(assignment|record|project|homework|exam|test|viva|lab|seminar|presentation|submission|report|internal)\\b").containsMatchIn(t) &&
            Regex("\\b(due|deadline|exam|test|viva|submit|submission|add|i have)\\b").containsMatchIn(t) &&
            !Regex("^(what|when|how|who|why|where|remind|tell|open|find|search|call|message|text|type)\\b").containsMatchIn(t)) {
            parseDate(t)?.let { (d, rest) ->
                val what = rest.replace(Regex("\\b(i have|there is|add|new|deadline for|submit|my|an?|the|due|is|on|by)\\b"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { "assignment" }
                val l = o.list("due"); val keep = JSONArray()
                for (i in 0 until l.length()) if (l.getJSONObject(i).getString("what") != what) keep.put(l.getJSONObject(i))
                keep.put(JSONObject().put("what", what).put("date", d.toString()))
                o.put("due", keep); save(o)
                return "Saved: $what, ${whenText(d)}."
            }
        }
        return null
    }
}
