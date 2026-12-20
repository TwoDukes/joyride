package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class SessionAndInkTest {
    @Test fun savedChoicesRoundTripIncludingInfinite() {
        for (choice in listOf(10, 20, 30, 60, SessionLimit.INFINITE)) {
            val saved = SessionLimit.savedMinutes(choice)
            assertEquals(choice, saved)
            assertEquals(choice, SessionLimit.options[SessionLimit.options.indexOf(saved)])
            assertEquals(if (choice == -1) null else choice * 60_000L, SessionLimit.durationMs(saved, 600_000L))
        }
    }

    @Test fun absentOrUnsupportedSettingsUseTenMinutes() {
        assertEquals(10, SessionLimit.DEFAULT_MINUTES)
        for (value in listOf(Int.MIN_VALUE, -2, 0, 5, 90, Int.MAX_VALUE)) {
            assertEquals(10, SessionLimit.savedMinutes(value))
        }
    }

    @Test fun onlyExplicitInfiniteOmitsLocalTimer() {
        val normal = 600_000L
        assertNull(SessionLimit.durationMs(SessionLimit.INFINITE, normal))
        for (bad in listOf(0, -2, 1, 99, Int.MAX_VALUE)) {
            assertEquals(normal, SessionLimit.durationMs(bad, normal))
        }
        for (minutes in listOf(10,20,30,60)) {
            assertEquals(minutes*60_000L, SessionLimit.durationMs(minutes, normal))
        }
    }

    @Test fun requireInteractiveUnlockedAndDisplayOnForEveryMode() {
        for (bits in 0..7) {
            assertEquals(bits == 5, SessionLimit.screenStop(
                bits and 1 != 0, bits and 2 != 0, bits and 4 != 0) == null)
        }
    }

    private val scene = InkScene<String>(true)
    private val page = InkBox(0f,0f,300f,300f)
    private val pen = floatArrayOf(10f,50f,110f,50f)
    private val vertical = floatArrayOf(60f,0f,60f,100f)
    private fun stroke() = scene.stroke(pen, 2f, "red", 123L) { "red" }

    @Test fun crossingSplitsAndGapIsNotSelectable() {
        stroke()
        assertEquals("erased 1", scene.edit("erase",vertical,3f,page))
        assertEquals(2, scene.marks.size)
        assertArrayEquals(floatArrayOf(10f,50f,55f,50f),scene.marks.first().path,0.001f)
        assertArrayEquals(floatArrayOf(65f,50f,110f,50f),scene.marks.last().path,0.001f)
        assertEquals("selected 0",scene.edit("select",floatArrayOf(60f,50f),1f,page))
        assertTrue(scene.marks.all { it.draw == "red" && it.expires == 123L })
        scene.expire(123)
        assertTrue(scene.marks.isEmpty())
    }

    @Test fun movedStrokeAndCaptionRemainInCorrectSpace() {
        stroke()
        scene.cycle()
        scene.move(10f,10f,page)
        scene.caption(InkBox(57f,35f,90f,65f),"caption",100L)
        assertEquals("erased 2",scene.edit("erase",vertical,3f,page))
        assertEquals(2, scene.marks.size)
        assertEquals(20f,scene.marks.first().box.l+2f,0.001f)
        assertEquals(55f,scene.marks.first().box.r-2f,0.001f)
        assertEquals(60f,scene.marks.last().box.t+2f,0.001f)
    }

    @Test fun tapStillErasesWholeMark() {
        stroke()
        assertEquals("erased 1",scene.edit("erase",floatArrayOf(60f,50f),3f,page))
        assertTrue(scene.marks.isEmpty())
    }

    @Test fun collinearAndRepeatedEraserPointsUseRoundCaps() {
        stroke()
        scene.edit("erase",floatArrayOf(30f,50f,30f,50f,60f,50f),3f,page)
        assertEquals(2,scene.marks.size)
        assertEquals(25f,scene.marks.first().path!![2],0.001f)
        assertEquals(65f,scene.marks.last().path!![0],0.001f)
    }

    @Test fun crossingMultipleTimesDoesNotJoinGaps() {
        stroke()
        scene.edit("erase",floatArrayOf(30f,5f,30f,80f,80f,80f,80f,5f),3f,page)
        assertEquals(3,scene.marks.size)
        assertArrayEquals(floatArrayOf(35f,50f,75f,50f),scene.marks[1].path,0.001f)
    }

    @Test fun noCollateralDamageWhenOutOfRoom() {
        stroke()
        repeat(63) { scene.caption(InkBox(160f,60f,190f,80f),"note",100L) }
        val original = scene.marks.toList()
        assertEquals("path too complex",scene.edit("erase",vertical,3f,page))
        assertEquals(original,scene.marks)
    }
}
