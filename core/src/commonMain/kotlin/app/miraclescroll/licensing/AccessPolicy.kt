package app.miraclescroll.licensing

enum class ImportLimit { SCREENSHOT_COUNT, SCREENSHOT_HEIGHT, VIDEO_DURATION }

/** Dimensions are physical pixels of the active display, independent of window size. */
class AccessPolicy(private val premium: Boolean) {
    val captureLimit: Int? get() = if (premium) null else 5
    val canEditText get() = premium
    val canCut get() = premium
    val canExportVideo get() = premium
    val canCustomizeWatermark get() = premium
    val canAdjustScroll get() = premium

    fun screenshotCount(count: Int): ImportLimit? =
        if (!premium && count > 5) ImportLimit.SCREENSHOT_COUNT else null

    fun maximumHeight(displayWidth: Int, displayHeight: Int): Long =
        maxOf(displayWidth, displayHeight).toLong().coerceAtLeast(0) * 3 / 2

    fun screenshotHeight(height: Int, displayWidth: Int, displayHeight: Int): ImportLimit? =
        if (!premium && height > maximumHeight(displayWidth, displayHeight))
            ImportLimit.SCREENSHOT_HEIGHT else null

    fun videoDuration(microseconds: Long): ImportLimit? =
        if (!premium && microseconds > 5_000_000L) ImportLimit.VIDEO_DURATION else null
}
