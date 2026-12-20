package inc.`fun`.joyride.skydive

import kotlin.math.*

/** Clip centerlines against the swept eraser, including both round end caps.
 * All distances are physical pixels. Preserve exact vertices outside the cut. */
internal object StrokeCut {
    private data class Span(val from: Double, val to: Double)

    fun split(path: FloatArray, eraser: FloatArray, radius: Float): List<FloatArray>? {
        if (path.size == 2) return emptyList() // caller already confirmed contact
        val parts = mutableListOf<FloatArray>()
        val line = mutableListOf<Float>()
        fun flush() {
            if (line.size >= 4) parts.add(line.toFloatArray())
            line.clear()
        }
        val cuts = mutableListOf<Span>()
        val r = radius.toDouble()
        for (i in 0 until path.size - 2 step 2) {
            val x = path[i].toDouble()
            val y = path[i+1].toDouble()
            val dx = path[i+2] - x
            val dy = path[i+3] - y
            val len2 = dx*dx + dy*dy
            if (len2 == 0.0) continue
            cuts.clear()
            fun cut(a: Double, b: Double) {
                val lo = max(0.0, a)
                val hi = min(1.0, b)
                if (lo < hi) cuts.add(Span(lo, hi))
            }
            fun disk(u: Double, v: Double) {
                val cross = dx*v - dy*u
                val disc = r*r*len2 - cross*cross
                if (disc <= 0.0) return
                val mid = -(u*dx + v*dy) / len2
                val half = sqrt(disc) / len2
                cut(mid-half, mid+half)
            }
            for (j in eraser.indices step 2) {
                val u = x - eraser[j]
                val v = y - eraser[j+1]
                disk(u,v)
                if (j+2 == eraser.size) break
                val ex = eraser[j+2].toDouble() - eraser[j]
                val ey = eraser[j+3].toDouble() - eraser[j+1]
                val size2 = ex*ex + ey*ey
                if (size2 == 0.0) continue
                // Clip [0,1] to the rectangle along the eraser segment.
                var lo = 0.0
                var hi = 1.0
                fun slab(origin: Double, slope: Double, low: Double, high: Double): Boolean {
                    if (slope == 0.0) return origin in low..high
                    val a = (low-origin)/slope
                    val b = (high-origin)/slope
                    lo = max(lo, min(a,b))
                    hi = min(hi, max(a,b))
                    return lo < hi
                }
                val side = r * sqrt(size2)
                if (slab(u*ex + v*ey, dx*ex + dy*ey, 0.0, size2) &&
                    slab(u*ey - v*ex, dx*ey - dy*ex, -side, side)) cut(lo,hi)
            }
            fun emit(t: Double) {
                val px = (x + dx*t).toFloat()
                val py = (y + dy*t).toFloat()
                if (line.isEmpty() || line[line.size-2] != px || line.last() != py) {
                    line.add(px)
                    line.add(py)
                }
            }
            var cursor = 0.0
            for (span in cuts.sortedBy { it.from }) {
                if (span.from > cursor) { emit(cursor); emit(span.from) }
                flush()
                if (parts.size > 64) return null
                cursor = max(cursor, span.to)
            }
            if (cursor < 1.0) { emit(cursor); emit(1.0) }
        }
        flush()
        return parts
    }
}
