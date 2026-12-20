package inc.`fun`.joyride.skydive

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelSpeedTest {
    private val candidate = "sd-ultrafast"
    private val platform = SkydiveSignaling.Platform.MACOS_EVALUATION
    @Test fun normalOfferIsUnchangedAndCandidateIsSessionLevel() {
        val standard = SkydiveSignaling.offer("sdp", platform, true)
        val test = SkydiveSignaling.offer("sdp", platform, true, true)
        val session = test.getJSONObject("session")
        assertFalse(standard.getJSONObject("session").has("model"))
        assertEquals(candidate, session.remove("model"))
        assertEquals(standard.toString(), test.toString())
        assertEquals("low", session.getJSONObject("computer").getString("reasoning_effort"))
        assertFalse(session.getJSONObject("computer").has("model"))
    }
    @Test fun answerReducesReportedNamesToFixedCategories() {
        val body = JSONObject("""{"session":{"id":"a"},"transport":{"type":"webrtc","sdp":"v=0"}}""")
        val session = body.getJSONObject("session")
        assertEquals("", SkydiveSignaling.parse(body).reportedModel())
        for (name in listOf("sd-fast",candidate,"sd-ultrafast-extra","private",JSONObject(),true)) {
            session.put("model", name)
            val expected = if(name == "sd-fast" || name == candidate) name else "other"
            assertEquals(expected, SkydiveSignaling.parse(body).reportedModel())
        }
    }
    @Test fun requireAtLeastOneExactReportAndNoContradiction() {
        for (answer in listOf("",candidate,"sd-fast","other")) {
            for (event in listOf("",candidate,"sd-fast","other")) {
                val ok = (answer == candidate && (event == "" || event == candidate)) ||
                    (answer == "" && event == candidate)
                assertEquals(ok, ModelSpeed.assess(true,answer,event).accept)
            }
        }
    }
    @Test fun unknownIsAllowedForDefaultButNeverSilentlyUpgrades() {
        assertTrue(ModelSpeed.assess(false,"","").accept)
        assertTrue(ModelSpeed.assess(false,"","sd-fast").accept)
        assertFalse(ModelSpeed.assess(false,candidate,"").accept)
        assertFalse(ModelSpeed.assess(false,"",candidate).accept)
        assertFalse(ModelSpeed.assess(false,candidate,"sd-fast").accept)
    }
    @Test fun independentBoundedTimers() {
        assertEquals(30000L,ModelSpeed.duration(ModelSpeed.caps.first()))
        for (n in listOf(30,60,120,300)) assertEquals(n*1000L,ModelSpeed.duration(n))
        for (n in listOf(-1,0,1,301,Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { ModelSpeed.duration(n) }
        }
    }
}
