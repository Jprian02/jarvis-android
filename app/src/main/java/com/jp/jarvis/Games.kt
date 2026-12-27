package com.jp.jarvis

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper

/**
 * While a game is open Jarvis rests: no microphone, no floating button, nothing drawn on the screen, and the
 * voice engine's memory is handed back to the game. He wakes up by himself when you leave the game.
 */
object Games {

    @Volatile var resting = false; private set
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val known = HashMap<String, Boolean>()

    // Games whose makers forgot to label them as games.
    private val names = listOf("com.dts.freefire", "com.pubg", "com.tencent.ig", "com.activision.callofduty", "com.supercell",
        "com.mojang", "com.roblox", "com.miHoYo", "com.HoYoverse", "com.ea.gp", "com.king.", "com.kiloo.", "com.mobile.legends", "com.garena.game")

    fun isOn(ctx: Context) = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).getBoolean("game_rest", true)

    fun forget() = known.clear()

    fun isGame(ctx: Context, pkg: String?): Boolean {
        if (pkg.isNullOrBlank() || pkg == ctx.packageName || pkg == "com.google.android.play.games") return false
        return known.getOrPut(pkg) {
            val extra = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).getStringSet("game_extra", emptySet()).orEmpty()
            pkg in extra || names.any { pkg.startsWith(it) } || try {
                @Suppress("DEPRECATION")
                ctx.packageManager.getApplicationInfo(pkg, 0).let {
                    it.category == ApplicationInfo.CATEGORY_GAME || it.flags and ApplicationInfo.FLAG_IS_GAME != 0
                }
            } catch (e: Exception) { false }
        }
    }

    /** Things that pop up over a game without leaving it: notifications, keyboards, the phone's own game panel. */
    fun isOnTop(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p == "android" || listOf("systemui", "inputmethod", "keyboard", "gamespace", "oplus.games", "gameassistant", "screenshot", "permissioncontroller").any { it in p }
    }

    fun rest() {
        if (resting) return
        resting = true
        WakeWordService.instance?.applySettings()
        // The listener needs a moment to let go of the engine before its memory is freed.
        main.postDelayed({ if (resting) { WakeWordService.instance?.forgetEngine(); Ears.unload(); ClearVoice.unload() } }, 3000)
    }

    fun wakeUp() {
        if (!resting) return
        resting = false
        WakeWordService.instance?.applySettings()
    }
}
