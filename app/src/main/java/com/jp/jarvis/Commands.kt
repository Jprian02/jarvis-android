package com.jp.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract
import java.util.Locale

/**
 * Everything Jarvis expects to hear: his commands, plus the apps, contacts and subjects on this phone.
 * The offline voice listens for these, and Google's answers are checked against them.
 */
class Commands(private val apps: List<String>, private val contacts: List<String>, private val subjects: List<String>) {

    /** What the speech engine should listen for -> the command it stands for. */
    val spoken = LinkedHashMap<String, String>()
    private val known: Set<String>
    private val matcher: SoundMatch

    init {
        val real = LinkedHashSet<String>()
        val numbers = numberWords()
        fun add(p: String) {
            if (!real.add(p)) return
            val spellings = SPELLINGS.entries.firstOrNull { p.contains(Regex("\\b${it.key}\\b")) }
            if (spellings == null) spoken[p] = p
            else spellings.value.forEach { spoken[p.replace(spellings.key, it)] = p }
        }
        for (p in PHRASES.split("|")) when {
            p.contains("{n}") -> numbers.forEach { add(p.replace("{n}", it)) }
            p.contains("{d}") -> DAYS.forEach { add(p.replace("{d}", it)) }
            p.contains("{t}") -> for (h in 1..12) for (m in MINUTES) for (half in listOf("am", "pm"))
                add(p.replace("{t}", (UNITS_LIST[h] + " " + m).trim() + " " + half))
            else -> add(p)
        }
        for (a in apps) { add("open $a"); add("close $a") }
        for (c in contacts) { add("call $c"); add("message $c") }
        for (s in (subjects + SUBJECTS).distinct()) {
            add("$s attendance"); add("i missed $s class"); add("i attended $s class")
            for (k in listOf("assignment", "record", "exam", "test")) for (d in DAYS + "today" + "tomorrow") add("$s $k due $d")
        }
        known = real
        matcher = SoundMatch(real)
    }

    /** The command a set of heard words stands for, or null. */
    fun exact(heard: String): String? = spoken[heard] ?: heard.takeIf { it in known }

    /** Google gives several guesses. Prefer one that is really a command; otherwise trust its first. */
    fun pick(guesses: List<String>): String {
        val first = guesses.firstOrNull { it.isNotBlank() } ?: return ""
        for (g in guesses) {
            val w = words(g)
            val c = exact(w) ?: continue
            return if (c == w) g else tidy(c)
        }
        if (first.any { it.isDigit() } || OPEN_ENDED.containsMatchIn(first.lowercase(Locale.ROOT) + " ")) return first
        val hit = guesses.take(3).mapNotNull { matcher.best(it) }.minByOrNull { it.distance } ?: return first
        return if (hit.distance <= 0.10f && hit.margin >= 0.03f) tidy(hit.phrase) else first
    }

    /** Sure enough to act at once, without asking the stronger engine. */
    fun certain(heard: String, sure: Double): String? = if (sure >= 0.95) fromCommands(heard, sure) else null

    /** Offline: [heard] matched against the commands with confidence [sure]. Null means listen as plain dictation. */
    fun fromCommands(heard: String, sure: Double): String? {
        val c = exact(heard) ?: return null
        // Names are the easiest thing to mishear, so calls and messages are never sent straight through.
        return if (sure >= 0.6 && !c.startsWith("message ") && !c.startsWith("call ")) tidy(c) else null
    }

    /** Offline, second try: plain dictation, repaired if it sounds like a command. */
    fun fromDictation(free: String, heard: String, sure: Double): String = askFirst(repair(free, heard, sure))

    private fun repair(free: String, heard: String, sure: Double): String {
        val command = exact(heard)
        val text = tidy(free)
        if (command != null && command.startsWith("message ") && sure >= 0.5) {
            val body = Regex("\\b(?:saying|that|say)\\b (.+)$").find(text)?.groupValues?.get(1)
            return if (body != null) "$command saying $body" else command
        }
        if (text.startsWith("call ") && command == null) {
            val hit = matcher.best(free)
            return if (hit != null && hit.phrase.startsWith("call ") && hit.distance <= 0.27f) DID_YOU_MEAN + hit.phrase else text
        }
        if (command != null && sure >= 0.45) return DID_YOU_MEAN + tidy(command)
        if (OPEN_ENDED.containsMatchIn("$text ")) return text
        val hit = matcher.best(free) ?: return text
        return when {
            hit.distance <= 0.12f && hit.margin >= 0.03f -> tidy(hit.phrase)
            hit.distance <= 0.27f && hit.margin >= 0.02f -> DID_YOU_MEAN + tidy(hit.phrase)
            else -> text
        }
    }

