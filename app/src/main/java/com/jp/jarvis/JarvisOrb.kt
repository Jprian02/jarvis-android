package com.jp.jarvis

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Jarvis orb: a spinning 3D sphere made of white dots.
 * It ripples with your voice while listening, spins fast while thinking and pulses while speaking.
 * Set [showLabel] to write "listening", "thinking" or "speaking" under it.
 */
class JarvisOrb @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class State { IDLE, LISTENING, THINKING, SPEAKING }

    var state: State = State.IDLE
        set(value) {
            field = value
            if (value != State.LISTENING) level = 0f
            invalidate()
        }

    /** Voice level 0..1, makes the sphere ripple while listening. */
    var level: Float = 0f
        set(value) {
            field = field * 0.6f + value.coerceIn(0f, 1f) * 0.4f
            invalidate()
        }

    /** Draw the state word under the sphere (the main screen uses this). */
    var showLabel: Boolean = false
        set(value) { field = value; invalidate() }

    // Points spread evenly over a sphere (Fibonacci sphere).
    private val count = 700
    private val px = FloatArray(count)
    private val py = FloatArray(count)
    private val pz = FloatArray(count)

    init {
        val golden = (Math.PI * (3.0 - sqrt(5.0))).toFloat()
        for (i in 0 until count) {
            val y = 1f - (i + 0.5f) / count * 2f
            val r = sqrt(1f - y * y)
            val t = golden * i
            px[i] = cos(t) * r
            py[i] = y
            pz[i] = sin(t) * r
        }
    }

    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val backdrop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.12f
    }

    private var angle = 0f
    private var time = 0f
    private var lastNanos = 0L

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = System.nanoTime()
            // Thirty pictures a second are plenty while it is just turning slowly.
            if (state == State.IDLE && lastNanos != 0L && now - lastNanos < 30_000_000L) return@addUpdateListener
            val dt = if (lastNanos == 0L) 0f else min((now - lastNanos) / 1e9f, 0.1f)
            lastNanos = now
            val speed = when (state) {
                State.IDLE -> 0.35f
                State.LISTENING -> 0.8f
                State.THINKING -> 2.6f
                State.SPEAKING -> 1.0f
            }
            angle += speed * dt
            time += dt
            invalidate()
        }
    }

    /** Only spins while you can see it, so it costs no battery behind other screens. */
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        lastNanos = 0L
        if (isVisible) { if (!animator.isStarted) animator.start() } else animator.cancel()
    }

    // Dots are drawn in groups of the same size and brightness: a few big draws instead of 700 small ones.
    private val groups = 12
    private val points = Array(groups) { FloatArray(count * 2) }
    private val filled = IntArray(groups)

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val labelH = if (showLabel) height * 0.16f else 0f
        val cx = width / 2f
        val cy = (height - labelH) / 2f
        val radius = min(width.toFloat(), height - labelH) / 2f * 0.86f
        if (radius <= 0f) return

        // A dark disc so the white dots show up over bright apps (invisible on the black main screen).
        if (!showLabel) canvas.drawCircle(cx, cy, radius * 1.12f, backdrop)

        val tilt = 0.35f
        val cosT = cos(tilt)
        val sinT = sin(tilt)
        val cosA = cos(angle)
        val sinA = sin(angle)
        val breathe = sin(time * 1.6f)
        val talk = (sin(time * 7f) + 1f) / 2f
        val dotBase = max(radius * 0.021f, 1.0f)

        // Back dots first, then front dots, so the front sits on top.
        filled.fill(0)
        for (i in 0 until count) {
            val x = px[i] * cosA + pz[i] * sinA
            val z = -px[i] * sinA + pz[i] * cosA
            val y = py[i] * cosT - z * sinT
            val zz = py[i] * sinT + z * cosT
            val ripple = when (state) {
                State.IDLE -> 1f + 0.015f * breathe
                State.LISTENING -> 1f + (0.025f + level * 0.11f) * sin(py[i] * 9f + time * 8f)
                State.THINKING -> 1f + 0.06f * sin(py[i] * 7f - time * 10f)
                State.SPEAKING -> 1f + 0.07f * talk * sin(px[i] * 5f + time * 4f)
            }
            val g = ((zz + 1f) / 2f * groups).toInt().coerceIn(0, groups - 1)
            val at = filled[g]
            points[g][at] = cx + x * radius * ripple
            points[g][at + 1] = cy + y * radius * ripple
            filled[g] = at + 2
        }
        for (g in 0 until groups) {
            val depth = (g + 0.5f) / groups
            dot.alpha = (35 + 220 * depth).toInt().coerceIn(0, 255)
            dot.strokeWidth = 2f * dotBase * (0.45f + 0.75f * depth)
            canvas.drawPoints(points[g], 0, filled[g], dot)
        }

        if (showLabel) {
            label.textSize = min(width * 0.075f, labelH * 0.45f)
            val word = when (state) {
                State.IDLE -> "jarvis"
                State.LISTENING -> "listening"
                State.THINKING -> "thinking"
                State.SPEAKING -> "speaking"
            }
            canvas.drawText(word, cx, height - labelH * 0.3f, label)
        }
    }
}
