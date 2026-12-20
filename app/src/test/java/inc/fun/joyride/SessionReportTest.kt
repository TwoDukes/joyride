package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class SessionReportTest {
    private val initial = SessionReport(1000L, "No local timer")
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
