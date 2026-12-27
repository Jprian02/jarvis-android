package com.jp.jarvis

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * What Jarvis says back.
 * [screen] is an action on another app's screen; it runs after Jarvis steps out of the way.
 */
class Reply(
    val text: String,
    val screen: ((JarvisAccessibilityService) -> String)? = null,
    val listenAgain: Boolean = false,
    /** A quick command: several commands to run one after another. */
    val steps: List<String>? = null,
    /** Look at the camera or the screen and ask Claude about it. */
    val vision: Vision? = null,
    val visionPrompt: String = "",
    /** Open a part of the Jarvis app: "routines", "quick" or "settings". */
    val ui: String? = null,
    /** A command to send to Jarvis Laptop over Wi-Fi. */
    val laptop: String? = null
)

enum class Vision { CAMERA, SCREEN }

/** What Brain needs from whoever runs it: the app screen, or the touchless background listener. */
interface Host {
    val ctx: Context
    val prefs: android.content.SharedPreferences
    fun has(permission: String): Boolean
    fun askPermissions(permissions: Array<String>, retryCommand: String)
    fun stopSpeaking()
    fun setTouchless(on: Boolean): String
    fun setBubble(on: Boolean): String
}

/** Understands commands and carries them out on the phone. Returns null when Claude should answer. */
class Brain(private val host: Host) {

    private var torchOn = false
    private var pending: String? = null
    private var raw = ""

    private val handlers: List<(String) -> Reply?> = listOf(
        ::laptop, ::control, ::quick, ::college, ::smallTalk, ::touchless, ::bubble, ::automationsUi, ::vision, ::soundModes, ::brightness, ::setup, ::screen, ::reminder, ::alarm, ::timer, ::timeDate, ::call, ::message,
        ::camera, ::torch, ::media, ::play, ::volume, ::battery, ::settings, ::navigate,
        ::notes, ::weatherNews, ::search, ::math, ::funStuff, ::openApp
    )

    fun handle(input: String): Reply? {
        raw = input.trim()
        var s = clean(raw)
        pending?.let { p ->
            pending = null
            if (s.split(" ").size <= 4) { s = p + s; raw = p + raw }
        }
        // Not quite sure what was heard: ask first, then do it on "yes".
        if (s.startsWith(Commands.DID_YOU_MEAN)) {
            val it = s.removePrefix(Commands.DID_YOU_MEAN)
            unsure = it
            return Reply("Did you mean: $it?", listenAgain = true)
        }
        unsure?.let { u ->
            unsure = null
            if (s.matches(Regex("^(yes|yeah|yep|yup|correct|right|sure|okay|ok|do it|yes do it)$"))) { s = u; raw = u }
            else if (s.matches(Regex("^(no|nope|wrong|cancel|stop)$"))) return say("Okay. Say it once more.")
        }
        for (h in handlers) {
            val r = h(s)
            if (r != null) return r
        }
        return null
    }

    private fun clean(text: String): String {
        var s = text.lowercase(Locale.ROOT).replace('’', '\'').trim()
        s = s.replace(Regex("^(hey|hi|ok|okay)\\s+jarvis[,.!]?\\s*"), "")
        s = s.replace(Regex("^jarvis[,.!]?\\s*"), "")
        s = s.replace(Regex("^(can you|could you|would you|will you|please)\\s+"), "")
        s = s.replace(Regex("^please\\s+"), "")
        s = s.replace(Regex("[\\s,]+please$"), "")
        s = s.trim().trim('.', ',', '!', '?', ' ')
        return s
    }

    /** The laptop asked a question ("Say yes to confirm"): send the next short answer back to it. */
    fun expectLaptopReply() { pending = "laptop " }

    private fun say(text: String) = Reply(text)

    // ---------------- Laptop (Jarvis Laptop over Wi-Fi) ----------------

    private fun laptop(s: String): Reply? {
        if (Regex("^(connect|pair|link|set ?up|setup)( to| with)? (my |the )?(laptop|pc|computer)$").matches(s)) {
            return Reply("Type the address and code shown by Jarvis Laptop into my settings.", ui = "settings")
        }
        val r = raw.replace(Regex("^(hey |hi |ok |okay )?jarvis[,.!]?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(can you|could you|would you|please)\\s+", RegexOption.IGNORE_CASE), "")
            .trim().trim('.', '!', ',', ' ')
        val front = Regex("^(?:on |in |to )?(?:my |the )?(?:laptop|pc|computer)[,:]?\\s+(.+)$", RegexOption.IGNORE_CASE).find(r)
        val back = Regex("^(.+?)\\s+(?:on|in|from) (?:my |the )?(?:laptop|pc|computer)$", RegexOption.IGNORE_CASE).find(r)
        val cmd = (front ?: back)?.groupValues?.get(1)?.trim().orEmpty()
        if (cmd.isEmpty()) return null
        return Reply("On it.", laptop = cmd)
    }
    private var unsure: String? = null
    private val student by lazy { Student(host.prefs) }

    // ---------------- College ----------------

