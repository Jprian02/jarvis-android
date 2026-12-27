package com.jp.jarvis

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.PrintWriter
import java.io.StringWriter

/** If Jarvis ever stops, this shows the reason on screen instead of just closing. Nothing is sent anywhere. */
class JarvisApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 28 && getProcessName().endsWith(":report")) return
        Guard.extra = getSharedPreferences("jarvis", MODE_PRIVATE).getStringSet("pay_extra", emptySet()).orEmpty().toSet()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val w = StringWriter()
                error.printStackTrace(PrintWriter(w))
                CrashReport.open(this, "Thread: ${thread.name}\n$w")
            } catch (e: Throwable) {}
            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(10)
        }
    }
}

object CrashReport {
    fun open(ctx: Context, details: String) {
        val head = "Jarvis 5.0, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n\n"
        // Never show a key or code, even if an error message happens to contain one.
        val safe = details.replace(Regex("AIza[\\w-]+|sk-[\\w-]+"), "(key hidden)").replace(Regex("key=[^&\\s]+"), "key=(hidden)")
        ctx.startActivity(Intent(ctx, CrashActivity::class.java).putExtra("text", head + safe.take(12000))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    /** Crashes inside the speech engine can't be caught, but Android remembers them. Returns details once per crash. */
    fun lastNativeCrash(ctx: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
            val seen = prefs.getLong("crash_seen", 0L)
            val x = ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 5)
                .firstOrNull { it.timestamp > seen && (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || it.reason == ApplicationExitInfo.REASON_ANR) }
                ?: return null
            prefs.edit().putLong("crash_seen", x.timestamp).apply()
            val trace = try { x.traceInputStream?.use { String(it.readBytes().take(200_000).toByteArray(), Charsets.ISO_8859_1) } } catch (e: Exception) { null }
            val words = Regex("[\\x20-\\x7e]{5,}").findAll(trace.orEmpty()).map { it.value }.take(150).joinToString("\n")
            "Reason ${x.reason}: ${x.description}\n$words"
        } catch (e: Throwable) { null }
    }
}

/** Runs in its own process, so it still opens when the rest of Jarvis can't. */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val report = intent.getStringExtra("text").orEmpty()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad); setBackgroundColor(0xFF050B14.toInt()) }
        box.addView(TextView(this).apply {
            text = "Jarvis stopped"; textSize = 24f; setTextColor(0xFFE6F7FF.toInt())
        })
        box.addView(TextView(this).apply {
            text = "This is the reason. Take a screenshot or copy it, and send it to Claude."; textSize = 16f; setTextColor(0xFF7A93A8.toInt())
        })
        box.addView(Button(this).apply {
            text = "Copy report"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Jarvis report", report))
                text = "Copied"
            }
        })
        box.addView(Button(this).apply {
            text = "Open Jarvis again"
            setOnClickListener {
                startActivity(Intent(this@CrashActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            }
        })
        box.addView(ScrollView(this).apply {
            addView(TextView(this@CrashActivity).apply {
                text = report; textSize = 12f; setTextIsSelectable(true); setTextColor(0xFFE6F7FF.toInt()); typeface = android.graphics.Typeface.MONOSPACE
            })
        })
        setContentView(box)
    }
}