    /**
     * Words the stronger voice engine should lean towards: your contacts, apps and subjects, and how commands begin.
     * Built once; the engine takes them as "ONE THING/ANOTHER THING".
     */
    val hints: String by lazy {
        val out = LinkedHashSet<String>()
        for (c in contacts) { out += c; out += "call $c"; out += "message $c" }
        for (a in apps) { out += "open $a"; out += "close $a" }
        for (s in subjects + SUBJECTS) { out += "$s attendance"; out += "i missed $s class"; out += "$s assignment due" }
        PHRASES.split("|").filter { '{' !in it && ' ' in it }.forEach { out += it }
        out += listOf("turn on", "turn off", "set alarm for", "wake me up at", "timer for", "tap", "volume", "brightness", "percent", "whatsapp", "youtube",
            "wifi", "bluetooth", "remind me to", "remind me to submit", "saying", "do i have class", "long press", "double tap", "assignment due", "attendance")
        out.joinToString("/") { it.uppercase(Locale.ROOT).replace(Regex("[^A-Z' ]"), " ").trim() }
    }

    /**
     * Two engines, one answer. [heard]/[sure] come from the quick engine that only knows the commands;
     * [better] is what the stronger one wrote down. When they disagree Jarvis asks instead of guessing.
     */
    fun decide(heard: String, sure: Double, better: String): String = askFirst(settle(heard, sure, better))

    /** Whatever way it was understood, nobody is called or messaged from offline listening without a "yes". */
    private fun askFirst(t: String): String = if (Regex("^(call|message) \\S").containsMatchIn(t)) DID_YOU_MEAN + t else t

    private fun settle(heard: String, sure: Double, better: String): String {
        val quick = exact(heard)
        val written = words(better)
        val text = tidy(written)
        if (written.isEmpty()) return if (quick != null && sure >= 0.6) DID_YOU_MEAN + tidy(quick) else ""

        // People first: a name must come from the engine that knows names, and calls always ask.
        val who = Regex("^(call|message|text)\\b ?(.*)$").find(written)
        if (who != null) {
            val calling = who.groupValues[1] == "call"
            val parts = who.groupValues[2].split(Regex(" (?:saying|that) "), 2)
            val hit = matcher.best((if (calling) "call " else "message ") + parts[0])
            val name = hit?.takeIf { it.distance <= 0.24f && it.phrase.startsWith(if (calling) "call " else "message ") }?.phrase ?: return text
            return DID_YOU_MEAN + if (!calling && parts.size > 1) "$name saying ${tidy(parts[1])}" else name
        }
        val same = exact(written)
        if (same != null) {
            if (quick == null || quick == same || sure < 0.9) return tidy(same)
        }
        val named = quick != null && (quick.startsWith("call ") || quick.startsWith("message "))
        if (quick != null && !named) {
            val apart = SoundMatch.distance(SoundMatch.sound(written), SoundMatch.sound(quick))
            if (sure >= 0.6 && apart <= 0.42f) return tidy(quick)
            if (sure >= 0.9 && apart <= 0.6f) return DID_YOU_MEAN + tidy(quick)
        }
        if (OPEN_ENDED.containsMatchIn("$text ")) return text
        val hit = matcher.best(written) ?: return text
        return when {
            hit.distance <= 0.14f && hit.margin >= 0.03f -> tidy(hit.phrase)
            hit.distance <= 0.27f && hit.margin >= 0.02f -> DID_YOU_MEAN + tidy(hit.phrase)
            else -> text
        }
    }

