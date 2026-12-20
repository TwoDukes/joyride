package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class AnnotationToolbarTest {
    @Test fun hiddenToolbarStaysAbsentForInkAndAnnouncements() {
        for (marks in listOf(true, false)) for (banner in listOf(true, false))
            assertFalse(AnnotationToolbar.visible(false, marks, banner))
    }

    @Test fun toolbarIsHiddenByDefaultButCanBeEnabled() {
        assertFalse(AnnotationToolbar.DEFAULT)
        assertFalse(AnnotationToolbar.visible(AnnotationToolbar.DEFAULT, true, true))
        assertFalse(AnnotationToolbar.visible(true, false, false))
        assertTrue(AnnotationToolbar.visible(true, true, false))
        assertTrue(AnnotationToolbar.visible(true, false, true))
        assertTrue(AnnotationToolbar.visible(true, true, true))
    }
}
