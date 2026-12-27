package com.jp.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.vosk.Recognizer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs on a real or virtual phone: both voice engines, the wake word, and opening the app. */
@RunWith(AndroidJUnit4::class)
class OnPhoneTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    private val commands = Commands(listOf("youtube", "whatsapp", "chrome"), listOf("rahul", "priya", "arjun"), listOf("maths"))

    private fun clip(name: String): ShortArray {
        val b = inst.context.assets.open("$name.wav").use { it.readBytes() }
        val s = ByteBuffer.wrap(b, 44, b.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(s.remaining()).also { s.get(it) }
    }

    private fun understand(name: String): String {
        val voice = Loudness.level(clip(name))
        val text = ClearVoice.write(ctx, voice, commands.hints)
        assertNotNull("the strong engine isn't available", text)
        println("JARVIS $name -> $text")
        return commands.decide("", 0.0, text!!)
    }

    @Test fun strongEngineWritesSentences() = assertEquals("remind me to buy milk at 7 pm", understand("milk"))

    @Test fun callsAlwaysAskFirst() = assertEquals("did you mean call rahul", understand("rahul"))

    @Test fun strongEngineCanBeLoadedAgain() {
        understand("volume"); ClearVoice.unload()
        assertEquals("volume 45", understand("volume"))
    }

    @Test fun quickEngineKnowsTheCommands() {
        val m = Ears.take(ctx)
        val r = Recognizer(m, 16000f, JSONArray(commands.spoken.keys + "[unk]").toString()).apply { setWords(true) }
        val v = Loudness.level(clip("youtube"))
        r.acceptWaveForm(v, v.size)
        val o = JSONObject(r.finalResult)
        println("JARVIS quick -> $o")
        r.close(); Ears.giveBack()
        assertEquals("open youtube", commands.exact(o.getString("text")))
    }

    @Test fun hearsHisName() {
        val m = Ears.take(ctx)
        val r = Recognizer(m, 16000f, "[\"jarvis\",\"service\",\"travis\",\"harvest\",\"[unk]\"]").apply { setWords(true) }
        val gate = WakeGate(); val v = clip("jarvis"); var at = 0; var text = ""
        while (at + 1600 <= v.size) {
            for (b in gate.feed(v.copyOfRange(at, at + 1600))) if (r.acceptWaveForm(b, b.size)) text += r.result
            at += 1600
        }
        text += r.finalResult
        r.close(); Ears.giveBack()
        assertTrue(text, "jarvis" in text)
    }

    @Test fun opensAndStaysOpen() {
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.RECORD_AUDIO)
        ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().putString("name", "Tester").putBoolean("setup_seen", true).commit()
        val a = inst.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(8000)
        assertFalse(a.isFinishing)
        // The listener and its microphone loop
        inst.runOnMainSync { (a as MainActivity).setTouchless(true) }
        SystemClock.sleep(10000)
        assertNotNull("the listener didn't start", WakeWordService.instance)
        inst.runOnMainSync { Games.rest() }
        SystemClock.sleep(5000)
        inst.runOnMainSync { Games.wakeUp() }
        SystemClock.sleep(4000)
        assertNotNull(WakeWordService.instance)
        inst.runOnMainSync { a.finish() }
    }

    @Test fun paymentAppsAreRecognised() {
        assertTrue(Guard.isBlocked("com.phonepe.app"))
        assertFalse(Guard.isBlocked("com.whatsapp"))
        assertTrue(Games.isGame(ctx, "com.dts.freefireth"))
    }
}