    companion object {
        const val DID_YOU_MEAN = "did you mean "

        private val DAYS = "monday tuesday wednesday thursday friday saturday sunday".split(" ")
        private val MINUTES = "|five|ten|fifteen|twenty|twenty five|thirty|thirty five|forty|forty five|fifty|fifty five".split("|")
        private val SUBJECTS = "maths physics chemistry english dbms python java networks".split(" ")

        /** {n} is any number, {d} a day, {t} a time. */
        private const val PHRASES = "go back|go home|scroll down|scroll up|scroll to the top|scroll to the bottom|swipe left|swipe right|next page|" +
        "show numbers|hide numbers|tap {n}|tap number {n}|long press {n}|double tap {n}|recent apps|open notifications|show notifications|" +
        "quick settings|split screen|lock the phone|lock the screen|take a screenshot|screenshot|read the screen|clear text|" +
        "turn on the flashlight|turn off the flashlight|flashlight on|flashlight off|turn on the torch|turn off the torch|torch on|torch off|" +
        "turn on wifi|turn off wifi|turn on bluetooth|turn off bluetooth|turn on mobile data|turn off mobile data|turn on airplane mode|" +
        "turn off airplane mode|turn on hotspot|turn off hotspot|turn on location|turn off location|turn on auto rotate|turn off auto rotate|" +
        "volume {n}|volume {n} percent|set volume to {n}|volume up|volume down|mute|louder|quieter|brightness {n}|brightness {n} percent|brightness up|" +
        "brightness down|full brightness|silent mode|vibrate mode|do not disturb on|do not disturb off|" +
        "play music|pause|pause the music|resume|stop the music|next song|previous song|skip|" +
        "open camera|open settings|open the camera|take a photo|" +
        "what time is it|what is the time|what's the time|what is the date|what day is it|battery|battery level|how much battery|" +
        "set alarm for {t}|set an alarm for {t}|wake me up at {t}|wake me at {t}|" +
            "timer for {n} minutes|set a timer for {n} minutes|timer for {n} seconds|start a timer for {n} minutes|" +
        "study for {n} minutes|start study timer|good morning|good afternoon|good evening|good night|briefing|brief me|" +
        "what is due|what's due|my attendance|what classes do i have today|what classes do i have tomorrow|do i have class today|" +
        "do i have class on {d}|bubble on|bubble off|stop|cancel|yes|no|okay|help|" +
        "remind me to|take a note|read my notes|call|message|type|search for|play"

        /** After these you can say anything, so what you said is kept word for word. */
        private val OPEN_ENDED = Regex("^(remind me|take a note|note|message|text|send|type|search|google|call|play|navigate|directions|translate|what is|what are|who|why|how|where|when|explain|tell me|on (mon|tues|wednes|thurs|fri|satur|sun)day)\\b")

        /** Names the voice model spells differently. */
        private val SPELLINGS = linkedMapOf(
            "whatsapp" to listOf("what sap", "what's app"), "youtube" to listOf("you tube"), "bluetooth" to listOf("blue tooth"),
            "wifi" to listOf("why fi"), "flashlight" to listOf("flash light"), "spotify" to listOf("spot if i"),
            "telegram" to listOf("tele gram"), "gmail" to listOf("g mail"), "netflix" to listOf("net flicks"),
            "hotstar" to listOf("hot star"), "hotspot" to listOf("hot spot"), "phonepe" to listOf("phone pay"), "paytm" to listOf("pay t m"),
            "flipkart" to listOf("flip cart"), "snapchat" to listOf("snap chat"), "truecaller" to listOf("true caller"),
            "zomato" to listOf("so motto"), "swiggy" to listOf("swig e"), "linkedin" to listOf("linked in"), "dbms" to listOf("d b m s")
        )

        /** Heard spelling -> the real word, for plain dictation. */
        private val SOUNDS_LIKE = SPELLINGS.flatMap { (name, heard) -> heard.map { it to name } }.toMap() + mapOf(
            "whats up" to "whatsapp", "spot a fire" to "spotify", "spotted fi" to "spotify", "insta gram" to "instagram", "wi fi" to "wifi", "wi-fi" to "wifi"
        )

        private val UNITS_LIST = ("zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen " +
            "sixteen seventeen eighteen nineteen").split(" ")
        private val UNITS = UNITS_LIST.withIndex().associate { it.value to it.index }
        private val TENS = "twenty thirty forty fifty sixty seventy eighty ninety".split(" ").withIndex().associate { it.value to (it.index + 2) * 10 }

        /** "volume forty five" -> "volume 45", "at six thirty pm" -> "at 6:30 pm", "spot if i" -> "spotify". */
        fun tidy(heard: String): String {
            var s = " " + heard.lowercase(Locale.ROOT).replace("[unk]", " ")
                .replace(Regex("\\b(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|thirty|forty|\\d+) ([ap]) m\\b"), "$1 $2m").replace(Regex("\\s+"), " ").trim() + " "
            for ((a, b) in SOUNDS_LIKE) s = s.replace(" $a ", " $b ")
            val w = s.trim().split(" ").filter { it.isNotEmpty() }
            val out = mutableListOf<String>()
            var i = 0
            fun num(at: Int): Pair<Int, Int>? {           // value, words used
                val a = w.getOrNull(at) ?: return null
                TENS[a]?.let { t ->
                    val u = UNITS[w.getOrNull(at + 1)]
                    return if (u != null && u in 1..9) t + u to 2 else t to 1
                }
                val u = UNITS[a] ?: return null
                return if (w.getOrNull(at + 1) == "hundred") u * 100 to 2 else u to 1
            }
            while (i < w.size) {
                val n = num(i)
                if (n == null) { out += w[i]; i++; continue }
                i += n.second
                val m = if (n.first in 1..12) num(i) else null
                // Two numbers in a row are a time only before am/pm or after "at".
                val after = w.getOrNull(i + (m?.second ?: 0))
                if (m != null && m.first in 10..59 && (after == "am" || after == "pm" || out.lastOrNull() == "at")) {
                    out += "${n.first}:${m.first}"; i += m.second
                } else out += n.first.toString()
            }
            return out.joinToString(" ")
        }

        private fun numberWords(): List<String> =
            UNITS_LIST + TENS.keys.flatMap { t -> listOf(t) + UNITS_LIST.subList(1, 10).map { "$t $it" } } + "hundred" + "one hundred"

        /** "Tap 23" -> "tap twenty three", to compare with the phrases. */
        private fun words(s: String): String = s.lowercase(Locale.ROOT).replace("%", " percent").replace("wi-fi", "wifi")
            .replace(Regex("\\d+")) { m ->
                val n = m.value.toIntOrNull() ?: return@replace m.value
                " " + when {
                    n < 20 -> UNITS_LIST[n]
                    n < 100 -> TENS.entries.first { it.value == n / 10 * 10 }.key + (if (n % 10 == 0) "" else " " + UNITS_LIST[n % 10])
                    n == 100 -> "one hundred"
                    else -> m.value
                } + " "
            }.replace(Regex("[^a-z' ]"), " ").replace(Regex("\\s+"), " ").trim()

        // ---------------- What is on this phone ----------------

        @Volatile private var saved: Commands? = null
        @Volatile private var savedAt = 0L

        /** Kept for ten minutes, because asking the phone for its apps and contacts is slow. */
        @Synchronized
        fun get(ctx: Context): Commands {
            saved?.let { if (SystemClock.elapsedRealtime() - savedAt < 600_000) return it }
            fun clean(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim()
            val apps = try {
                val pm = ctx.packageManager
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .map { clean(it.loadLabel(pm).toString()) }.filter { it.length > 1 }.distinct()
            } catch (e: Exception) { emptyList() }
            return Commands(apps, contacts(ctx, ::clean), Student(ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)).subjects().map(::clean))
                .also { saved = it; savedAt = SystemClock.elapsedRealtime() }
        }

        /** Names only, favourites first, and only if you allowed contacts. They never leave the phone. */
        private fun contacts(ctx: Context, clean: (String) -> String): List<String> {
            if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
            val names = LinkedHashSet<String>()
            try {
                ctx.contentResolver.query(
                    ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                    ContactsContract.Contacts.HAS_PHONE_NUMBER + "=1", null, ContactsContract.Contacts.STARRED + " DESC"
                )?.use { c ->
                    while (c.moveToNext() && names.size < 300) {
                        val n = clean(c.getString(0) ?: continue)
                        if (n.length < 3 || n.length > 30) continue
                        names += n
                        n.substringBefore(' ').takeIf { it.length > 2 }?.let { names += it }
                    }
                }
            } catch (e: Exception) {}
            return names.toList()
        }
    }
}
