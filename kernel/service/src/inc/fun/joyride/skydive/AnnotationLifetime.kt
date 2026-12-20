package inc.`fun`.joyride.skydive

internal object InkDeadline {
    fun after(now: Long, delay: Long) = if (delay <= 0) Long.MAX_VALUE else now + delay
}
