package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class SessionReportTest {
    private val initial = SessionReport(1000L, "No local timer")
    @Test fun defaultNoteUsesRealRevisionAndNeverDependsOnEndReason() {
        val request=SessionNote.requested(true,false,false)
        assertTrue(request)
        assertEquals(SessionNote.TEXT,SessionNote.message(request,1))
        assertEquals(SessionNote.TEXT,SessionNote.message(request,25000))
        assertNull(SessionNote.message(request,0))
        assertNull(SessionNote.message(request,null))
        assertTrue(SessionNote.TEXT.contains("Wait for my next instruction"))
        assertFalse(SessionNote.TEXT.contains("My previous request to hang up"))
    }
    @Test fun noteOverrideAppliesToOneRestoredCallOnly() {
        assertFalse(SessionNote.requested(true,false,false,once=false))
        assertTrue(SessionNote.requested(true,false,false))
        assertTrue(SessionNote.requested(true,false,false,automatic=false,once=true))
        assertFalse(SessionNote.requested(true,false,false,automatic=false))
        assertNull(SessionNote.message(false,25000))
    }
    @Test fun exclusionsBeatEvenAnExplicitNote() {
        for(mode in listOf<Boolean?>(null,true,false)) {
            assertFalse(SessionNote.requested(false,false,false,once=mode))
            assertFalse(SessionNote.requested(true,true,false,once=mode))
            assertFalse(SessionNote.requested(true,false,true,once=mode))
        }
    }
    @Test fun noteReceiptSurvivesLongHistoryAndKeepsTextOutOfDiagnostics() {
        val log=ContextLog(false,true)
        log.event(1,"NOTE_SENT")
        assertTrue(log.summary().contains("receipt pending"))
        log.event(2,"NOTE_ACCEPTED")
        repeat(50) { log.event(3L+it,"SAVED",100L+it) }
        assertTrue(log.summary().contains("New call note · input receipt matched"))
        assertFalse(log.summary().contains("receipt pending"))
        assertFalse(log.summary().contains(SessionNote.TEXT))
    }

    @Test fun noFabricatedCauseAfterAbruptTermination() {
        val report = SessionReport.decode(SessionReport.encode(listOf(initial))).single()
        assertNull(report.end)
        assertEquals("End reason unavailable", report.summary)
        assertFalse(report.details().contains("hangup"))
    }

    @Test fun longCallAndExplicitHangup() {
        val report = initial.copy(end="Skydive requested hangup", elapsedMs=3_688_320L, connected=true,
            drops=2, recoveries=1)
        assertEquals("61:28 · Skydive requested hangup", report.summary)
        assertTrue(report.details().contains("computer.hangup"))
        assertTrue(report.details().contains("Recovered 1"))
        assertEquals(report, SessionReport.decode(SessionReport.encode(listOf(report))).single())
    }

    @Test fun serverClosureNeverClaimsHangup() {
        val report = initial.copy(end="Server closed the session", connected=true, elapsedMs=3456)
        assertTrue(report.details().contains("server_closed"))
        assertFalse(report.details().contains("computer.hangup"))
        assertEquals("0:03 · Server closed the session", report.summary)
    }

    @Test fun newestTenAndBrokenStorage() {
        val rows = (17L downTo 1L).map { initial.copy(startedAt=it) }
        assertEquals(rows.take(10), SessionReport.decode(SessionReport.encode(rows)))
        assertTrue(SessionReport.decode("unreadable").isEmpty())
    }

    @Test fun displayGuardsRemainDistinct() {
        assertEquals("Device became inactive",SessionLimit.screenStop(false,false,true))
        assertEquals("Screen locked",SessionLimit.screenStop(true,true,true))
        assertEquals("Display sleeping",SessionLimit.screenStop(true,false,false))
        assertNull(SessionLimit.screenStop(true,false,true))
    }
}
