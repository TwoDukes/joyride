package inc.`fun`.joyride.skydive

/** Experimental, one-shot requests only. A reported identifier does not attest to billing or throughput. */
internal object ModelSpeed {
    const val EXTRA = "fastest_seconds"
    val caps = listOf(30, 60, 120, 300)
    fun duration(seconds: Int): Long {
        require(seconds in caps)
        return seconds * 1000L
    }
    fun capLabel(seconds: Int) = when (seconds) {
        30 -> "30 seconds"
        60 -> "1 minute"
        else -> "${seconds / 60} minutes"
    }

    data class Verdict(val accept: Boolean, val label: String)
    fun assess(requested: Boolean, answer: String, created: String): Verdict {
        val reports = setOf(answer, created) - ""
        val candidate = SkydiveSignaling.FASTEST_MODEL
        return when {
            reports.size > 1 -> Verdict(false, "Conflicting model reports")
            requested && reports.isEmpty() -> Verdict(false, "Fastest unverified · no model reported")
            requested && candidate !in reports -> Verdict(false, "Fastest unverified · different model reported")
            requested -> Verdict(true, "Server reported sd-ultrafast")
            candidate in reports -> Verdict(false, "Unexpected sd-ultrafast on Default")
            "sd-fast" in reports -> Verdict(true, "Server reported sd-fast")
            reports.isEmpty() -> Verdict(true, "Default request · no model reported")
            else -> Verdict(true, "Default request · other model reported")
        }
    }
}
