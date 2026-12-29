package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class AnnotationLifetimeTest {
    private val s = InkScene<String>()
    private val page = InkBox(0f,0f,736f,540f)
    private val forever = InkDeadline.after(0,0)
    private val label = InkBox(310f,200f,420f,245f)
    private val square = floatArrayOf(500f,200f,600f,200f,600f,300f,500f,300f,500f,200f)
    private val circle = FloatArray(66) {
        val angle=(it/2)*Math.PI/16
        if(it%2==0) 150f+50*kotlin.math.cos(angle).toFloat() else 250f+50*kotlin.math.sin(angle).toFloat()
    }
    private fun example() {
        s.stroke(circle,2f,"red",forever)
        s.stroke(square,2f,"blue",forever)
        s.caption(label,"Hello",5000)
    }
    private fun edit(op:String,vararg p:Float) = s.edit(op,p,4f,page)

    @Test fun eraseOnlyCircleMoveSquareAndEraseHello() {
        example()
        assertEquals("erased 1",edit("erase",70f,250f,230f,250f))
        assertEquals(listOf("blue","Hello"),s.marks.map { it.draw })
        assertEquals("selected 1",edit("select",550f,250f))
        assertEquals("moved 1",edit("move",550f,250f,550f,110f))
        assertEquals(58f,s.marks.first().box.t,0f)
        assertEquals("erased 1",edit("erase",350f,225f))
        assertEquals("blue",s.marks.single().draw)
        assertEquals("erased 0",edit("erase",550f,250f))
        assertEquals("erased 1",edit("erase",550f,110f))
        assertTrue(s.selected.isEmpty())
    }

    @Test fun drawingAndLaterCaptionDoNotExtendFirstCaption() {
        example()
        s.caption(label,"Second",InkDeadline.after(3000,5000))
        s.expire(4999)
        assertEquals(4,s.marks.size)
        s.expire(5000)
        assertEquals(listOf("red","blue","Second"),s.marks.map { it.draw })
        assertEquals(8000L,s.nextExpiry())
        s.expire(100000)
        assertEquals(listOf("red","blue"),s.marks.map { it.draw })
        assertEquals(Long.MAX_VALUE,s.nextExpiry())
    }

    @Test fun selectedCaptionIsProtectedUntilDismissed() {
        example()
        assertEquals("selected 1",edit("select",320f,225f))
        assertEquals(forever,s.nextExpiry())
        s.expire(7000)
        assertEquals(3,s.marks.size)
        s.marks.last().expires=InkDeadline.after(7000,5000)
        edit("deselect")
        s.expire(11999)
        assertEquals(3,s.marks.size)
        s.expire(12000)
        assertEquals(2,s.marks.size)
    }

    @Test fun geometryHandlesSparseCrossingsAndMisses() {
        s.stroke(floatArrayOf(50f,50f,150f,150f),1f,"line",forever)
        assertEquals("erased 0",edit("erase",50f,120f))
        assertEquals("erased 1",edit("erase",50f,150f,150f,50f))
        s.caption(label,"Hello",forever)
        assertEquals("erased 1",edit("erase",290f,210f,460f,210f))
    }

    @Test fun chooseTopmostMarkAndCycle() {
        s.caption(label,"below",forever)
        s.caption(label,"above",forever)
        edit("select",350f,220f)
        assertEquals(s.marks.last().id,s.selected.single())
        s.cycle()
        assertEquals(s.marks.first().id,s.selected.single())
        edit("delete")
        assertEquals("above",s.marks.single().draw)
    }

    @Test fun lassoAndBoxMovementStayOnScreen() {
        example()
        assertEquals("selected 1",edit("lasso",250f,150f,470f,150f,470f,300f,250f,300f))
        assertEquals("selected 2",edit("box",90f,100f,480f,325f))
        assertTrue(s.move(-500f,0f,page))
        assertEquals(0f,s.marks.first().box.l,0.001f)
        assertEquals("removed 2",edit("delete"))
        assertEquals("blue",s.marks.single().draw)
    }

    @Test fun timedDrawingsAndPersistentTextCanBeCombined() {
        s.stroke(square,2f,"blue",3000)
        s.caption(label,"Hello",forever)
        s.expire(3000)
        assertEquals("Hello",s.marks.single().draw)
        s.cycle()
        s.clear()
        assertTrue(s.selected.isEmpty())
        assertTrue(s.marks.isEmpty())
        assertEquals("move miss",edit("move",10f,20f,10f,30f))
    }

    @Test fun defaultProtectsDrawingsAndSeparatesCaptionOverflow() {
        assertEquals(1024,s.maxStrokes)
        repeat(1024) { assertEquals(InkAdd.ADDED,s.stroke(square,1f,"s$it",forever)) }
        repeat(64) { s.caption(label,"c$it",forever) }
        assertEquals(InkAdd.REPLACED,s.caption(label,"next",forever))
        assertEquals("c1",s.marks.first { it.caption }.draw)
        s.cycle()
        val selected=s.selected.single()
        assertEquals(InkAdd.FULL,s.stroke(square,1f,"extra",forever))
        assertEquals(1088,s.marks.size)
        assertEquals("s0",s.marks.first().draw)
        assertEquals(selected,s.selected.single())
        assertEquals(1,s.removeSelected())
        assertEquals(InkAdd.ADDED,s.stroke(square,1f,"extra",forever))
        assertEquals(1088,s.marks.size)
    }

    @Test fun allChoicesWorkAndReplacementOnlyEvictsOldestStroke() {
        assertEquals(1024,DrawingLimit.normalize(-1))
        assertEquals(1024,DrawingLimit.normalize(1000000))
        assertEquals(4096,DrawingLimit.choices.max())
        for (limit in DrawingLimit.choices) {
            val ink=InkScene<String>(strokeLimit=limit,protect=false)
            ink.caption(label,"c",forever)
            repeat(limit) { ink.stroke(square,1f,"s$it",forever) }
            assertEquals(limit+1,ink.marks.size)
            assertEquals(InkAdd.REPLACED,ink.stroke(square,1f,"extra",forever))
            assertEquals("c",ink.marks.first().draw)
            assertEquals("s1",ink.marks[1].draw)
            assertEquals("extra",ink.marks.last().draw)
            assertEquals(limit+1,ink.marks.size)
        }
    }

    @Test fun denseDrawingRefusesWithoutLosingOtherMarks() {
        val line=FloatArray(8192) { it.toFloat() }
        repeat(256) { assertEquals(InkAdd.ADDED,s.stroke(line,1f,"dense",100)) }
        assertEquals(InkAdd.TOO_DENSE,s.stroke(square,1f,"extra",forever))
        assertEquals(InkAdd.ADDED,s.caption(label,"c",forever))
        assertEquals(257,s.marks.size)
        s.expire(100)
        assertEquals(InkAdd.ADDED,s.stroke(square,1f,"extra",forever))
        assertEquals(2,s.marks.size)
    }

    @Test fun retentionBoundAndLargeEditAreAtomic() {
        val s=InkScene<String>(strokeLimit=64,protect=false)
        repeat(70) { s.stroke(FloatArray(2000){ it.toFloat()%20 },1f,"stroke",forever) }
        assertEquals(64,s.marks.size)
        assertEquals("path too complex",s.edit("erase",FloatArray(2000){it.toFloat()%20},2f,page))
        assertEquals(64,s.marks.size)
    }
}
