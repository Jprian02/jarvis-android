package com.jp.jarvis

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import java.util.Locale

enum class Touch { TAP, LONG, DOUBLE }

/**
 * Gives Jarvis "hands": it can tap, scroll, swipe, type, go back/home and read the screen.
 * It only looks at the screen when you give a command, and it refuses to touch payment apps.
 */
class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set
    }

    /** Last app (other than Jarvis) that was on screen. */
    @Volatile
    var lastAppPackage: String? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (Payments.isOff(this)) { Payments.comeBack(this); WakeWordService.refresh(this) }
    }

    private val leftGame = Runnable {
        val now = currentPackage() ?: return@Runnable          // nothing readable yet: stay as we are
        if (now != packageName && !Games.isOnTop(now) && !Games.isGame(this, now)) Games.wakeUp()
    }

    private fun watchGames(app: String?) {
        if (app == null) return
        if (Games.isOn(this) && Games.isGame(this, app)) {
            main.removeCallbacks(leftGame)
            numbers.clear()
            Games.rest()
        } else if (Games.resting && app != packageName && !Games.isOnTop(app)) {
            main.removeCallbacks(leftGame)
            main.postDelayed(leftGame, 1200)
        }
    }

    /** Switches screen control off in Android's settings, so payment apps see that nothing is watching. */
    fun closeForPayment() {
        numbers.clear()
        instance = null
        disableSelf()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val app = event.packageName?.toString()
            if (Payments.closesFor(this, app)) { Payments.shutDown(this, app!!); return }
            watchGames(app)
        }
        // The numbers belong to the app they were drawn on. Jarvis's own pop-up on top of it doesn't count.
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && numbers.isShown) {
            main.removeCallbacks(checkNumbers)
            main.postDelayed(checkNumbers, 800)
        }
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            if (pkg != packageName) lastAppPackage = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        numbers.hide()
        main.removeCallbacks(leftGame)
        Games.wakeUp()          // without screen control nobody would notice the game closing
        instance = null
        super.onDestroy()
    }

    fun openJarvis() {
        AssistPopupActivity.open(this, listen = true)
    }

    fun currentPackage(): String? = rootInActiveWindow?.packageName?.toString()

    /** Runs a screen action unless a payment app is in front. */
    fun guarded(block: (AccessibilityNodeInfo) -> String): String {
        val root = rootInActiveWindow ?: return "I can't see the screen right now. Try again."
        if (Guard.isBlocked(root.packageName?.toString())) return Guard.REFUSAL
        return block(root)
    }

    fun global(action: Int): Boolean = performGlobalAction(action)

    // ---------- Scrolling and swiping ----------

    fun scroll(forward: Boolean): String = guarded { root ->
        renumber()
        val node = findLargestScrollable(root) ?: return@guarded "There's nothing to scroll here."
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (node.performAction(action)) "" else if (forward) "That's the end." else "That's the top."
    }

    /** Next or previous page, photo or tab. */
    fun swipeHorizontal(toLeft: Boolean): String = guarded { root ->
        val wanted = if (toLeft) setOf(android.R.id.accessibilityActionPageRight, android.R.id.accessibilityActionScrollRight)
            else setOf(android.R.id.accessibilityActionPageLeft, android.R.id.accessibilityActionScrollLeft)
        var best: AccessibilityNodeInfo? = null; var bestArea = 0; var action = 0
        val r = Rect()
        walk(root) { n ->
            if (!n.isVisibleToUser || !n.isScrollable) return@walk
            val kind = n.className?.toString().orEmpty()
            val sideways = n.actionList.map { it.id }.firstOrNull { it in wanted }
                ?: if ("ViewPager" in kind || "HorizontalScroll" in kind || "Gallery" in kind)
                    (if (toLeft) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) else return@walk
            n.getBoundsInScreen(r)
            val area = r.width() * r.height()
            if (area > bestArea) { best = n; bestArea = area; action = sideways }
        }
        if (best?.performAction(action) == true) "" else "I couldn't swipe here."
    }

    /**
     * Presses something directly, without a pretend finger. Pretend fingers need a permission that makes Android
     * pass every real touch through a filter, which can make a held button in a game let go.
     */
    private fun press(node: AccessibilityNodeInfo, how: Touch): Boolean {
        val action = if (how == Touch.LONG) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            val can = n.actionList.any { it.id == action } || (if (how == Touch.LONG) n.isLongClickable else n.isClickable)
            if (can && n.performAction(action)) {
                val again = n
                if (how == Touch.DOUBLE) main.postDelayed({ if (!Guard.isBlocked(currentPackage())) again.performAction(action) }, 130)
                return true
            }
            n = n.parent
        }
        return how != Touch.LONG && node.isFocusable && node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private fun findLargestScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        val r = Rect()
        walk(root) { n ->
            if (n.isScrollable && n.isVisibleToUser) {
                n.getBoundsInScreen(r)
                val area = r.width() * r.height()
                if (area > bestArea) { best = n; bestArea = area }
            }
        }
        return best
    }

    // ---------- Tapping ----------

    /** Taps the button, link or item whose text best matches [target]. */
    fun tap(target: String): String = guarded { root ->
        val want = norm(target)
        if (want.isEmpty()) return@guarded "What should I tap?"
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MAX_VALUE
        walk(root) { n ->
            if (!n.isVisibleToUser) return@walk
            val label = norm(labelOf(n))
            if (label.isEmpty()) return@walk
            val score = when {
                label == want -> 0
                label.startsWith(want) -> 1
                label.contains(want) -> 2
                want.contains(label) && label.length >= 3 -> 3
                else -> return@walk
            }
            if (score < bestScore) { best = n; bestScore = score }
        }
        val found = best ?: return@guarded "I couldn't find \"$target\" on the screen."
        val label = labelOf(found).ifBlank { target }.take(40)

        if (press(found, Touch.TAP)) "Tapped $label." else "I found $label but couldn't tap it."
    }

    // ---------- Numbers, long press, double tap ----------

    private val numbers by lazy { ScreenNumbers(this) }
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private var numbersPackage: String? = null
    private val checkNumbers = Runnable {
        val now = currentPackage()
        if (numbers.isShown && now != null && now != packageName && now != numbersPackage) numbers.clear()
    }

    private fun touchables(root: AccessibilityNodeInfo): Map<Rect, AccessibilityNodeInfo> {
        val seen = LinkedHashMap<Rect, AccessibilityNodeInfo>()
        val dm = resources.displayMetrics
        walk(root) { n ->
            if (n.isVisibleToUser && (n.isClickable || n.isEditable || n.isCheckable || n.isLongClickable)) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (r.width() > 8 && r.height() > 8 && r.top < dm.heightPixels * 1.1) seen.putIfAbsent(r, n)
            }
        }
        return seen.entries.sortedBy { (it.key.top / 40) * 10000 + it.key.left }.take(120).associate { it.key to it.value }
    }

    fun showNumbers(): String = guarded { root ->
        val list = touchables(root).keys.toList()
        if (list.isEmpty()) return@guarded "I don't see anything to tap here."
        numbers.show(list)
        numbersPackage = root.packageName?.toString()
        ""
    }

    /** After a scroll the old numbers point at the wrong things, so draw them again. */
    private fun renumber() { if (numbers.isShown) { numbers.hide(); main.postDelayed({ showNumbers() }, 700) } }

    fun hideNumbers(): String { numbers.clear(); return "" }

    fun touchNumber(n: Int, how: Touch): String = guarded { root ->
        if (!numbers.hasSpots) return@guarded tap(n.toString())      // like a calculator key
        val r = numbers.spot(n) ?: return@guarded "There's no number $n here."
        val node = touchables(root)[r]
        if (node == null) { showNumbers(); return@guarded "The screen moved. Look at the new numbers." }
        numbers.clear()
        if (press(node, how)) "" else "That one can't be pressed that way."
    }

    fun touchText(target: String, how: Touch): String = guarded { root ->
        val want = norm(target)
        var best: AccessibilityNodeInfo? = null
        var bestLength = Int.MAX_VALUE
        walk(root) { n ->
            val l = norm(labelOf(n))
            if (n.isVisibleToUser && want.isNotEmpty() && l.contains(want) && l.length < bestLength) { best = n; bestLength = l.length }
        }
        val node = best ?: return@guarded "I couldn't find \"$target\" on the screen."
        if (press(node, how)) "" else "That can't be pressed that way."
    }

    fun scrollFar(down: Boolean): String = guarded { root ->
        numbers.hide()
        val node = findLargestScrollable(root) ?: return@guarded "I couldn't scroll here."
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        fun step(left: Int) {
            if (left == 0 || Guard.isBlocked(currentPackage())) return
            node.refresh()
            if (node.performAction(action)) main.postDelayed({ step(left - 1) }, 250)
        }
        step(25)
        ""
    }

    fun clearText(): String = guarded { root ->
        val box = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && !it.isPassword }
            ?: return@guarded "Tap the text box first."
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
        if (box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "Cleared." else "I couldn't clear it."
    }

    // ---------- Quick settings switches ----------

    /** Opens quick settings and flips a switch, but only when it can tell that it needs flipping. */
    fun quickTile(names: List<String>, on: Boolean): String {
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        fun look(tries: Int) {
            var tile: AccessibilityNodeInfo? = null
            rootInActiveWindow?.takeIf { it.packageName?.toString().orEmpty().contains("systemui") }?.let { root ->
                walk(root) { n ->
                    if (tile == null && n.isVisibleToUser && names.any { labelOf(n).lowercase(Locale.ROOT).contains(it) }) tile = n
                }
            }
            var t = tile
            if (t == null) {
                if (tries > 0) main.postDelayed({ look(tries - 1) }, 500) else toast("I couldn't find that switch. Tap it yourself.")
                return
            }
            while (t != null && !t.isClickable) t = t.parent
            val state = t?.let { isOn(it) }
            when {
                t == null || state == null -> toast("Tap ${names[0]} here. I can't tell if it's on.")
                state == on -> { toast("${names[0]} is already ${if (on) "on" else "off"}."); closeShade() }
                else -> { t.performAction(AccessibilityNodeInfo.ACTION_CLICK); closeShade() }
            }
        }
        main.postDelayed({ look(3) }, 900)
        return ""
    }

    private fun isOn(n: AccessibilityNodeInfo): Boolean? {
        val words = StringBuilder(labelOf(n))
        if (android.os.Build.VERSION.SDK_INT >= 30) words.append(' ').append(n.stateDescription ?: "")
        val w = norm(words.toString()).split(" ")
        return when {
            "off" in w || "disabled" in w -> false
            "on" in w || "enabled" in w || "connected" in w -> true
            n.isCheckable -> n.isChecked
            else -> null
        }
    }

    private fun closeShade() = main.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 900)
    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    // ---------- Typing ----------

    fun type(text: String): String = guarded { root ->
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        var found: AccessibilityNodeInfo? = if (focused != null && focused.isEditable) focused else null
        if (found == null) {
            walk(root) { n -> if (found == null && n.isEditable && n.isVisibleToUser) found = n }
        }
        val target = found ?: return@guarded "I don't see a text box to type in. Tap one first."
        if (target.isPassword) return@guarded "I don't type into password boxes. Please enter that yourself."
        if (!target.isFocused) target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "Typed it." else "I couldn't type there."
    }

    // ---------- Reading ----------

    fun readScreen(): String = guarded { root ->
        val seen = LinkedHashSet<String>()
        walk(root) { n ->
            if (!n.isVisibleToUser || n.isPassword) return@walk
            val t = labelOf(n).trim()
            if (t.length >= 2) seen += t
        }
        if (seen.isEmpty()) return@guarded "I don't see any text on this screen."
        val sb = StringBuilder()
        for (t in seen) {
            if (sb.length + t.length > 700) break
            if (sb.isNotEmpty()) sb.append(". ")
            sb.append(t)
        }
        sb.toString()
    }

    // ---------- Screenshot for Vision ----------

    /** Takes a screenshot (Android 11+). Calls back with null if it can't, or if a payment app is open. */
    fun captureScreen(onDone: (android.graphics.Bitmap?) -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 30 || Guard.isBlocked(currentPackage())) { onDone(null); return }
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val hb = result.hardwareBuffer
                    val bmp = android.graphics.Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                        ?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    hb.close()
                    onDone(bmp)
                }
                override fun onFailure(errorCode: Int) { onDone(null) }
            })
        } catch (e: Exception) {
            onDone(null)
        }
    }

    // ---------- Helpers ----------

    private fun labelOf(n: AccessibilityNodeInfo): String {
        val t = n.text?.toString().orEmpty()
        if (t.isNotBlank()) return t
        return n.contentDescription?.toString().orEmpty()
    }

    private fun norm(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun walk(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        while (queue.isNotEmpty() && count < 3000) {
            val n = queue.removeFirst()
            count++
            visit(n)
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
    }
}