    private fun college(s: String): Reply? {
        if (Regex("^(good (morning|afternoon|evening)|(give me |read )?(my |the )?(\\w+ )?briefing|brief me)$").matches(s)) {
            val b = student.briefing()
            val now = SimpleDateFormat("EEEE, d MMMM", Locale.ENGLISH).format(Date())
            val hello = if (s.startsWith("good")) s.replaceFirstChar { it.uppercase() } else "Here you go"
            return say("$hello, ${name()}. It's $now. " + b.ifEmpty { "Nothing is saved yet. Tell me things like: DBMS assignment due Friday." })
        }
        Regex("^(?:start )?(?:a |the |my )?(?:study|focus)(?: (?:timer|session|mode))?(?: (?:for|of))?(?: (\\d+) ?(minutes?|mins?|hours?))?$").find(s)?.let {
            if (s != "study" && s != "focus") {
                val n = (it.groupValues[1].toIntOrNull() ?: 25) * (if (it.groupValues[2].startsWith("h")) 60 else 1)
                if (n in 1..240) return setTimer(n * 60, "Study time over. Take a break!", "Study timer set for $n minutes. Good luck, ${name()}.")
            }
        }
        return student.handle(s)?.let { say(it) }
    }

    // ---------------- Full screen control (works offline) ----------------

    private val spoken = "zero one two three four five six seven eight nine ten".split(" ").withIndex().associate { it.value to it.index } +
        mapOf("to" to 2, "too" to 2, "for" to 4, "ate" to 8)

    private fun control(said: String): Reply? {
        if (said == "hold on" || said == "wait") return say("Okay.")
        // "tap for" is how speech engines often write "tap 4".
        val s = Regex("^((?:tap|click|press|select|hold|long press|double tap)(?: on)?(?: number)?) ([a-z]+)$").find(said)
            ?.let { m -> spoken[m.groupValues[2]]?.let { "${m.groupValues[1]} $it" } } ?: said
        if (s.matches(Regex("^(show|display|turn on) (the )?(screen )?(numbers|labels|grid)$|^numbers$")))
            return Reply("Say tap and a number.", screen = { it.showNumbers() })
        if (s.matches(Regex("^(hide|remove|clear|turn off) (the )?(screen )?(numbers|labels|grid)$")))
            return Reply("Okay.", screen = { it.hideNumbers() })
        Regex("^(?:(tap|click|press|select|open|touch)|(long press|press and hold|hold)|(double tap|double click))(?: on)?(?: the)?(?: number)? (\\d{1,3})$").find(s)?.let {
            val n = it.groupValues[4].toInt()
            val how = if (it.groupValues[2].isNotEmpty()) Touch.LONG else if (it.groupValues[3].isNotEmpty()) Touch.DOUBLE else Touch.TAP
            return Reply("Okay.", screen = { svc -> svc.touchNumber(n, how) })
        }
        Regex("^(?:(long press|press and hold|hold)|(double tap|double click))(?: on)?(?: the)? (.+)$").find(s)?.let {
            val how = if (it.groupValues[1].isNotEmpty()) Touch.LONG else Touch.DOUBLE
            val target = it.groupValues[3]
            return Reply("Okay.", screen = { svc -> svc.touchText(target, how) })
        }
        if (s.matches(Regex("^(scroll|go) to (the )?(top|bottom|end)$"))) {
            val down = !s.endsWith("top")
            return Reply("Okay.", screen = { it.scrollFar(down) })
        }
        if (s.matches(Regex("^(clear|delete|erase) (the |all )?text$"))) return Reply("Okay.", screen = { it.clearText() })
        if (s.matches(Regex("^(split screen|split the screen)$")))
            return global(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN, "Splitting the screen.")
        Regex("^(?:turn|switch) (on|off) (?:the |my )?(.+)$|^(?:turn|switch) (?:the |my )?(.+) (on|off)$|^(enable|disable) (?:the |my )?(.+)$").find(s)?.let {
            val g = it.groupValues
            val on = g[1] == "on" || g[4] == "on" || g[5] == "enable"
            val names = when ((g[2] + g[3] + g[6]).replace("-", "").replace(" ", "")) {
                "wifi" -> listOf("wi-fi", "wifi", "wlan")
                "bluetooth" -> listOf("bluetooth")
                "mobiledata", "data", "internet" -> listOf("mobile data", "cellular")
                "airplanemode", "aeroplanemode", "flightmode" -> listOf("airplane", "aeroplane", "flight")
                "hotspot", "mobilehotspot", "personalhotspot" -> listOf("hotspot")
                "location", "gps" -> listOf("location")
                "autorotate", "rotation", "screenrotation" -> listOf("auto-rotate", "auto rotate", "rotat")
                "batterysaver", "powersaver", "powersavingmode" -> listOf("power sav", "battery saver")
                else -> null
            }
            // Without screen control, fall through to the settings page below.
            if (names != null && JarvisAccessibilityService.instance != null)
                return Reply("Turning ${names[0]} ${if (on) "on" else "off"}.", screen = { svc -> svc.quickTile(names, on) })
        }
        return null
    }

    private fun name(): String = host.prefs.getString("name", "").orEmpty().ifBlank { "sir" }

    // ---------------- Small talk ----------------

    private fun smallTalk(s: String): Reply? {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greet = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        return when {
            s.isEmpty() -> say("At your service, ${name()}.")
            s.matches(Regex("^(hi|hello|hey|yo|good (morning|afternoon|evening))( there)?$")) ->
                say("$greet, ${name()}. How can I help?")
            s.contains("who are you") || s.contains("your name") ->
                say("I'm Jarvis, your personal assistant.")
            s.contains("how are you") -> say("All systems running smoothly. How can I help?")
            s.startsWith("thank") -> say("Always a pleasure, ${name()}.")
            s in setOf("stop", "cancel", "never mind", "nevermind", "shut up", "be quiet", "quiet") -> {
                host.stopSpeaking(); say("Okay.")
            }
            s == "help" || s.contains("what can you do") -> say(HELP)
            else -> null
        }
    }

    // ---------------- Quick commands ----------------

