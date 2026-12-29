package inc.`fun`.joyride.skydive

import kotlin.math.*

/** Geometry in physical display pixels. Coordinates stay local to each original mark. */
internal data class InkBox(val l: Float, val t: Float, val r: Float, val b: Float) {
    fun shifted(x: Float, y: Float) = InkBox(l+x, t+y, r+x, b+y)
    fun outset(p: Float) = InkBox(l-p,t-p,r+p,b+p)
    fun contains(x: Float, y: Float) = x in l..r && y in t..b
    fun overlaps(o: InkBox) = l <= o.r && r >= o.l && t <= o.b && b >= o.t
    companion object {
        fun of(p: FloatArray): InkBox {
            var l=p[0]; var r=l; var t=p[1]; var b=t
            for (i in 2 until p.size step 2) {
                l=min(l,p[i]); r=max(r,p[i]); t=min(t,p[i+1]); b=max(b,p[i+1])
            }
            return InkBox(l,t,r,b)
        }
    }
}

private fun near(x: Float,y: Float, ax: Float,ay: Float,bx: Float,by: Float,r: Float): Boolean {
    val dx=bx-ax; val dy=by-ay
    val len=dx*dx+dy*dy
    val s=if (len==0f) 0f else (((x-ax)*dx+(y-ay)*dy)/len).coerceIn(0f,1f)
    val u=x-ax-s*dx; val v=y-ay-s*dy
    return u*u+v*v <= r*r
}

// Includes isolated dots, overlapping collinear segments and crossings between samples.
private fun touches(ax:Float,ay:Float,bx:Float,by:Float,cx:Float,cy:Float,dx:Float,dy:Float,r:Float):Boolean {
    if (min(ax,bx)>max(cx,dx)+r || max(ax,bx)<min(cx,dx)-r ||
        min(ay,by)>max(cy,dy)+r || max(ay,by)<min(cy,dy)-r) return false
    val a=(bx-ax)*(cy-ay)-(by-ay)*(cx-ax)
    val b=(bx-ax)*(dy-ay)-(by-ay)*(dx-ax)
    val c=(dx-cx)*(ay-cy)-(dy-cy)*(ax-cx)
    val d=(dx-cx)*(by-cy)-(dy-cy)*(bx-cx)
    return (a*b<0 && c*d<0) || near(ax,ay,cx,cy,dx,dy,r) || near(bx,by,cx,cy,dx,dy,r) ||
        near(cx,cy,ax,ay,bx,by,r) || near(dx,dy,ax,ay,bx,by,r)
}

private fun inside(p: FloatArray, x: Float, y: Float): Boolean {
    var result=false
    var j=p.size-2
    for (i in p.indices step 2) {
        if ((p[i+1]>y)!=(p[j+1]>y) &&
            x < (p[j]-p[i])*(y-p[i+1])/(p[j+1]-p[i+1])+p[i]) result=!result
        j=i
    }
    return result
}

internal object DrawingLimit {
    const val KEY = "drawing_limit"
    const val KEEP = "protect_drawings"
    const val DEFAULT = 1024
    const val PROTECT = true
    const val CAPTIONS = 64
    const val POINTS = 1_048_576
    val choices = listOf(64, 128, 256, 512, DEFAULT, 2048, 4096)
    fun normalize(value: Int) = if (value in choices) value else DEFAULT
}

internal enum class InkAdd { ADDED, REPLACED, FULL, TOO_DENSE }

