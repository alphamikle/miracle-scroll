package app.miraclescroll.service

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Rect
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class WindowCaptureTest {
    @Test
    fun fallbackIsLimitedToSourceFailures() {
        for (kind in ScreenshotFailureKind.entries) {
            val canSwitch = kind == ScreenshotFailureKind.INTERNAL || kind == ScreenshotFailureKind.WINDOW_TIMEOUT
            assertEquals(kind.name, canSwitch, ScreenshotCapture.Failure(kind).canSwitchToDisplay())
        }
        assertTrue(ScreenshotCapture.Failure(ScreenshotFailureKind.DISPLAY_UNAVAILABLE,
            android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW).canSwitchToDisplay())
        assertFalse(ScreenshotCapture.Failure(ScreenshotFailureKind.DISPLAY_UNAVAILABLE,
            android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY).canSwitchToDisplay())
        assertTrue(ScreenshotCapture.Failure(ScreenshotFailureKind.TOO_SOON,
            android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT).canSwitchToDisplay())
    }

    private val screen = Rect(0, 0, 96, 180)
    private val target = CaptureTarget(0, 7, screen, Rect(0, 12, 96, 164), hasScrollNode = true)
    private val bars = WindowInsets.Builder()
        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 12, 0, 0))
        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 16))
        .build()
    private val system = InstrumentationRegistry.getInstrumentation().targetContext
        .getSystemService(WindowManager::class.java)
    private val manager = object : WindowManager by system {
        override fun getMaximumWindowMetrics() = WindowMetrics(Rect(screen), bars)
    }

    private fun frame(top: Int, body: Int, bottom: Int): Bitmap {
        val image = Bitmap.createBitmap(screen.width(), screen.height(), Bitmap.Config.ARGB_8888)
        val row = IntArray(image.width)
        for (y in 0 until image.height) {
            row.fill(when {
                y < target.scrollBounds.top -> top
                y >= target.scrollBounds.bottom -> bottom
                else -> body
            })
            image.setPixels(row, 0, row.size, 0, y, row.size, 1)
        }
        return image
    }

    @Test
    fun onlyStationarySystemStripsAreRestoredOverTheNewDocument() {
        val capture = WindowCapture()
        val first = frame(Color.WHITE, Color.GRAY, Color.BLACK)
        val display = frame(Color.BLUE, Color.GRAY, Color.YELLOW)
        val next = frame(Color.GREEN, Color.RED, Color.BLACK)
        val expected = frame(Color.GREEN, Color.RED, Color.YELLOW)
        try {
            assertTrue(capture.prepare(manager, target, first, display))
            assertTrue(capture.restore(target, first, first = true))
            assertTrue("initial system bars", display.sameAs(first))
            assertTrue(capture.restore(target, next, first = false))
            assertTrue("scrolling content behind the status bar must not be replaced", expected.sameAs(next))
        } finally {
            listOf(first, display, next, expected).forEach(Bitmap::recycle)
        }
    }

    @Test
    fun statusEvidenceComesFromTheClientBeforeSystemPixelsAreRestored() {
        val capture = WindowCapture()
        val client = frame(Color.WHITE, Color.GRAY, Color.BLACK)
        val display = frame(Color.BLUE, Color.GRAY, Color.YELLOW)
        val bar = Rect(0, 0, screen.width(), target.scrollBounds.top)
        try {
            assertTrue(capture.prepare(manager, target, client, display))
            assertTrue(capture.restore(target, client, first = true, statusBar = bar))
            assertTrue(display.sameAs(client))
            val evidence = IntArray(bar.width() * bar.height())
            requireNotNull(capture.statusBarSample).copyClientRows(evidence, 0, 0, bar.height())
            assertTrue("calibration must retain client pixels behind the OS bar", evidence.all { it == Color.WHITE })
            assertFalse(capture.restore(target.copy(windowId = 8), client, first = false, statusBar = bar))
            assertTrue("no stale status evidence after rejection", capture.statusBarSample == null)
        } finally {
            client.recycle()
            display.recycle()
        }
    }

    @Test
    fun identicalBoundsDoNotAuthorizeReusingStripsFromADifferentWindow() {
        val capture = WindowCapture()
        val client = frame(Color.WHITE, Color.GRAY, Color.BLACK)
        val display = frame(Color.BLUE, Color.GRAY, Color.YELLOW)
        // Both client strips match the original, so only the window identity rules out reuse.
        val incoming = frame(Color.WHITE, Color.RED, Color.BLACK)
        val original = incoming.copy(Bitmap.Config.ARGB_8888, false)
        val other = target.copy(windowId = target.windowId + 1)
        try {
            assertTrue(capture.prepare(manager, target, client, display))
            assertFalse("different window ID", capture.restore(other, incoming, first = false))
            assertTrue("rejection must preserve every incoming pixel", original.sameAs(incoming))
            assertTrue("the calibrated window is still valid", capture.restore(target, incoming, first = false))
            assertEquals(Color.BLUE, incoming.getPixel(0, 0))
            assertEquals(Color.YELLOW, incoming.getPixel(0, incoming.height - 1))
        } finally {
            listOf(client, display, incoming, original).forEach(Bitmap::recycle)
        }
    }

    @Test
    fun incompatibleWindowOrMissingContentCannotSeedOrReuseDisplayStrips() {
        val capture = WindowCapture()
        val client = frame(Color.WHITE, Color.GRAY, Color.BLACK)
        val display = frame(Color.BLUE, Color.GRAY, Color.YELLOW)
        val missing = frame(Color.WHITE, Color.BLACK, Color.BLACK)
        val shifted = target.copy(windowBounds = Rect(1, 0, 97, 180))
        try {
            assertFalse(capture.prepare(manager, shifted, client, display))
            assertFalse(capture.prepare(manager, target, missing, display))
            assertFalse(capture.initialized)
            assertTrue(capture.prepare(manager, target, client, display))
            assertFalse(capture.restore(shifted, client, first = false))
            assertEquals(Color.WHITE, client.getPixel(0, 0))
            assertEquals(Color.BLACK, client.getPixel(0, client.height - 1))
        } finally {
            listOf(client, display, missing).forEach(Bitmap::recycle)
        }
    }
}