    private fun quick(s: String): Reply? {
        QuickCommands.find(host.prefs, s)?.let { q ->
            return Reply("Running ${q.phrase}.", steps = q.actions)
        }
        Regex("^(?:create|make|add|new|save)\\s+(?:a\\s+)?quick command\\s+(?:called\\s+|named\\s+)?(.+?)(?:\\s+to\\s+|\\s+that\\s+|\\s*:\\s*|\\s+as\\s+|\\s+which\\s+)(.+)$").find(s)?.let { m ->
            val phrase = m.groupValues[1].trim().trim('"', '\'')
            val actions = QuickCommands.splitActions(m.groupValues[2])
            if (actions.isEmpty()) return say("What should $phrase do?")
            QuickCommands.add(host.prefs, phrase, actions)
            return say("Saved. Say \"$phrase\" and I'll do ${actions.size} things: ${actions.joinToString(", ")}.")
        }
        Regex("^(?:delete|remove)\\s+(?:the\\s+)?quick command\\s+(.+)$").find(s)?.let { m ->
            val phrase = m.groupValues[1].trim()
            return say(if (QuickCommands.remove(host.prefs, phrase)) "Deleted $phrase." else "I don't have a quick command called $phrase.")
        }
        return null
    }

    private fun automationsUi(s: String): Reply? = when {
        Regex("\\b(change|choose|pick|select|set) (your |the |jarvis'?s? )?voice\\b|^voice settings$").containsMatchIn(s) -> Reply("Pick a voice.", ui = "voice")
        Regex("\\b(quick commands?)\\b").containsMatchIn(s) -> Reply("Here are your quick commands.", ui = "quick")
        Regex("\\b(routines?|automations?)\\b").containsMatchIn(s) -> Reply("Here are your routines.", ui = "routines")
        else -> null
    }

    // ---------------- Bubble ----------------

    private fun bubble(s: String): Reply? {
        if (!Regex("\\b(bubble|floating button|floating orb|orb)\\b").containsMatchIn(s)) return null
        val off = Regex("\\b(off|hide|remove|disable|stop|close)\\b").containsMatchIn(s)
        return say(host.setBubble(!off))
    }

    // ---------------- Vision ----------------

    private fun vision(s: String): Reply? {
        val lang = Regex("\\b(?:in|into|to)\\s+([a-z]+)$").find(s)?.groupValues?.get(1)?.replaceFirstChar { it.uppercase() }
        val screenWord = Regex("\\b(my|the|this) screen\\b").containsMatchIn(s)
        val prompt = when {
            s.startsWith("translate") -> "Translate all the text in this image into ${lang ?: "English"}. Reply with only the translation, as plain sentences."
            Regex("^(read|read out|what does (this|it) say)").containsMatchIn(s) -> "Read out all the text in this image, in reading order. Plain text only."
            Regex("^(summari[sz]e|explain)").containsMatchIn(s) -> "Explain what this shows in two or three short sentences."
            Regex("^(solve|answer)").containsMatchIn(s) -> "Solve the problem or answer the question shown. Give the answer first, then one short line of working."
            else -> "Describe what this is in two short sentences. If it's a product, plant, animal, food or landmark, name it."
        }
        if (screenWord && Regex("^(describe|explain|summari[sz]e|translate|solve|answer|look at|what is on|what's on|analy[sz]e)").containsMatchIn(s)) {
            return Reply("Let me look at your screen.", vision = Vision.SCREEN, visionPrompt = prompt)
        }
        val camera = Regex("^(what is this|what's this|whats this|what am i looking at|identify this|look at this|scan this|read this|translate this|what does this say|solve this|explain this|bixby vision|jarvis vision|vision|open vision)\\b").containsMatchIn(s)
        if (camera) return Reply("Show me. Take a photo.", vision = Vision.CAMERA, visionPrompt = prompt)
        return null
    }

    // ---------------- Sound modes and Do Not Disturb ----------------

