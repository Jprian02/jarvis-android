package com.jp.jarvis

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * Carries out what Brain decided, the same way everywhere (app screen, bubble, touchless, routines).
 */
class Executor(
    private val ctx: Context,
    private val prefs: SharedPreferences,
    private val brain: Brain,
    /** Show text to the user (chat bubble, panel, ...). */
    private val show: (String) -> Unit,
    /** Speak text; the flag asks to listen again afterwards. */
    private val speak: (String, Boolean) -> Unit,
    /** Get Jarvis out of the way before acting on another app's screen. */
    private val beforeScreen: () -> Unit,
    /** Open part of the Jarvis app: "routines", "quick", "settings". */
    private val openUi: (String) -> Unit,
    /** Tell the UI Jarvis is busy thinking. */
    private val thinking: (Boolean) -> Unit = {}
) {
    private val main = Handler(Looper.getMainLooper())

    fun run(command: String) {
        val reply = try {
            brain.handle(command)
        } catch (e: Exception) {
            Reply("Something went wrong: ${e.message}")
        }
        if (reply == null) askClaude(command) else execute(reply)
    }

    fun execute(r: Reply) {
        val lap = r.laptop
        if (lap != null) {
            runLaptop(lap); return
        }
        val ui = r.ui
        if (ui != null) {
            show(r.text); speak(r.text, false); openUi(ui); return
        }
        val vision = r.vision
        if (vision != null) {
            runVision(vision, r.visionPrompt, r.text); return
        }
        val steps = r.steps
        if (steps != null) {
            show(r.text); speak(r.text, false)
            main.postDelayed({ runSteps(steps, 0, mutableListOf(), false) }, 1500)
            return
        }
        val action = r.screen
        if (action == null) {
            show(r.text); speak(r.text, r.listenAgain || r.text.endsWith("?")); return
        }
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            needScreenControl(); return
        }
        show(r.text)
        beforeScreen()
        main.postDelayed({
            val result = try { action(svc) } catch (e: Exception) { "I couldn't do that." }
            if (result.isNotBlank()) { show(result); speak(result, false) }
        }, 700)
    }

    private fun needScreenControl() {
        val m = "I need screen control for that. Turn on Jarvis in Accessibility, then ask again."
        show(m); speak(m, false)
        try {
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        } catch (e: Exception) {}
    }

    // ---------------- Quick commands ----------------

    private fun runSteps(steps: List<String>, i: Int, done: MutableList<String>, hidden: Boolean) {
        var isHidden = hidden
        if (i >= steps.size) {
            val summary = "Done: " + done.joinToString(", ").ifBlank { "nothing to do" } + "."
            show(summary)
            return
        }
        val step = steps[i]
        val r = try { brain.handle(step) } catch (e: Exception) { null }
        var wait = 1200L
        val lap = r?.laptop
        if (r == null || r.steps != null || r.vision != null || r.ui != null) {
            done += "skipped \"$step\""
        } else if (lap != null) {
            if (Laptop.isSet(prefs)) { Laptop.send(prefs, lap) {}; done += step } else done += "skipped \"$step\" (laptop not connected)"
        } else {
            val action = r.screen
            if (action == null) {
                done += step
            } else {
                val svc = JarvisAccessibilityService.instance
                if (svc == null) {
                    done += "skipped \"$step\" (screen control off)"
                } else {
                    if (!isHidden) { beforeScreen(); isHidden = true }
                    wait = 1500L
                    main.postDelayed({ try { action(svc) } catch (e: Exception) {} }, 600)
                    done += step
                }
            }
        }
        val h = isHidden
        main.postDelayed({ runSteps(steps, i + 1, done, h) }, wait)
    }

    // ---------------- Vision ----------------

    private fun runVision(v: Vision, prompt: String, intro: String) {
        if (v == Vision.CAMERA) {
            show(intro)
            VisionActivity.open(ctx, prompt)
            return
        }
        // Screen vision
        val svc = JarvisAccessibilityService.instance
        if (svc == null) { needScreenControl(); return }
        if (!ClaudeChat.hasKey(prefs)) {
            // Without a key, read the screen's text out instead.
            show("Reading the screen.")
            beforeScreen()
            main.postDelayed({
                val t = svc.readScreen()
                show(t); speak(t, false)
            }, 700)
            return
        }
        show(intro); speak(intro, false)
        beforeScreen()
        main.postDelayed({
            svc.captureScreen { bmp ->
                if (bmp == null) {
                    val m = if (Guard.isBlocked(svc.currentPackage())) Guard.REFUSAL else "I couldn't take a screenshot here."
                    show(m); speak(m, false)
                    return@captureScreen
                }
                thinking(true)
                ImageTools.askClaude(ctx, bmp, prompt) { answer ->
                    thinking(false)
                    show(answer); speak(answer, false)
                }
            }
        }, 900)
    }

    // ---------------- Laptop ----------------

    private fun runLaptop(command: String) {
        if (!Laptop.isSet(prefs)) {
            val m = "Connect your laptop first. Run Jarvis Laptop on it, then type its address and code in my settings."
            show(m); speak(m, false); openUi("settings")
            return
        }
        thinking(true)
        Laptop.send(prefs, command) { answer ->
            thinking(false)
            val ask = answer.trim().endsWith("?")
            if (ask) brain.expectLaptopReply()
            show(answer); speak(answer, ask)
        }
    }

    // ---------------- Claude / Gemini ----------------

    private fun askClaude(text: String) {
        if (!Ears.online(ctx) && !Laptop.isSet(prefs)) {
            val m = "I'm offline, and I don't have a command for \"$text\"."
            show(m); speak(m, false)
            return
        }
        if (!ClaudeChat.canAnswer(prefs)) {
            brain.webSearch(text)
            var msg = "Here's what I found on the web."
            if (!prefs.getBoolean("told_about_key", false)) {
                prefs.edit().putBoolean("told_about_key", true).apply()
                msg += " Connect your laptop or add a Gemini API key in settings and I can answer questions myself."
            }
            show(msg); speak(msg, false)
            return
        }
        thinking(true)
        ClaudeChat.ask(prefs, text) { answer ->
            thinking(false)
            show(answer); speak(answer, answer.endsWith("?"))
        }
    }
}
