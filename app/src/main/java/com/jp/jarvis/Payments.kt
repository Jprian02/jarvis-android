package com.jp.jarvis

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings

/**
 * When a payment or bank app opens, Jarvis closes himself completely: microphone, floating button and screen
 * control all go off, and his process ends. A quiet notification brings him back with one tap.
 */
object Payments {

    private const val OFF = "pay_off"                  // closed for a payment app, waiting to be brought back
    private const val HAD_CONTROL = "pay_had_control"
    private const val CHANNEL = "jarvis_payments"
    private const val NOTE = 77
    @Volatile private var closing = false

    private fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    fun isOn(ctx: Context) = prefs(ctx).getBoolean("pay_shutdown", true)
    fun isOff(ctx: Context) = prefs(ctx).getBoolean(OFF, false)

    /** Should Jarvis close for this app? */
    fun closesFor(ctx: Context, pkg: String?) = !closing && isOn(ctx) && Guard.isBlocked(pkg)

    /** Screen control goes first, because that is what payment apps look for. */
    fun shutDown(from: Context, pkg: String) {
        if (closing) return
        closing = true
        val ctx = from.applicationContext
        val control = JarvisAccessibilityService.instance
        // commit, not apply: this process is about to end.
        prefs(ctx).edit().putBoolean(OFF, true).putBoolean(HAD_CONTROL, control != null).commit()
        try { control?.closeForPayment() } catch (e: Exception) {}
        note(ctx, pkg)
        val main = Handler(Looper.getMainLooper())
        // A moment for a reply that is just being shown, then the rest.
        main.postDelayed({
            try { ctx.stopService(Intent(ctx, WakeWordService::class.java)) } catch (e: Exception) {}
            try { ctx.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() } } catch (e: Exception) {}
        }, 300)
        main.postDelayed({ Process.killProcess(Process.myPid()) }, 1500)
    }

    /** Called when you open Jarvis again. Returns true if screen control still has to be switched on by hand. */
    fun comeBack(ctx: Context): Boolean {
        if (closing || !isOff(ctx)) return false
        val had = prefs(ctx).getBoolean(HAD_CONTROL, false)
        prefs(ctx).edit().putBoolean(OFF, false).putBoolean(HAD_CONTROL, false).apply()
        try { ctx.getSystemService(NotificationManager::class.java).cancel(NOTE) } catch (e: Exception) {}
        return had && JarvisAccessibilityService.instance == null && !switchControlOn(ctx)
    }

    /** Only works if you once allowed it from a computer (see the README). Otherwise Android wants you to do it. */
    private fun switchControlOn(ctx: Context): Boolean = try {
        val me = ComponentName(ctx, JarvisAccessibilityService::class.java).flattenToString()
        val now = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        if (!now.split(":").contains(me))
            Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (now.isBlank()) me else "$now:$me")
        Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        true
    } catch (e: SecurityException) { false }

    private fun note(ctx: Context, pkg: String) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Closed for payments", NotificationManager.IMPORTANCE_LOW))
            val app = try { ctx.packageManager.let { it.getApplicationLabel(it.getApplicationInfo(pkg, 0)).toString() } } catch (e: Exception) { "a payment app" }
            val open = PendingIntent.getActivity(ctx, NOTE,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(NOTE, Notification.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_mic).setContentTitle("Jarvis is off for $app")
                .setContentText("Finished paying? Tap to turn me back on.").setContentIntent(open).setAutoCancel(true).build())
        } catch (e: Exception) {}
    }

    /** Turns "Amazon, Slice" into the packages of those apps on this phone. */
    fun packagesFor(ctx: Context, names: String): Set<String> {
        val want = names.lowercase().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (want.isEmpty()) return emptySet()
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { it.loadLabel(pm).toString().lowercase().trim() in want && it.activityInfo.packageName != ctx.packageName }
            .map { it.activityInfo.packageName }.toSet()
    }
}
