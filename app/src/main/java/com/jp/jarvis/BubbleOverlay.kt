package com.jp.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * The floating Jarvis orb that sits over any app (tap to talk, drag to move, long-press to open Jarvis),
 * plus a Bixby-style card at the bottom of the screen that shows what you said and Jarvis's answer.
 */
class BubbleOverlay(private val ctx: Context, private val onTap: () -> Unit) {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val d = ctx.resources.displayMetrics.density

    private var orb: JarvisOrb? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var panel: LinearLayout? = null
    private var heardView: TextView? = null
    private var replyView: TextView? = null
    private val hidePanel = Runnable { removePanel() }

    fun canDraw() = Settings.canDrawOverlays(ctx)
    val isBubbleShown get() = orb != null

    // ---------------- Bubble ----------------

    @SuppressLint("ClickableViewAccessibility")
    fun showBubble() {
        if (orb != null || !canDraw()) return
        val size = (64 * d).toInt()
        val p = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("bubble_x", ctx.resources.displayMetrics.widthPixels - size - (8 * d).toInt())
            y = prefs.getInt("bubble_y", (ctx.resources.displayMetrics.heightPixels * 0.55f).toInt())
        }
        val view = JarvisOrb(ctx)
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false
        val longPress = Runnable {
            if (!moved) {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                moved = true // don't also count as a tap
            }
        }
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; moved = false
                    main.postDelayed(longPress, 600)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > 12 * d || abs(dy) > 12 * d) {
                        if (!moved) main.removeCallbacks(longPress)
                        moved = true
                        p.x = startX + dx.toInt(); p.y = startY + dy.toInt()
                        try { wm.updateViewLayout(view, p) } catch (ex: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (moved) {
                        snapToEdge(view, p)
                    } else {
                        onTap()
                    }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            true
        }
        try {
            wm.addView(view, p)
            orb = view
            orbParams = p
        } catch (e: Exception) {}
    }

    private fun snapToEdge(view: View, p: WindowManager.LayoutParams) {
        val w = ctx.resources.displayMetrics.widthPixels
        val size = p.width
        p.x = if (p.x + size / 2 < w / 2) (4 * d).toInt() else w - size - (4 * d).toInt()
        try { wm.updateViewLayout(view, p) } catch (e: Exception) {}
        prefs.edit().putInt("bubble_x", p.x).putInt("bubble_y", p.y).apply()
    }

    fun hideBubble() {
        orb?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        orb = null
        orbParams = null
    }

    fun setState(state: JarvisOrb.State) { orb?.state = state }
    fun setLevel(level: Float) { orb?.level = level }

    // ---------------- Panel (Bixby-style card) ----------------

    private fun ensurePanel(): Boolean {
        if (panel != null) return true
        if (!canDraw()) return false
        val pad = (16 * d).toInt()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.panel_bg)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { removePanel() }
        }
        card.addView(TextView(ctx).apply {
            text = "J.A.R.V.I.S."
            setTextColor(0xFF00E5FF.toInt())
            textSize = 13f
            letterSpacing = 0.25f
            typeface = android.graphics.Typeface.MONOSPACE
        })
        heardView = TextView(ctx).apply {
            setTextColor(0xFF7A93A8.toInt())
            textSize = 15f
            setPadding(0, (6 * d).toInt(), 0, 0)
        }
        replyView = TextView(ctx).apply {
            setTextColor(0xFFE6F7FF.toInt())
            textSize = 17f
            setPadding(0, (6 * d).toInt(), 0, 0)
            maxLines = 8
        }
        card.addView(heardView)
        card.addView(replyView)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = (24 * d).toInt()
            horizontalMargin = 0.03f
        }
        return try {
            wm.addView(card, p)
            panel = card
            true
        } catch (e: Exception) {
            false
        }
    }

    fun panelListening() {
        if (!ensurePanel()) return
        main.removeCallbacks(hidePanel)
        heardView?.text = "Listening…"
        replyView?.text = ""
    }

    fun panelHeard(text: String) {
        if (!ensurePanel()) return
        main.removeCallbacks(hidePanel)
        heardView?.text = "“$text”"
        replyView?.text = "…"
    }

    fun panelReply(text: String) {
        if (text.isBlank() || !ensurePanel()) return
        main.removeCallbacks(hidePanel)
        replyView?.text = text
        main.postDelayed(hidePanel, (5000 + text.length * 45L).coerceAtMost(15000))
    }

    fun removePanel() {
        main.removeCallbacks(hidePanel)
        panel?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        panel = null
        heardView = null
        replyView = null
    }

    fun release() {
        removePanel()
        hideBubble()
    }
}
