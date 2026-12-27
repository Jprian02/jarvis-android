package com.jp.jarvis

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.WindowManager

/** Little numbers drawn over everything you can tap, so "tap 7" works on any screen, offline. */
class ScreenNumbers(private val service: AccessibilityService) {

    private var view: View? = null
    private var spots: List<Rect> = emptyList()

    val isShown get() = view != null
    val hasSpots get() = spots.isNotEmpty()
    fun clear() { hide(); spots = emptyList() }
    fun spot(number: Int): Rect? = spots.getOrNull(number - 1)

    fun show(found: List<Rect>) {
        hide()
        spots = found
        val v = Labels(service, found)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        try {
            service.getSystemService(WindowManager::class.java).addView(v, p)
            view = v
        } catch (e: Exception) { spots = emptyList() }
    }

    fun hide() {
        view?.let { try { service.getSystemService(WindowManager::class.java).removeView(it) } catch (e: Exception) {} }
        view = null
    }

    private class Labels(ctx: Context, private val spots: List<Rect>) : View(ctx) {
        private val d = resources.displayMetrics.density
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt(); textSize = 12 * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6101418.toInt() }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E5FF.toInt(); style = Paint.Style.STROKE; strokeWidth = d }
        private val at = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            getLocationOnScreen(at)
            spots.forEachIndexed { i, r ->
                val s = (i + 1).toString()
                val w = text.measureText(s) + 10 * d
                val h = 18 * d
                val x = (r.left - at[0]).toFloat().coerceIn(0f, (width - w).coerceAtLeast(0f))
                val y = (r.top - at[1]).toFloat().coerceIn(0f, (height - h).coerceAtLeast(0f))
                val box = RectF(x, y, x + w, y + h)
                canvas.drawRoundRect(box, 6 * d, 6 * d, fill)
                canvas.drawRoundRect(box, 6 * d, 6 * d, edge)
                canvas.drawText(s, box.centerX(), box.centerY() - (text.ascent() + text.descent()) / 2, text)
            }
        }
    }
}
