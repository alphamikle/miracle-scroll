package app.miraclescroll

import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.test.platform.app.InstrumentationRegistry
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.importflow.*
import app.miraclescroll.licensing.ImportLimit
import org.junit.Assert.*
import org.junit.Test

/** Run against the isolated product ID, which cannot hold a production entitlement. */
class PlayAccessTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun onlyPlayProviderIsPackaged() {
        assertEquals("com.indieloper.miraclescroll.portcheck", app.packageName)
        val permissions = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty()
        assertTrue("com.android.vending.BILLING" in permissions)
        assertFalse(PremiumManager.isPremiumSync())
        assertEquals(5, PremiumManager.access.captureLimit)
    }

    @Suppress("DEPRECATION")
    @Test fun importLimitsIncludeExactBoundaries() {
        val size = Point()
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        val limit = maxOf(size.x, size.y) * 3 / 2
        checkCount(5)
        checkDuration(5_000_000)
        app.checkScreenshotHeight(limit)
        assertEquals(ImportLimit.SCREENSHOT_COUNT, assertThrows(ImportRestricted::class.java) { checkCount(6) }.reason)
        assertEquals(ImportLimit.VIDEO_DURATION, assertThrows(ImportRestricted::class.java) { checkDuration(5_000_001) }.reason)
        val refusal = assertThrows(ImportRestricted::class.java) { app.checkScreenshotHeight(limit + 1) }
        assertEquals(ImportLimit.SCREENSHOT_HEIGHT, refusal.reason)
        assertEquals(limit.toLong(), refusal.maxHeight)
    }
}
