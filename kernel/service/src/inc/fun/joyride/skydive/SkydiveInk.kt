package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Committed artwork is local to one focused window. No bitmap of the underlying app is kept. */
internal class SkydiveInk(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val safeTop = 44 * d
    private val prefs = context.getSharedPreferences("controls", Context.MODE_PRIVATE)
    private val scene = InkScene<(Canvas) -> Unit>(
        prefs.getBoolean("partial_erase", false),
        prefs.getInt(DrawingLimit.KEY, DrawingLimit.DEFAULT),
        prefs.getBoolean(DrawingLimit.KEEP, DrawingLimit.PROTECT)
    )
    private var warnedAt = -10000L
    private fun warnFull(message: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - warnedAt < 10000L) return
        warnedAt = now
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
    private val textMs = prefs.getInt("caption_seconds", 5) * 1000L
    private val penMs = prefs.getInt("stroke_seconds", 0) * 1000L
    private val area get() = InkBox(0f,safeTop,width.toFloat(),height.toFloat())
    val hasMarks get() = scene.marks.isNotEmpty()
    val selecting get() = scene.selected.isNotEmpty()
    var onChange: () -> Unit = {}
    var report: (String) -> Unit = {}
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2*d
        color = 0xff16c5ff.toInt()
        pathEffect = DashPathEffect(floatArrayOf(7*d,4*d),0f)
    }
    private fun deadline(text:Boolean) = InkDeadline.after(android.os.SystemClock.uptimeMillis(),
        if (text) textMs else penMs)
    private val expiry = Runnable {
        scene.expire(android.os.SystemClock.uptimeMillis())
        refresh()
    }
    private fun refresh() {
        removeCallbacks(expiry)
        val at = scene.nextExpiry()
        if(at != Long.MAX_VALUE) postDelayed(expiry, maxOf(1L, at-android.os.SystemClock.uptimeMillis()))
        invalidate()
        onChange()
    }
    private fun renewSelection() {
        if (!selecting) return
        scene.marks.filter { it.id in scene.selected }.forEach { it.expires = deadline(it.caption) }
    }
    fun clear() {
        removeCallbacks(expiry)
        scene.clear()
        invalidate()
        onChange()
    }
    fun nextMark() { renewSelection(); scene.cycle(); refresh() }
    fun doneEditing() { renewSelection(); scene.selected.clear(); refresh() }
    fun deleteSelection() { report("local removed " + scene.removeSelected()); refresh() }
    fun selectedAt(x: Float, y: Float) =
        scene.marks.any { it.id in scene.selected && it.box.outset(6*d).contains(x,y) }

    fun nudge(dx:Float,dy:Float) {
        if(scene.move(dx,dy,area)) invalidate()
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(expiry)
        super.onDetachedFromWindow()
    }

    fun add(params: JSONObject, pictureWidth: Int, pictureHeight: Int): Boolean {
        if (width <= 0 || height <= safeTop || pictureWidth <= 0 || pictureHeight <= 0) return false
        val points = params.getJSONArray("xy")
        val op = params.optString("inkOp")
        val noPath = op == "delete" || op == "deselect"
        if (points.length() > 8192 || points.length() % 2 != 0 ||
            (points.length() == 0) != noPath) return false
        val pixels = FloatArray(points.length()) { index ->
            val horizontal = index % 2 == 0
            val bound = if (horizontal) pictureWidth else pictureHeight
            val position = points.getInt(index)
            if (position !in 0 until bound) return false
            position.toFloat() / bound * (if (horizontal) width else height)
        }
        val size = params.getDouble("size").toFloat()
        if (!size.isFinite() || size <= 0f) return false
        val thickness = size.coerceIn(1f, 64f) * width / pictureWidth
        if (op.isNotEmpty()) {
            if (op !in setOf("erase","select","move","box","lasso","delete","deselect")) return false
            renewSelection()
            val result = scene.edit(op,pixels,maxOf(5*d,thickness/2),area)
            report("ink " + result)
            refresh()
            if (result == "split exceeds drawing limit" || result == "split exceeds point limit") {
                warnFull("No room to split this stroke. Erase a whole stroke first.")
                return false
            }
            return result !in setOf("path too complex","move miss","erased 0","removed 0","selected 0")
        }
        val text = params.optString("text")
        val name = params.optString("color", if (text.isEmpty()) "blue" else "white")
        val color = when (name.lowercase()) {
            "blue" -> 0xff347aff.toInt()
            "red" -> 0xffff4451.toInt()
            "green" -> 0xff14bd79.toInt()
            else -> try {
                Color.parseColor(name) or Color.BLACK
            } catch (_: IllegalArgumentException) {
                report("ink unknown color, using blue")
                0xff347aff.toInt()
            }
        }
        if (text.isEmpty()) {
            if ((1 until pixels.size step 2).all { pixels[it] + thickness/2 <= safeTop }) return false
            renewSelection()
            val added = scene.stroke(pixels, thickness/2, pen(pixels, color, thickness), deadline(false)) { piece ->
                pen(piece, color, thickness)
            }
            when (added) {
                InkAdd.FULL -> {
                    report("ink drawing limit ${scene.maxStrokes} · kept existing strokes")
                    warnFull("Drawing limit reached. Erase a stroke to make room.")
                    return false
                }
                InkAdd.TOO_DENSE -> {
                    report("ink point limit reached")
                    warnFull("Drawing too detailed. Erase some strokes to make room.")
                    return false
                }
                InkAdd.REPLACED -> report("ink drawing limit ${scene.maxStrokes} · replaced oldest stroke")
                InkAdd.ADDED -> Unit
            }
        } else {
            if (pixels.size != 2 || text.isBlank() || text.length > 8192) return false
            renewSelection()
            caption(text, pixels[0], pixels[1], color, thickness)
        }
        refresh()
        return true
    }

    private fun pen(xy: FloatArray, tint: Int, thickness: Float): (Canvas) -> Unit {
        val path = Path().apply {
            moveTo(xy[0], xy[1])
            for (i in 2 until xy.size step 2) lineTo(xy[i], xy[i+1])
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
            color = tint
            strokeWidth = thickness
        }
        val rim = Paint(paint).apply {
            color = if (Color.luminance(tint) > .55f) 0x99000000.toInt() else 0xcaffffff.toInt()
            strokeWidth += 1.5f * d
        }
        return { canvas ->
            if (xy.size == 2) {
                canvas.drawPoint(xy[0], xy[1], rim)
                canvas.drawPoint(xy[0], xy[1], paint)
            } else {
                canvas.drawPath(path, rim)
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun caption(text: String, x: Float, y: Float, tint: Int, size: Float) {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size.coerceIn(15*d, 32*d)
            typeface = SkydiveBubble.typeface
            color = tint
        }
        val bubble = SkydiveBubble(d, paint)
        // Keep explicitly requested dark lettering legible.
        if (Color.luminance(tint) < .18f) bubble.paint.color = 0xf5ffffff.toInt()
        val margin = (8*d).roundToInt()
        val maxWidth = (width - 2*(bubble.side + margin)).coerceAtLeast(1)
        val wrap = ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceIn(1, maxWidth)
        val lines = StaticLayout.Builder.obtain(text, 0, text.length, paint, wrap)
            .setIncludePad(false).setLineSpacing(bubble.lineGap.toFloat(), 1f)
            .setMaxLines(8).setEllipsize(TextUtils.TruncateAt.END).build()
        val w = wrap + 2*bubble.side
        val h = lines.height + bubble.top + bubble.bottom
        val left = (x.roundToInt() - bubble.side).coerceAtMost(width - w - margin).coerceAtLeast(margin)
        val top = (y.roundToInt() - bubble.top).coerceAtMost(height - h - margin).coerceAtLeast(ceil(safeTop).toInt())
        bubble.fit(lines.lineCount, h)
        bubble.setBounds(left, top, left + w, top + h)
        val rect = InkBox(left.toFloat(),top.toFloat(),(left+w).toFloat(),(top+h).toFloat())
        val added = scene.caption(rect, { canvas ->
            bubble.draw(canvas)
            canvas.save()
            canvas.translate((left + bubble.side).toFloat(), (top + bubble.top).toFloat())
            lines.draw(canvas)
            canvas.restore()
        }, deadline(true))
        if (added == InkAdd.REPLACED) report("ink caption limit · replaced oldest caption")
    }

    override fun onDraw(canvas: Canvas) {
        canvas.clipRect(0f, safeTop, width.toFloat(), height.toFloat())
        for (mark in scene.marks) {
            if (!mark.caption && mark.x == 0f && mark.y == 0f) {
                mark.draw(canvas)
                continue
            }
            canvas.save()
            canvas.translate(mark.x,mark.y)
            mark.draw(canvas)
            canvas.restore()
        }
        if (!selecting) return
        for (mark in scene.marks) if (mark.id in scene.selected) {
            val b = mark.box.outset(4*d)
            canvas.drawRoundRect(b.l,b.t,b.r,b.b,5*d,5*d,border)
        }
    }
}
