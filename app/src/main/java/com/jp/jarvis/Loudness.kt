package com.jp.jarvis

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Makes soft and loud voices the same strength before the speech engine hears them. */
object Loudness {

    fun rms(a: ShortArray, n: Int = a.size): Float {
        var s = 0.0
        for (i in 0 until n) s += a[i].toDouble() * a[i]
        return if (n == 0) 0f else sqrt(s / n).toFloat()
    }

    /** Nearly the loudest sample, ignoring single clicks. */
    fun peak(a: ShortArray, n: Int = a.size, keep: Double = 0.995): Int {
        val h = IntArray(1025)
        for (i in 0 until n) h[abs(a[i].toInt()) shr 5]++
        var left = ((1 - keep) * n).toInt()
        for (b in 1024 downTo 0) { left -= h[b]; if (left < 0) return (b + 1) shl 5 }
        return 32
    }

    /** Levels a whole recording. */
    fun level(a: ShortArray, n: Int = a.size): ShortArray {
        val g = 8192f / max(peak(a, n), 4)
        return ShortArray(n) { (a[it] * g).toInt().coerceIn(-32767, 32767).toShort() }
    }
}

/** Decides when someone starts and stops talking, compared with how loud the room is, not with a fixed number. */
class TalkDetector(private val endAfter: Int = 9, private val giveUp: Int = 60, private val longest: Int = 130) {

    enum class State { WAITING, TALKING, DONE, NOTHING }

    var state = State.WAITING; private set
    private val levels = ArrayList<Float>()
    private var loud = 0; private var quiet = 0; private var talked = 0
    private var top = 0f

    /** Give it the loudness of each tenth of a second. */
    fun feed(rms: Float): State {
        if (rms > 1f) levels += rms
        val floor = if (levels.isEmpty()) 0f else levels.sorted()[levels.size / 6]
        val room = min(floor, 1500f)
        val on = max(room * 1.9f, 30f)
        // Once talking, a quiet ending still counts, so the bar to stay on is lower.
        val stay = if (top > room * 9f) max(room * 1.45f, min(top * 0.06f, 400f)).coerceAtLeast(20f)
            else {
                // A noisy room: stop when mostly noise is left, and get stricter the longer it goes on.
                val share = 0.16f + 0.012f * max(0, levels.size - 25)
                max(room * 1.5f, room + min(share, 0.6f) * (top - room))
            }
        if (state == State.WAITING) {
            loud = if (rms > on) loud + 1 else 0
            if (loud >= 2) { state = State.TALKING; top = rms; talked = loud }
            else if (levels.size >= giveUp) state = State.NOTHING
        } else if (state == State.TALKING) {
            top = max(top * 0.995f, rms)
            if (rms > stay) { quiet = 0; talked++ } else quiet++
            // One short word: wait a little longer in case there is more.
            if (quiet >= endAfter + (if (talked < 5) 4 else 0) || levels.size >= longest) state = State.DONE
        }
        return state
    }
}

/** For the wake word: evens out loudness as it goes, and lets nothing through while the room is silent. */
class WakeGate {
    private val floors = FloatArray(50) { Float.MAX_VALUE }
    private var at = 0
    private var top = 650f
    private var gain = 12f
    private var quiet = 99
    private val before = ArrayDeque<ShortArray>()

    enum class Pass { SILENT, SPEECH, ENDED }
    var pass = Pass.SILENT; private set

    /** Returns the blocks to listen to, oldest first. Empty while the room is silent. */
    fun feed(block: ShortArray): List<ShortArray> {
        val rms = Loudness.rms(block)
        floors[at] = rms; at = (at + 1) % floors.size
        val known = floors.filter { it != Float.MAX_VALUE }.sorted()
        val room = known[known.size / 5]
        if (rms > room * 1.8f) top = max(top * 0.97f, Loudness.peak(block, keep = 0.99).toFloat())
        val g = min(min(12f, 8192f / max(top, 32f)), max(1f, 400f / max(room, 1f)))
        val out = ShortArray(block.size) { i ->
            (block[i] * (gain + (g - gain) * i / block.size)).toInt().coerceIn(-32767, 32767).toShort()
        }
        gain = g
        quiet = if (rms > max(room * 1.6f, 39f)) 0 else quiet + 1
        if (quiet > 8) {
            before.addLast(out); if (before.size > 4) before.removeFirst()
            pass = if (quiet == 9) Pass.ENDED else Pass.SILENT
            return emptyList()
        }
        pass = Pass.SPEECH
        if (before.isEmpty()) return listOf(out)
        val all = before.toList() + out
        before.clear()
        return all
    }
}
