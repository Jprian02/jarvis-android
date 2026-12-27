package com.jp.jarvis

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

// =====================================================================
// Quick commands: one phrase runs several commands ("good night" -> ...)
// =====================================================================

data class QuickCommand(val phrase: String, val actions: List<String>)

object QuickCommands {

    fun load(prefs: SharedPreferences): MutableList<QuickCommand> {
        val list = mutableListOf<QuickCommand>()
        val arr = runCatching { JSONArray(prefs.getString("quick", "[]")) }.getOrElse { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val acts = o.optJSONArray("actions") ?: JSONArray()
            list += QuickCommand(o.optString("phrase"), (0 until acts.length()).map { acts.optString(it) }.filter { it.isNotBlank() })
        }
        return list
    }

    fun save(prefs: SharedPreferences, list: List<QuickCommand>) {
        val arr = JSONArray()
        for (q in list) arr.put(JSONObject().put("phrase", q.phrase).put("actions", JSONArray(q.actions)))
        prefs.edit().putString("quick", arr.toString()).apply()
    }

    fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    fun find(prefs: SharedPreferences, said: String): QuickCommand? {
        val n = norm(said)
        return load(prefs).firstOrNull { norm(it.phrase) == n }
    }

    fun add(prefs: SharedPreferences, phrase: String, actions: List<String>) {
        val list = load(prefs)
        list.removeAll { norm(it.phrase) == norm(phrase) }
        list += QuickCommand(phrase.trim(), actions)
        save(prefs, list)
    }

    fun remove(prefs: SharedPreferences, phrase: String): Boolean {
        val list = load(prefs)
        val removed = list.removeAll { norm(it.phrase) == norm(phrase) }
        save(prefs, list)
        return removed
    }

    /** Splits "mute, flashlight off and then lock the phone" into separate commands. */
    fun splitActions(text: String): List<String> =
        text.split(Regex("\\n|,|;|\\band then\\b|\\bthen\\b|\\balso\\b"))
            .map { it.trim().removePrefix("and ").trim() }
            .filter { it.isNotBlank() }

    /** Starter examples so the list isn't empty the first time. */
    fun ensureExamples(prefs: SharedPreferences) {
        if (prefs.getBoolean("quick_examples", false)) return
        prefs.edit().putBoolean("quick_examples", true).apply()
        if (load(prefs).isNotEmpty()) return
        save(
            prefs, listOf(
                QuickCommand("good night", listOf("set an alarm for 6:30 am", "volume 20 percent", "turn off the flashlight", "do not disturb on")),
                QuickCommand("good morning", listOf("do not disturb off", "briefing", "battery")),
                QuickCommand("study mode", listOf("do not disturb on", "volume 0 percent", "set a timer for 45 minutes"))
            )
        )
    }
}

// =====================================================================
// Routines: run commands automatically on a trigger
// =====================================================================

data class Routine(
    val id: Int,
    val name: String,
    val trigger: String,       // time, charger_on, charger_off, headphones_on, headphones_off, battery_low
    val hour: Int,
    val minute: Int,
    val actions: List<String>,
    val enabled: Boolean
)

object Routines {

    val TRIGGERS = listOf("time", "charger_on", "charger_off", "headphones_on", "headphones_off", "battery_low")
    val TRIGGER_LABELS = listOf(
        "At a time every day", "Charger plugged in", "Charger unplugged",
        "Headphones connected", "Headphones disconnected", "Battery low"
    )

    fun label(r: Routine): String = when (r.trigger) {
        "time" -> "Every day at ${Parsers.formatTime(r.hour, r.minute)}"
        else -> TRIGGER_LABELS.getOrElse(TRIGGERS.indexOf(r.trigger)) { r.trigger }
    }

    fun load(prefs: SharedPreferences): MutableList<Routine> {
        val list = mutableListOf<Routine>()
        val arr = runCatching { JSONArray(prefs.getString("routines", "[]")) }.getOrElse { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val acts = o.optJSONArray("actions") ?: JSONArray()
            list += Routine(
                o.optInt("id"), o.optString("name"), o.optString("trigger"), o.optInt("hour"), o.optInt("minute"),
                (0 until acts.length()).map { acts.optString(it) }.filter { it.isNotBlank() }, o.optBoolean("enabled", true)
            )
        }
        return list
    }