internal class InkScene<T>(private val partialErase: Boolean = false,
                           strokeLimit: Int = DrawingLimit.DEFAULT,
                           private val protect: Boolean = DrawingLimit.PROTECT) {
    val maxStrokes = DrawingLimit.normalize(strokeLimit)
    class Mark<T>(val id: Long, val path: FloatArray?, val radius: Float,
                  private val original: InkBox, val draw: T, var expires: Long, val redraw: ((FloatArray) -> T)? = null) {
        var x=0f
        var y=0f
        val box get()=original.shifted(x,y)
        val caption get()=path==null
        private val outline = path ?: with(original) { floatArrayOf(l,t,r,t,r,b,l,b,l,t) }
        fun contact(p: FloatArray, tolerance: Float): Boolean {
            val bounds=box.outset(tolerance)
            if (!bounds.overlaps(InkBox.of(p))) return false
            if (caption && bounds.contains(p[0],p[1])) return true
            for(i in 0 until maxOf(2,p.size-2) step 2) {
                val k=minOf(i+2,p.size-2)
                for(j in 0 until maxOf(2,outline.size-2) step 2) {
                    val m=minOf(j+2,outline.size-2)
                    if(touches(p[i],p[i+1],p[k],p[k+1],outline[j]+x,outline[j+1]+y,
                        outline[m]+x,outline[m+1]+y,radius+tolerance)) return true
                }
            }
            return false
        }
        fun pick(px:Float, py:Float, tolerance:Float):Boolean {
            if (!box.outset(tolerance).contains(px,py)) return false
            if (caption || contact(floatArrayOf(px,py),tolerance)) return true
            val line=path ?: return false
            return line.size>=6 && hypot(line[0]-line[line.size-2],line[1]-line.last()) <=
                max(tolerance*2, max(box.r-box.l,box.b-box.t)*.2f) && inside(line,px-x,py-y)
        }
    }
    val marks=mutableListOf<Mark<T>>()
    val selected=linkedSetOf<Long>()
    private var serial=0L
    fun clear() { marks.clear(); selected.clear() }
    // One z-order for selection and rendering, separate retention budgets.
    private fun add(mark: Mark<T>): InkAdd {
        val limit = if (mark.caption) DrawingLimit.CAPTIONS else maxStrokes
        var oldest = -1
        var count = 0
        var points = (mark.path?.size ?: 0) / 2
        for (i in marks.indices) {
            val old = marks[i]
            if (old.caption != mark.caption) continue
            if (oldest < 0) oldest = i
            count++
            points += (old.path?.size ?: 0) / 2
        }
        if (count >= limit) {
            if (!mark.caption && protect) return InkAdd.FULL
            points -= (marks[oldest].path?.size ?: 0) / 2
        }
        if (points > DrawingLimit.POINTS) return InkAdd.TOO_DENSE
        if (count >= limit) marks.removeAt(oldest)
        selected.clear()
        marks.add(mark)
        return if (count >= limit) InkAdd.REPLACED else InkAdd.ADDED
    }
    fun stroke(p:FloatArray, radius:Float, draw:T, expires:Long, redraw: ((FloatArray) -> T)? = null) =
        add(Mark(++serial,p,radius,InkBox.of(p).outset(radius),draw,expires,redraw))
    fun caption(bounds:InkBox,draw:T,expires:Long) = add(Mark(++serial,null,0f,bounds,draw,expires))
    fun expire(now:Long) {
        marks.removeAll { it.expires <= now && it.id !in selected }
    }
    fun nextExpiry(): Long {
        var next = Long.MAX_VALUE
        for (mark in marks) if (mark.expires < next && mark.id !in selected) next = mark.expires
        return next
    }
    fun cycle() {
        val i=marks.indexOfFirst { it.id in selected }
        selected.clear()
        if (marks.isNotEmpty()) selected.add(marks[(i+1)%marks.size].id)
    }
    fun removeSelected():Int {
        val before=marks.size
        marks.removeAll { it.id in selected }
        selected.clear()
        return before-marks.size
    }
    fun move(dx:Float,dy:Float,area:InkBox):Boolean {
        val group=marks.filter { it.id in selected }
        if(group.isEmpty()) return false
        val left=group.minOf { it.box.l }; val right=group.maxOf { it.box.r }
        val top=group.minOf { it.box.t }; val bottom=group.maxOf { it.box.b }
        val mx=dx.coerceIn(min(0f,area.l-left),max(0f,area.r-right))
        val my=dy.coerceIn(min(0f,area.t-top),max(0f,area.b-bottom))
        for(mark in group) { mark.x+=mx; mark.y+=my }
        return mx!=0f || my!=0f
    }
    // Build all replacements first. Never evict unrelated marks to make room for fragments.
    private fun trim(hits: List<Mark<T>>, p: FloatArray, tolerance: Float): String {
        val replacements = mutableMapOf<Long, List<Mark<T>>>()
        var capacity = maxStrokes - marks.count { !it.caption } + hits.count { !it.caption }
        var points = DrawingLimit.POINTS - marks.sumOf { (it.path?.size ?: 0) / 2 } +
            hits.sumOf { (it.path?.size ?: 0) / 2 }
        for (mark in hits) {
            val line = mark.path
            val redraw = mark.redraw
            if (line == null) { replacements[mark.id] = emptyList(); continue }
            if (redraw == null) return "path too complex"
            val local = FloatArray(p.size) { p[it] - if (it%2==0) mark.x else mark.y }
            val pieces = StrokeCut.split(line, local, mark.radius + tolerance) ?: return "path too complex"
            capacity -= pieces.size
            if (capacity < 0) return "split exceeds drawing limit"
            points -= pieces.sumOf { it.size / 2 }
            if (points < 0) return "split exceeds point limit"
            replacements[mark.id] = pieces.map { part ->
                Mark(++serial, part, mark.radius, InkBox.of(part).outset(mark.radius), redraw(part),
                    mark.expires, redraw).also { it.x = mark.x; it.y = mark.y }
            }
        }
        val next = marks.flatMap { replacements[it.id] ?: listOf(it) }
        marks.clear()
        marks.addAll(next)
        selected.removeAll(replacements.keys)
        return "erased " + hits.size
    }

    fun edit(op:String, p:FloatArray, tolerance:Float, area:InkBox):String {
        if (op=="delete") return "removed " + removeSelected()
        if (op=="deselect") { selected.clear(); return "deselected" }
        require(p.size in 2..8192 && p.size%2==0 && p.all { it.isFinite() })
        val x=p[0]; val y=p[1]
        val dx=p[p.size-2]-x; val dy=p.last()-y
        val bounds=InkBox.of(p)
        val dot=bounds.r-bounds.l<1 && bounds.b-bounds.t<1
        if(op=="move" || (op=="select" && !dot && marks.any {
                it.id in selected && it.box.outset(tolerance).contains(x,y) })) {
            if(selected.isEmpty()) marks.lastOrNull { it.pick(x,y,tolerance) }?.let { selected.add(it.id) }
            if (selected.isEmpty()) return "move miss"
            return if(move(dx,dy,area)) "moved " + selected.size else "move unchanged"
        }
        if(op=="erase") {
            // Bound geometry work before modifying anything. A tap targets the topmost mark.
            val hits=if(dot) listOfNotNull(marks.lastOrNull { it.pick(x,y,tolerance) }) else {
                val candidates=marks.filter { it.box.outset(tolerance).overlaps(bounds) }
                val cost=candidates.sumOf { (it.path?.size ?: 10).toLong() / 2 } * (p.size/2)
                if(cost > (if (partialErase) 150000L else 1500000L)) return "path too complex"
                candidates.filter { it.contact(p,tolerance) }
            }
            if (partialErase && !dot && hits.isNotEmpty()) return trim(hits,p,tolerance)
            marks.removeAll(hits.toSet())
            hits.forEach { selected.remove(it.id) }
            return "erased " + hits.size
        }
        require(op in setOf("select","box","lasso"))
        selected.clear()
        if(dot) marks.lastOrNull { it.pick(x,y,tolerance) }?.let { selected.add(it.id) }
        else for(mark in marks) {
            val b=mark.box
            val cx=(b.l+b.r)/2; val cy=(b.t+b.b)/2
            val hit=if(op=="lasso" || (op=="select" && p.size>=6 && hypot(dx,dy)<tolerance*2))
                inside(p,cx,cy) else bounds.contains(cx,cy)
            if(hit) selected.add(mark.id)
        }
        return "selected " + selected.size
    }
}
