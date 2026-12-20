package inc.`fun`.joyride.skydive

/** Controls only the separate, touchable toolbar window. */
internal object AnnotationToolbar {
    const val KEY = "show_annotation_toolbar"
    const val DEFAULT = false
    fun visible(enabled: Boolean, hasMarks: Boolean, hasBanner: Boolean) =
        enabled && (hasMarks || hasBanner)
}
