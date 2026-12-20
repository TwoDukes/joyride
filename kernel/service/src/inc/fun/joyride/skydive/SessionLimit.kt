package inc.`fun`.joyride.skydive

/** Local session limit. Service-side timeouts remain independent. */
internal object SessionLimit {
    const val EXTRA = "session_minutes"
    const val DEFAULT_KEY = "default_session_minutes"
    const val DEFAULT_MINUTES = 10
    const val INFINITE = -1
    val options = listOf(10, 20, 30, 60, INFINITE)
    fun savedMinutes(value: Int): Int = if (value in options) value else DEFAULT_MINUTES
    fun label(minutes: Int) = if (minutes == INFINITE) "Infinite" else "$minutes minutes"

    fun durationMs(request: Int, defaultMs: Long): Long? = when {
        request == INFINITE -> null
        request in options -> request * 60_000L
        else -> defaultMs
    }

    fun screenStop(interactive: Boolean, locked: Boolean, displayOn: Boolean): String? = when {
        !interactive -> "Device became inactive"
        locked -> "Screen locked"
        !displayOn -> "Display sleeping"
        else -> null
    }
}