    fun save(ctx: Context, prefs: SharedPreferences, list: List<Routine>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(
                JSONObject().put("id", r.id).put("name", r.name).put("trigger", r.trigger)
                    .put("hour", r.hour).put("minute", r.minute).put("actions", JSONArray(r.actions)).put("enabled", r.enabled)
            )
        }
        prefs.edit().putString("routines", arr.toString()).apply()
        scheduleAll(ctx)
        WakeWordService.refresh(ctx)
    }

    fun nextId(list: List<Routine>) = (list.maxOfOrNull { it.id } ?: 0) + 1

    fun hasEventRoutines(prefs: SharedPreferences) = load(prefs).any { it.enabled && it.trigger != "time" }

    fun forTrigger(prefs: SharedPreferences, trigger: String) = load(prefs).filter { it.enabled && it.trigger == trigger }

    // ---------- Time routines: AlarmManager ----------

    private fun pending(ctx: Context, id: Int): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, 1000 + id,
            Intent(ctx, RoutineReceiver::class.java).putExtra("id", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    fun scheduleAll(ctx: Context) {
        val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        val am = ctx.getSystemService(AlarmManager::class.java)
        for (r in load(prefs)) {
            val pi = pending(ctx, r.id)
            am.cancel(pi)
            if (!r.enabled || r.trigger != "time") continue
            val c = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, r.hour)
                set(Calendar.MINUTE, r.minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
            }
            val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi)
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi)
            }
        }
    }

    /** Runs a routine: through the Jarvis service if it's running (so it can talk), else quietly. */
    fun run(ctx: Context, r: Routine) {
        val svc = WakeWordService.instance
        if (svc != null) {
            svc.runRoutine(r)
            return
        }
        HeadlessRunner(ctx.applicationContext).run(r.actions) { done ->
            notify(ctx, "Routine \"${r.name}\" ran", done.joinToString(" · ").ifBlank { "Done" })
        }
    }

    fun notify(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("jarvis_routines") == null) {
            nm.createNotificationChannel(NotificationChannel("jarvis_routines", "Routines", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val n = android.app.Notification.Builder(ctx, "jarvis_routines")
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        try { nm.notify(2000 + (System.currentTimeMillis() % 1000).toInt(), n) } catch (e: SecurityException) {}
    }
}

/** Fires time routines. */
class RoutineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra("id", -1)
        val prefs = context.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        val r = Routines.load(prefs).firstOrNull { it.id == id }
        val pending = goAsync()
        if (r != null && r.enabled) Routines.run(context, r)
        Routines.scheduleAll(context) // book tomorrow's run
        Handler(Looper.getMainLooper()).postDelayed({ pending.finish() }, 9000)
    }
}

/** After a restart: re-book time routines and bring back the bubble / triggers. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Payments.comeBack(context)
        Routines.scheduleAll(context)
        WakeWordService.refresh(context)
    }
}

/** Runs commands with no screen or voice (used for routines when the Jarvis service isn't running). */
class HeadlessRunner(private val app: Context) : Host {
    override val ctx: Context get() = app
    override val prefs: SharedPreferences = app.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    override fun has(permission: String) = app.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    override fun askPermissions(permissions: Array<String>, retryCommand: String) {}
    override fun stopSpeaking() {}
    override fun setTouchless(on: Boolean) = "Open Jarvis to change touchless mode."
    override fun setBubble(on: Boolean) = "Open Jarvis to change the bubble."

    private val main = Handler(Looper.getMainLooper())
    private val brain = Brain(this)

    fun run(actions: List<String>, onDone: (List<String>) -> Unit) {
        val results = mutableListOf<String>()
        fun step(i: Int) {
            if (i >= actions.size) { onDone(results); return }
            val r = try { brain.handle(actions[i]) } catch (e: Exception) { null }
            if (r == null) {
                results += "Skipped \"${actions[i]}\""
            } else {
                val action = r.screen
                val svc = JarvisAccessibilityService.instance
                if (action == null) results += r.text
                else if (svc == null) results += "Skipped \"${actions[i]}\" (screen control is off)"
                else results += action(svc).ifBlank { r.text }
            }
            main.postDelayed({ step(i + 1) }, 1200)
        }
        step(0)
    }
}
