package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import org.json.JSONObject
import kotlin.math.roundToInt

/** The cursor, ink and messages never intercept user touches. */
internal class SkydiveOverlays(private val ax: SkydiveWindows, announcementMs: Long, keepAwake: Boolean) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val banner = SkydiveAnnouncement(ax, announcementMs)
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
    }
    // Same non-touchable window as the existing pointer. No additional permissions.
    private val history = ax.getSharedPreferences("gesture_diag", android.content.Context.MODE_PRIVATE)
    // Never make the full-screen drawing surface touchable. Only the small
    // control has its own touch region, and only while an annotation is present.
    private fun tool(label:String, action:()->Unit) = TextView(ax).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(9), dp(6), dp(9), dp(6))
        setOnClickListener { action() }
    }
    private val edit = tool("Edit") { ink.nextMark() }
    private val clear = tool("× Clear") { clearAnnotations(); record("cleared by button") }
    private val next = tool("Next") { ink.nextMark() }
    private val remove = tool("Delete") { ink.deleteSelection() }.apply { setTextColor(0xffffa69f.toInt()) }
    private val done = tool("Done") { ink.doneEditing() }
    // The small handle moves only the highlighted ink. No full-screen touch listener.
    private val handle = tool("Move") { }.apply {
        contentDescription = "Drag to move highlighted annotations"
        setTextColor(0xff75dbff.toInt())
        var lastX=0f
        var lastY=0f
        setOnTouchListener { _,e ->
            if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                ink.nudge(e.rawX-lastX,e.rawY-lastY)
            }
            lastX=e.rawX
            lastY=e.rawY
            true
        }
    }
    private val clearButton = LinearLayout(ax).apply {
        orientation = LinearLayout.HORIZONTAL
        background = GradientDrawable().apply {
            setColor(0xf21a2030.toInt())
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), 0x77ffffff)
        }
        listOf(edit,clear,next,handle,remove,done).forEach { addView(it) }
    }
    private val toolbarEnabled = history.getBoolean(AnnotationToolbar.KEY, AnnotationToolbar.DEFAULT)
    private fun refreshTools() {
        val selected = ink.selecting
        if (!selected) cancelInkDrag()
        edit.visibility = if (ink.hasMarks && !selected) View.VISIBLE else View.GONE
        clear.visibility = if (!selected) View.VISIBLE else View.GONE
        for (button in listOf(next,handle,remove,done))
            button.visibility = if (selected) View.VISIBLE else View.GONE
        // Never attach a transparent touch target when controls are hidden.
        showClear(AnnotationToolbar.visible(toolbarEnabled, ink.hasMarks, banner.visibility == View.VISIBLE))
    }
    private fun showClear(visible: Boolean) {
        if (!visible) {
            if (clearButton.parent != null) wm.removeViewImmediate(clearButton)
            return
        }
        if (!layer.isAttachedToWindow || clearButton.parent != null) return
        val insets = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
        val params = layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCH_MODAL).apply {
            gravity = Gravity.TOP or Gravity.END
            x = maxOf(insets.left, insets.right) + dp(10)
            y = insets.top + dp(8)
            title = "Joyride clear annotations"
        }
        try {
            wm.addView(clearButton, params)
        } catch (_: RuntimeException) {
            // A window can disappear during a fold. Keep the expiry timer active.
            record("clear button unavailable")
        }
    }
    private fun clearAnnotations() {
        ink.clear()
        banner.dismiss()
        showClear(false)
    }
    private var dragId = -1L
    private var previousX = 0f
    private var previousY = 0f
    fun cancelInkDrag() { dragId = -1L }

    // While editing, consume keyboard and drag actions here. Never convert an
    // annotation edit into an Android editor call or an injected app gesture.
    fun editInput(method:String, p:JSONObject, w:Int, h:Int): Boolean? {
        if (!ink.selecting) return null
        if (method == "press_key") {
            return when (p.optString("key").lowercase()) {
                "backspace", "delete" -> { ink.deleteSelection(); true }
                "esc", "escape" -> { ink.doneEditing(); true }
                else -> false
            }
        }
        if (method == "type_text" || method == "click") return false
        if (method != "drag") return null
        if (!p.optBoolean("pointer_drag") || w <= 0 || h <= 0) return false
        val id = p.optLong("gesture_id", -1)
        val x = p.optInt("x", -1)
        val y = p.optInt("y", -1)
        if (id <= 0 || x !in 0 until w || y !in 0 until h) return false
        val px = x.toFloat() * ink.width / w
        val py = y.toFloat() * ink.height / h
        when (p.optString("phase")) {
            "down" -> {
                if (dragId != -1L || !ink.selectedAt(px,py)) return false
                dragId = id
            }
            "move", "up" -> {
                if (id != dragId) return false
                ink.nudge(px-previousX,py-previousY)
                if (p.optString("phase") == "up") {
                    cancelInkDrag()
                    record("ink drag completed")
                }
            }
            else -> return false
        }
        previousX = px
        previousY = py
        return true
    }

    private val trace = if ((ax.packageName == "inc.fun.joyride.diagpersonal" ||
        (ax.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) &&
        history.getBoolean("enabled", false)) TextView(ax).apply {
        typeface = Typeface.MONOSPACE
        setTextColor(0xffadffda.toInt())
        setBackgroundColor(0xdf101820.toInt())
        textSize = 10f
        setPadding(dp(6), dp(3), dp(6), dp(3))
        maxLines = 5
        layer.addView(this, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(6), 0, dp(6), dp(64)) })
    } else null
    private val recent = ArrayDeque<String>()
    private val started = android.os.SystemClock.elapsedRealtime()
    private val save = Runnable {
        val old = history.getString("history", "").orEmpty().lines().filter { it.isNotBlank() }
        val rows = (old + pending).takeLast(120)
        history.edit().putString("history", rows.joinToString("\n")).apply()
        pending.clear()
    }
    private val pending = mutableListOf<String>()
    fun record(line: String) {
        val display = trace ?: return
        if (!layer.isAttachedToWindow) return
        val entry = (android.os.SystemClock.elapsedRealtime() - started).toString() + " " + line
        if (pending.isEmpty()) display.postDelayed(save, 750)
        pending.add(entry)
        if (pending.size > 120) pending.removeAt(0)
        recent.addLast(line)
        while (recent.size > 4) recent.removeFirst()
        display.text = recent.joinToString("\n")
    }
    init {
        banner.onDismissed = ::refreshTools
        ink.onChange = ::refreshTools
        ink.report = ::record
        pointer.connecting()
        val wakeFlag = if (keepAwake) FLAG_KEEP_SCREEN_ON else 0
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or wakeFlag))
    }

    // A label inside the existing non-touchable window, independent of the edit toolbar.
    private val speedBadge by lazy {
        TextView(ax).apply {
            textSize = 11f
            setTextColor(0xffffdd9a.toInt())
            setBackgroundColor(0xea17181d.toInt())
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layer.addView(this, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                Gravity.TOP or Gravity.END).apply { setMargins(0, topInset+dp(3), dp(6), 0) })
        }
    }
    fun speed(label: String) { speedBadge.text = label }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also {
        if (it) {
            pointer.dismissGreeting()
            refreshTools()
        }
    }

    private var lastMarkAt = 0L
    private val clearOnScroll = history.getBoolean("clear_on_scroll", false)
    fun onScroll(at: Long) {
        // Never clear selection out from under a pending edit or use a delayed event.
        if (!clearOnScroll || !ink.hasMarks || ink.selecting || at <= lastMarkAt) return
        ink.clear()
        record("ink cleared on scroll")
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            clearAnnotations()
            record("cleared by command")
            return true
        }
        return ink.add(params, width, height).also {
            if (it) {
                pointer.dismissGreeting()
                lastMarkAt = android.os.SystemClock.uptimeMillis()
                if (!params.has("inkOp")) record(if (params.has("text")) "ink caption" else "ink stroke")
            }
        }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        clearAnnotations()
        pointer.targetChanged(available)
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Joyride session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        if (trace != null) {
            trace.removeCallbacks(save)
            if (pending.isNotEmpty()) save.run()
        }
        targetChanged(false)
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