    private fun soundModes(s: String): Reply? {
        val nm = host.ctx.getSystemService(android.app.NotificationManager::class.java)
        val am = host.ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun needAccess(): Reply {
            start(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            return say("Allow Jarvis in Do Not Disturb access, then ask me again.")
        }
        return when {
            Regex("\\b(do not disturb|dnd)\\b").containsMatchIn(s) -> {
                if (!nm.isNotificationPolicyAccessGranted) return needAccess()
                val off = Regex("\\b(off|disable|stop|end)\\b").containsMatchIn(s)
                nm.setInterruptionFilter(if (off) android.app.NotificationManager.INTERRUPTION_FILTER_ALL else android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                say(if (off) "Do Not Disturb is off." else "Do Not Disturb is on.")
            }
            Regex("\\b(vibrate|vibration) mode\\b|^vibrate$").containsMatchIn(s) -> {
                try { am.ringerMode = AudioManager.RINGER_MODE_VIBRATE; say("Vibrate mode on.") } catch (e: SecurityException) { needAccess() }
            }
            Regex("\\bsilent mode\\b|^silent$|\\bsilence (my |the )?phone\\b").containsMatchIn(s) -> {
                if (!nm.isNotificationPolicyAccessGranted) return needAccess()
                try { am.ringerMode = AudioManager.RINGER_MODE_SILENT; say("Silent mode on.") } catch (e: SecurityException) { needAccess() }
            }
            Regex("\\b(ring|ringer|sound|normal|general) mode\\b").containsMatchIn(s) -> {
                try { am.ringerMode = AudioManager.RINGER_MODE_NORMAL; say("Sound mode on.") } catch (e: SecurityException) { needAccess() }
            }
            else -> null
        }
    }

    // ---------------- Brightness ----------------

    private fun brightness(s: String): Reply? {
        if (!s.contains("brightness") && !Regex("^(brighter|dimmer|dim the screen)$").matches(s)) return null
        if (!Settings.System.canWrite(host.ctx)) {
            start(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + host.ctx.packageName)))
            return say("Turn on Modify system settings for Jarvis, then ask me again.")
        }
        val cr = host.ctx.contentResolver
        if (Regex("\\b(auto|automatic|adaptive)\\b").containsMatchIn(s)) {
            val off = Regex("\\b(off|disable)\\b").containsMatchIn(s)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (off) Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL else Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
            return say(if (off) "Auto brightness off." else "Auto brightness on.")
        }
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
        val pct = Regex("(\\d{1,3})\\s*(%|percent)?").find(s)?.groupValues?.get(1)?.toIntOrNull()
        val value = when {
            pct != null -> pct.coerceIn(1, 100) * 255 / 100
            Regex("\\b(max|maximum|full|highest)\\b").containsMatchIn(s) -> 255
            Regex("\\b(min|minimum|lowest)\\b").containsMatchIn(s) -> 5
            Regex("\\b(up|increase|raise|brighter|more)\\b").containsMatchIn(s) -> (current + 50).coerceAtMost(255)
            Regex("\\b(down|decrease|lower|reduce|dim|dimmer|less)\\b").containsMatchIn(s) -> (current - 50).coerceAtLeast(5)
            else -> return null
        }
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, value)
        return say("Brightness set to ${value * 100 / 255} percent.")
    }

    // ---------------- Touchless (wake word) ----------------

    private fun touchless(s: String): Reply? {
        val on = Regex("^(turn on |start |enable )?(touchless|hands ?free|wake word|always listen(ing)?)( mode)?( on)?$")
        val off = Regex("^(turn off |stop |disable )?(touchless|hands ?free|wake word|always listen(ing)?)( mode)? off$|^(turn off|stop|disable) (touchless|hands ?free|wake word|always listening)( mode)?$|^stop listening$")
        return when {
            off.matches(s) -> say(host.setTouchless(false))
            on.matches(s) -> say(host.setTouchless(true))
            else -> null
        }
    }

    // ---------------- Setup ----------------

    private fun setup(s: String): Reply? = when {
        s.matches(Regex("^(set ?up|set me up|set up jarvis|enable screen control|turn on screen control|open accessibility( settings)?)$")) -> {
            start(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            say("Find Jarvis under Downloaded apps or Installed apps and turn it on. Then I can control your screen.")
        }
        Regex("battery optimi[sz]ation|run in (the )?background").containsMatchIn(s) -> {
            if (!start(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) start(Intent(Settings.ACTION_SETTINGS))
            say("Find Jarvis and choose Don't optimize or Allow background activity, so touchless mode keeps running.")
        }
        Regex("\\b(default assistant|digital assistant|assistant app)\\b").containsMatchIn(s) -> {
            if (!start(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))) start(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            say("Choose Digital assistant app, then pick Jarvis.")
        }
        else -> null
    }

    // ---------------- Screen control (Accessibility) ----------------

    private fun global(action: Int, text: String) =
        Reply(text, screen = { svc -> if (svc.global(action)) "" else "I couldn't do that." })

    private fun screen(s: String): Reply? {
        return when {
            s.matches(Regex("^(go )?back$|^go back( a page)?$")) -> global(AccessibilityService.GLOBAL_ACTION_BACK, "Going back.")
            s.matches(Regex("^(go )?(to )?(the )?home( screen)?$")) -> global(AccessibilityService.GLOBAL_ACTION_HOME, "Going home.")
            s.matches(Regex("^(show |open )?(the )?(recent apps|recents|app switcher|recent)$")) ->
                global(AccessibilityService.GLOBAL_ACTION_RECENTS, "Here are your recent apps.")
            s.matches(Regex("^(open |show |pull down )?(the |my )?notifications?( panel| bar)?$")) ->
                global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Here are your notifications.")
            s.matches(Regex("^(open |show )?(the )?quick settings$")) ->
                global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "Opening quick settings.")
            s.matches(Regex("^lock (the |my )?(screen|phone|device)$")) ->
                global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "Locking the phone.")
            Regex("\\b(take a |take )?screen ?shot\\b").containsMatchIn(s) ->
                global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "Taking a screenshot.")
            s.matches(Regex("^(open |show )?(the )?power (menu|options)$")) ->
                global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG, "Opening the power menu.")

            s.matches(Regex("^(scroll|go) down( more)?$|^swipe up$|^scroll$")) ->
                Reply("Scrolling down.", screen = { it.scroll(forward = true) })
            s.matches(Regex("^(scroll|go) up( more)?$|^swipe down$")) ->
                Reply("Scrolling up.", screen = { it.scroll(forward = false) })
            s.matches(Regex("^swipe left$|^next (page|photo|picture|slide)$")) ->
                Reply("Swiping left.", screen = { it.swipeHorizontal(toLeft = true) })
            s.matches(Regex("^swipe right$|^previous (page|photo|picture|slide)$")) ->
                Reply("Swiping right.", screen = { it.swipeHorizontal(toLeft = false) })

            Regex("^(read|what'?s on|what is on|describe) (the |my |this )?screen").containsMatchIn(s) ->
                Reply("Reading the screen.", screen = { it.readScreen() })

            else -> {
                Regex("^(tap|click|press|select|hit|touch)( on)?( the)?\\s+(.+?)( button)?$").find(s)?.let { m ->
                    val target = m.groupValues[4]
                    return Reply("Tapping $target.", screen = { it.tap(target) })
                }
                Regex("^(?:type|enter)\\s+(.+)$", RegexOption.IGNORE_CASE).find(raw.replace(Regex("^(hey |ok |okay )?jarvis[,.!]?\\s*", RegexOption.IGNORE_CASE), "").trim().trim('.', ' '))?.let { m ->
                    val text = m.groupValues[1].replace(Regex("^(?:in |out )"), "")
                    return Reply("Typing.", screen = { it.type(text) })
                }
                null
            }
        }
    }

    // ---------------- Reminders, alarms, timers ----------------

    private fun reminder(s: String): Reply? {
        if (!s.startsWith("remind me")) return null
        val rest = s.removePrefix("remind me").trim()
        var task = rest
            .replace(Regex("\\b(in|after)\\s+[^,]*?\\b(hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b(\\s+and\\s+a\\s+half)?"), " ")
            .replace(Regex("\\bhalf an? hour\\b"), " ")
            .replace(Regex("\\b(at|by)\\s+\\d{1,2}([:.]\\d{2})?\\s*(a\\.?\\s?m\\.?|p\\.?\\s?m\\.?)?"), " ")
            .replace(Regex("\\b(tonight|today|tomorrow|this (morning|evening|afternoon)|in the (morning|evening|afternoon)|at night|at noon|at midnight)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
            .removePrefix("to ").removePrefix("that ").removePrefix("about ").trim()
        if (task.isEmpty()) task = "Reminder"
        task = task.replaceFirstChar { it.uppercase() }

        val isRelative = Regex("\\b(in|after)\\b").containsMatchIn(rest)
        val secs = if (isRelative) Parsers.duration(rest) else null
        if (secs != null) {
            return if (secs < 120) setTimer(secs, task, "I'll remind you in ${Parsers.spellDuration(secs)}.")
            else {
                val c = Calendar.getInstance().apply {
                    add(Calendar.SECOND, secs)
                    if (get(Calendar.SECOND) > 0) add(Calendar.MINUTE, 1)
                }
                setAlarm(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), task, reminder = true)
            }
        }
        val t = Parsers.time(rest)
            ?: return Reply("When should I remind you? For example, 'remind me to study at 7 pm'.")
        return setAlarm(t.first, t.second, task, reminder = true)
    }

    private fun alarm(s: String): Reply? {
        if (!(s.contains("alarm") || s.startsWith("wake me"))) return null
        if (Regex("\\b(show|list|my alarms|cancel|delete|remove|turn off|stop)\\b").containsMatchIn(s)) {
            start(Intent(AlarmClock.ACTION_SHOW_ALARMS))
            return say("Here are your alarms.")
        }
        if (Regex("\\b(in|after)\\b").containsMatchIn(s)) {
            Parsers.duration(s)?.let { secs ->
                val c = Calendar.getInstance().apply {
                    add(Calendar.SECOND, secs)
                    if (get(Calendar.SECOND) > 0) add(Calendar.MINUTE, 1)
                }
                return setAlarm(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), "Jarvis alarm")
            }
        }
        val t = Parsers.time(s)
        if (t == null) {
            pending = "set an alarm for "
            return Reply("What time should I set the alarm for?", listenAgain = true)
        }
        return setAlarm(t.first, t.second, "Jarvis alarm")
    }

    private fun setAlarm(h: Int, m: Int, message: String, reminder: Boolean = false): Reply {
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h)
            .putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_MESSAGE, message)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!start(i)) return say("I couldn't find a clock app to set that.")
        val time = Parsers.formatTime(h, m)
        return say(if (reminder) "Okay, I'll remind you at $time: $message." else "Alarm set for $time.")
    }

    private fun timer(s: String): Reply? {
        if (!(s.contains("timer") || s.contains("countdown"))) return null
        val secs = Parsers.duration(s)
        if (secs == null) {
            pending = "set a timer for "
            return Reply("For how long?", listenAgain = true)
        }
        if (secs > 86400) return say("Timers can be up to 24 hours.")
        return setTimer(secs, "Jarvis timer", "Timer set for ${Parsers.spellDuration(secs)}.")
    }

    private fun setTimer(secs: Int, message: String, reply: String): Reply {
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, secs)
            .putExtra(AlarmClock.EXTRA_MESSAGE, message)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return if (start(i)) say(reply) else say("I couldn't find a clock app to set the timer.")
    }

    private fun timeDate(s: String): Reply? {
        if (Regex("\\btime\\b").containsMatchIn(s) &&
            (s.contains("what") || s.contains("tell") || s.startsWith("time") || s.contains("current"))
        ) {
            return say("It's " + SimpleDateFormat("h:mm a", Locale.US).format(Date()) + ".")
        }
        if (Regex("\\bdate\\b|what day|which day|^today$").containsMatchIn(s)) {
            return say("Today is " + SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(Date()) + ".")
        }
        return null
    }

    // ---------------- Calls and messages ----------------

    private fun call(s: String): Reply? {
        if (s == "call" || s == "make a call" || s == "make a phone call") {
            pending = "call "
            return Reply("Who should I call?", listenAgain = true)
        }
        val m = Regex("^(?:call|phone|dial|ring|video call)\\s+(.+)$").find(s) ?: return null
        val who = m.groupValues[1]
            .replace(Regex("^(my|the)\\s+"), "")
            .replace(Regex("\\s+(now|on speaker|on mobile|on phone)$"), "")
            .trim()
        val contact = resolveNumber(who) ?: return lastProblem
        val direct = host.has(Manifest.permission.CALL_PHONE)
        val i = Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(contact.second)))
        if (!start(i)) return say("I couldn't open the phone app.")
        return say(if (direct) "Calling ${contact.first}." else "Opening the dialer for ${contact.first}.")
    }

    private fun message(s: String): Reply? {
        val m = Regex(
            "^(?:send\\s+)?(?:an?\\s+)?(whatsapp|message|text|sms|msg)(?:\\s+message)?\\s+(?:to\\s+)?(.+?)\\s+" +
                "(?:saying|that says|that|and say|and tell (?:him|her|them)|telling (?:him|her|them))\\s+(.+)$"
        ).find(s) ?: return null
        val viaWhatsApp = m.groupValues[1] == "whatsapp" || s.contains("on whatsapp")
        val who = m.groupValues[2].replace(" on whatsapp", "").replace(Regex("^(my|the)\\s+"), "").trim()
        val body = m.groupValues[3].replace(" on whatsapp", "").trim().replaceFirstChar { it.uppercase() }
        val contact = resolveNumber(who) ?: return lastProblem

        val ok = if (viaWhatsApp) {
            var digits = contact.second.replace(Regex("[^0-9]"), "")
            if (digits.length == 10) digits = "91$digits"
            if (digits.length == 11 && digits.startsWith("0")) digits = "91" + digits.drop(1)
            start(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits?text=" + Uri.encode(body))))
        } else {
            start(
                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(contact.second)))
                    .putExtra("sms_body", body)
            )
        }
        return if (ok) say("Your message to ${contact.first} is ready. Check it and tap send.")
        else say("I couldn't open the messaging app.")
    }

    private var lastProblem: Reply = say("Sorry, something went wrong.")

    /** Returns (display name, phone number), or null with [lastProblem] set. */
    private fun resolveNumber(who: String): Pair<String, String>? {
        if (who.isNotEmpty() && who.all { it.isDigit() || it in " +-" }) {
            return who to who.replace(" ", "")
        }
        if (!host.has(Manifest.permission.READ_CONTACTS)) {
            host.askPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE), raw)
            lastProblem = say("I need access to your contacts first. Tap Allow and I'll carry on.")
            return null
        }
        val found = findContact(who)
        if (found == null) {
            lastProblem = say("I couldn't find $who in your contacts.")
            return null
        }
        return found
    }

    private fun findContact(name: String): Pair<String, String>? {
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val nameCol = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
        val numCol = ContactsContract.CommonDataKinds.Phone.NUMBER
        return try {
            host.ctx.contentResolver.query(phone, arrayOf(nameCol, numCol), "$nameCol LIKE ?", arrayOf("%$name%"), null)
                ?.use { c ->
                    var best: Pair<String, String>? = null
                    while (c.moveToNext()) {
                        val n = c.getString(0) ?: continue
                        val num = c.getString(1) ?: continue
                        if (n.equals(name, ignoreCase = true)) return@use n to num
                        if (best == null || n.length < best.first.length) best = n to num
                    }
                    best
                }
        } catch (e: SecurityException) {
            null
        }
    }

    // ---------------- Camera, torch, media, volume, battery ----------------

    private fun camera(s: String): Reply? {
        if (!Regex("\\b(take a (photo|picture|pic|selfie)|open (the )?camera|click a (photo|picture|pic)|camera)$").containsMatchIn(s)) return null
        return if (start(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) say("Opening the camera.")
        else say("I couldn't open the camera.")
    }

    private fun torch(s: String): Reply? {
        if (!(s.contains("flashlight") || s.contains("torch") || s.contains("flash light"))) return null
        val on = when {
            Regex("\\b(off|disable|stop)\\b").containsMatchIn(s) -> false
            Regex("\\b(on|enable|start)\\b").containsMatchIn(s) -> true
            else -> !torchOn
        }
        return try {
            val cm = host.ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return say("I can't find a flashlight on this phone.")
            cm.setTorchMode(id, on)
            torchOn = on
            say(if (on) "Flashlight on." else "Flashlight off.")
        } catch (e: Exception) {
            say("I couldn't control the flashlight.")
        }
    }

    private fun media(s: String): Reply? {
        // "resume song from Spotify", "stop the music", "next song", "pause"...
        val m = Regex("^(play|lay|resume|continue|unpause|pause|stop|drop|next|skip|previous|last)(?: (?:the|this|my))?" +
            "(?: (?:song|songs|music|track|video|playback))?(?: (?:on|from|in|of) (?:the )?(?:spotify|youtube))?$").find(s) ?: return null
        val key = when (m.groupValues[1]) {
            "pause", "stop", "drop" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "last" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY
        }
        val am = host.ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return say("Done.")
    }

    private fun play(s: String): Reply? {
        val m = Regex("^play\\s+(.+?)(?:\\s+(?:on|in)\\s+(youtube music|youtube|spotify))?$").find(s) ?: return null
        val q = m.groupValues[1]
        if (m.groupValues[2] == "spotify") {
            if (start(Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(q))))) return say("Here's $q on Spotify.")
        }
        val yt = Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra(SearchManager.QUERY, q)
        if (start(yt)) return say("Here's $q on YouTube.")
        start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))))
        return say("Here's $q on YouTube.")
    }

    private fun volume(s: String): Reply? {
        val isVolume = s.contains("volume") || s.matches(Regex("^(mute|unmute|louder|quieter|softer)( the phone| sound)?$"))
        if (!isVolume) return null
        val am = host.ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream)
        val flag = AudioManager.FLAG_SHOW_UI
        Regex("volume (?:to |at )?(\\d{1,3})(?:\\s*(?:%|percent))?$|(\\d{1,3})\\s*(?:%|percent)").find(s)?.let {
            val pct = it.groupValues[1].ifEmpty { it.groupValues[2] }.toInt().coerceIn(0, 100)
            am.setStreamVolume(stream, max * pct / 100, flag)
            return say("Volume set to $pct percent.")
        }
        return when {
            s.contains("unmute") -> { am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, flag); say("Unmuted.") }
            s.contains("mute") || s.contains("silent") -> { am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, flag); say("Muted.") }
            Regex("\\b(max|maximum|full)\\b").containsMatchIn(s) -> { am.setStreamVolume(stream, max, flag); say("Volume at maximum.") }
            Regex("\\b(up|increase|raise|louder|higher)\\b").containsMatchIn(s) -> {
                repeat(2) { am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, flag) }; say("Turning it up.")
            }
            Regex("\\b(down|decrease|lower|reduce|quieter|softer)\\b").containsMatchIn(s) -> {
                repeat(2) { am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, flag) }; say("Turning it down.")
            }
            else -> { am.adjustStreamVolume(stream, AudioManager.ADJUST_SAME, flag); say("Here's the volume.") }
        }
    }

    private fun battery(s: String): Reply? {
        if (!s.contains("battery") || s.contains("saver")) return null
        val bm = host.ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return say("Battery is at $pct percent" + if (bm.isCharging) ", and charging." else ".")
    }

    // ---------------- Settings ----------------

    private fun settings(s: String): Reply? {
        val verb = Regex("^(open|turn|switch|show|go to|enable|disable|start|stop)\\b").containsMatchIn(s) || s.endsWith("settings")
        if (!verb) return null
        val panelNote = " Android doesn't let apps flip this switch directly, so tap it."
        return when {
            Regex("wi-?fi|wi fi").containsMatchIn(s) -> {
                if (!start(Intent(Settings.Panel.ACTION_WIFI))) start(Intent(Settings.ACTION_WIFI_SETTINGS))
                say("Here are your Wi-Fi controls." + if (s.contains("turn") || s.contains("switch")) panelNote else "")
            }
            s.contains("bluetooth") -> { start(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); say("Here's Bluetooth.") }
            Regex("mobile data|\\bdata\\b|internet").containsMatchIn(s) -> {
                if (!start(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))) start(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                say("Here are your internet controls.")
            }
            s.contains("hotspot") -> { start(Intent(Settings.ACTION_WIRELESS_SETTINGS)); say("Here are your network settings.") }
            Regex("airplane|aeroplane|flight mode").containsMatchIn(s) -> { start(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)); say("Here's airplane mode.") }
            Regex("location|gps").containsMatchIn(s) -> { start(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); say("Here are your location settings.") }
            Regex("brightness|display").containsMatchIn(s) -> { start(Intent(Settings.ACTION_DISPLAY_SETTINGS)); say("Here are your display settings.") }
            s.contains("battery saver") -> { start(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)); say("Here's battery saver.") }
            Regex("^(open )?(the )?(phone )?settings$").containsMatchIn(s) -> { start(Intent(Settings.ACTION_SETTINGS)); say("Opening settings.") }
            else -> null
        }
    }

    // ---------------- Maps ----------------

    private fun navigate(s: String): Reply? {
        Regex("^(?:navigate|get directions|directions|take me|drive|route)(?: me)?(?: to| for)?\\s+(.+)$").find(s)?.let { m ->
            val place = m.groupValues[1]
            if (!start(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(place))))) {
                start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))))
            }
            return say("Starting directions to $place.")
        }
        val place = Regex("^(?:show (?:me )?(.+?) on (?:the )?map|(.+? near me))$").find(s)?.let { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2] }
        } ?: return null
        start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))))
        return say("Here's $place on the map.")
    }

    // ---------------- Notes ----------------

    private fun notes(s: String): Reply? {
        val prefs = host.prefs
        if (Regex("\\b(clear|delete|erase) (all )?(my )?notes\\b").containsMatchIn(s)) {
            prefs.edit().remove("notes").apply()
            return say("All notes cleared.")
        }
        if (s.contains("my notes") || s == "notes") {
            val list = prefs.getString("notes", "").orEmpty().split("\n").filter { it.isNotBlank() }
            if (list.isEmpty()) return say("You don't have any notes yet.")
            val recent = list.takeLast(5).reversed()
            return say("Your latest notes: " + recent.joinToString(". ") + ".")
        }
        val m = Regex("^(?:take a note|make a note|note down|write down|remember)(?: that| to)?[:,]?\\s+(.+)$").find(s) ?: return null
        val note = m.groupValues[1].replace("\n", " ").replaceFirstChar { it.uppercase() }
        val existing = prefs.getString("notes", "").orEmpty()
        prefs.edit().putString("notes", if (existing.isEmpty()) note else "$existing\n$note").apply()
        return say("Noted: $note.")
    }

    // ---------------- Web ----------------

    private fun weatherNews(s: String): Reply? = when {
        Regex("\\b(weather|temperature|rain|forecast)\\b").containsMatchIn(s) -> { webSearch(s); say("Here's the weather.") }
        Regex("\\b(news|headlines)\\b").containsMatchIn(s) -> { webSearch(s); say("Here are the latest headlines.") }
        else -> null
    }

    private fun search(s: String): Reply? {
        val m = Regex("^(?:search(?: the web| google| the internet| online)?(?: for)?|google|look up)\\s+(.+)$").find(s) ?: return null
        webSearch(m.groupValues[1])
        return say("Searching for ${m.groupValues[1]}.")
    }

    fun webSearch(q: String) {
        if (!start(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q))) {
            start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))))
        }
    }

    // ---------------- Maths ----------------

    private fun math(s: String): Reply? {
        var e = s.replace(Regex("^(what is|what's|whats|calculate|compute|how much is|solve)\\s+"), "").trim()
        Regex("^(\\d+(?:\\.\\d+)?)\\s*(?:%|percent) of (\\d+(?:\\.\\d+)?)$").find(e)?.let {
            val v = it.groupValues[1].toDouble() * it.groupValues[2].toDouble() / 100
            return say("That's ${Parsers.formatNumber(v)}.")
        }
        Regex("^(?:the )?square root of (\\d+(?:\\.\\d+)?)$").find(e)?.let {
            return say("That's ${Parsers.formatNumber(Math.sqrt(it.groupValues[1].toDouble()))}.")
        }
        Regex("^(\\d+(?:\\.\\d+)?) (squared|cubed)$").find(e)?.let {
            val n = it.groupValues[1].toDouble()
            return say("That's ${Parsers.formatNumber(if (it.groupValues[2] == "squared") n * n else n * n * n)}.")
        }
        e = e.replace(Regex("(?<=\\d),(?=\\d{3})"), "")
            .replace(" multiplied by ", "*").replace(" times ", "*").replace(" into ", "*")
            .replace(" x ", "*").replace("×", "*")
            .replace(" divided by ", "/").replace(" over ", "/").replace("÷", "/")
            .replace(" plus ", "+").replace(" minus ", "-")
            .replace(" to the power of ", "^").replace(" power ", "^")
        if (!e.matches(Regex("[0-9+\\-*/^(). ]+")) || !Regex("\\d\\s*[+\\-*/^]\\s*[\\d(]").containsMatchIn(e)) return null
        val v = Parsers.eval(e) ?: return null
        return say("That's ${Parsers.formatNumber(v)}.")
    }

    // ---------------- Fun ----------------

    private fun funStuff(s: String): Reply? {
        if (s.contains("joke")) return say(JOKES.random())
        if (Regex("\\b(flip|toss) a coin\\b").containsMatchIn(s)) return say(if (Random.nextBoolean()) "Heads." else "Tails.")
        if (Regex("\\broll an? (dice|die)\\b").containsMatchIn(s)) return say("You rolled a ${Random.nextInt(1, 7)}.")
        Regex("random number (?:between |from )?(\\d+) (?:and|to) (\\d+)").find(s)?.let {
            val a = it.groupValues[1].toLong()
            val b = it.groupValues[2].toLong()
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            return say("${Random.nextLong(lo, hi + 1)}.")
        }
        return null
    }

    // ---------------- Apps ----------------

    private fun openApp(s: String): Reply? {
        val m = Regex("^(?:open|launch|start|run)\\s+(?:the\\s+)?(?:app\\s+)?(.+?)(?:\\s+app)?$").find(s) ?: return null
        val target = m.groupValues[1].trim()
        val pm = host.ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val apps = pm.queryIntentActivities(launcher, 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val norm = { x: String -> x.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") }
        val t = norm(target)
        if (t.isEmpty()) return null
        val hit = apps.firstOrNull { norm(it.first) == t }
            ?: apps.filter { norm(it.first).contains(t) }.minByOrNull { it.first.length }
            ?: apps.firstOrNull { val l = norm(it.first); l.length >= 3 && t.contains(l) }
            ?: return say("I couldn't find an app called $target.")
        val intent = pm.getLaunchIntentForPackage(hit.second) ?: return say("I couldn't open ${hit.first}.")
        val closing = Payments.closesFor(host.ctx, hit.second)
        if (closing) {
            // Off before it opens, so the payment app never sees screen control.
            Payments.shutDown(host.ctx, hit.second)
        }
        if (!start(intent)) return say("I couldn't open ${hit.first}.")
        if (closing) return say("Opening ${hit.first} and switching myself off.")
        return if (Guard.isBlocked(hit.second)) say("Opening ${hit.first}. It's a payment app, so I won't touch anything inside it.")
        else say("Opening ${hit.first}.")
    }

    private fun start(i: Intent): Boolean = try {
        if (host.ctx !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        host.ctx.startActivity(i)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    companion object {
        const val HELP = "Here are some things you can say. Show numbers, then tap 5, to control any screen. Turn on Bluetooth. DBMS assignment due Friday. What's due. I missed maths class. Brief me. Set an alarm for 6:30 am. Timer for 10 minutes. " +
            "Remind me to study at 7 pm. Call Mom. Message Rahul saying I'm on my way. Open Free Fire. " +
            "Play lofi music. Turn on the flashlight. What's 25 times 4. Navigate to the railway station. " +
            "Take a note buy milk. Say touchless on to use me hands-free: just say Jarvis. Say bubble on for a floating Jarvis button. Say what is this to use Vision with your camera, or describe my screen. Say routines or quick commands to automate things. Do not disturb on, vibrate mode, brightness 40 percent. And on any screen: scroll down, tap Login, type hello, go back, go home, " +
            "open notifications, take a screenshot, read the screen, or lock the phone. " +
            "Start with laptop to control your laptop, like laptop open Chrome, laptop volume 40, or laptop shut down. " +
            "For anything else, I'll ask Ollama on your laptop, or Gemini if you've added an API key."

        val JOKES = listOf(
            "Why do programmers prefer dark mode? Because light attracts bugs.",
            "I told my phone a joke. It didn't laugh, but it did vibrate a little.",
            "Why did the computer go to the doctor? It had a virus.",
            "There are 10 kinds of people: those who understand binary and those who don't.",
            "Why was the math book sad? It had too many problems.",
            "My Wi-Fi went down for five minutes, so I talked to my family. They seem nice."
        )
    }
}
