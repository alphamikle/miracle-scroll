package app.miraclescroll

import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.importflow.ImportAccess
import app.miraclescroll.importflow.ImportRestricted
import app.miraclescroll.licensing.ImportLimit
import org.junit.Assert.*
import org.junit.Test

class PlayAccessTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun onlyPlayProviderIsPackaged() {
        val product = "com.indieloper.miraclescroll"
        assertTrue(app.packageName == product || app.packageName == "$product.portcheck")
        val permissions = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty()
        assertTrue("com.android.vending.BILLING" in permissions)
        if (app.packageName == "$product.portcheck") {
            assertFalse(PremiumManager.isPremiumSync())
            assertEquals(5, PremiumManager.access.captureLimit)
        }
    }

    @Test fun freeImportLimitsIncludeExactBoundaries() {
        fun free(count: Int) = ImportAccess(count, { 7 }, { 1000 to 2000 }, { false })
        free(5).screenshot(3000)
        free(0).recording(5_000_000)
        assertEquals(ImportLimit.SCREENSHOT_COUNT, assertThrows(ImportRestricted::class.java) { free(6).checkAccess() }.reason)
        assertEquals(ImportLimit.VIDEO_DURATION, assertThrows(ImportRestricted::class.java) { free(0).recording(5_000_001) }.reason)
        val refusal = assertThrows(ImportRestricted::class.java) { free(2).screenshot(3001) }
        assertEquals(ImportLimit.SCREENSHOT_HEIGHT, refusal.reason)
        assertEquals(3000L, refusal.maxHeight)
    }
}
