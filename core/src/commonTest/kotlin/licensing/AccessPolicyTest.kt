package app.miraclescroll.licensing

import kotlin.test.*

class AccessPolicyTest {
    private val free = AccessPolicy(false)
    private val unlocked = AccessPolicy(true)

    @Test fun inclusiveBoundaries() {
        assertEquals(5, free.captureLimit)
        assertNull(free.screenshotCount(5))
        assertEquals(ImportLimit.SCREENSHOT_COUNT, free.screenshotCount(6))
        assertNull(free.videoDuration(5_000_000))
        assertEquals(ImportLimit.VIDEO_DURATION, free.videoDuration(5_000_001))
    }

    @Test fun rotatesWithoutChangingTheHeightLimit() {
        for ((w, h) in listOf(1080 to 2404, 2404 to 1080)) {
            assertNull(free.screenshotHeight(3606, w, h))
            assertEquals(ImportLimit.SCREENSHOT_HEIGHT, free.screenshotHeight(3607, w, h))
        }
        assertNull(free.screenshotHeight(3607, 1440, 3200))
        assertEquals(3607L, free.maximumHeight(900, 2405))
        assertEquals(3221225470L, free.maximumHeight(Int.MAX_VALUE, 1))
    }

    @Test fun unlockedEditionsBypassCommercialLimits() {
        assertNull(unlocked.captureLimit)
        assertNull(unlocked.screenshotCount(128))
        assertNull(unlocked.videoDuration(Long.MAX_VALUE))
        assertNull(unlocked.screenshotHeight(40_000, 100, 200))
        for (value in listOf(true, false)) {
            with(AccessPolicy(value)) {
                assertEquals(value, canCut)
                assertEquals(value, canEditText)
                assertEquals(value, canCustomizeWatermark)
                assertEquals(value, canExportVideo)
                assertEquals(value, canAdjustScroll)
            }
        }
    }
}
