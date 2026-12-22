package app.miraclescroll

import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.util.WatermarkStore
import org.junit.Assert.*
import org.junit.Test

class CommunityTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun offlineInstallationHasNoBillingOrNetworkPermission() {
        assertTrue(app.packageName in setOf("app.miraclescroll", "app.miraclescroll.portcheck"))
        assertEquals("${app.packageName}.test", InstrumentationRegistry.getInstrumentation().context.packageName)
        val permissions = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty()
        for (name in listOf("android.permission.INTERNET", "com.android.vending.BILLING",
            "com.google.android.gms.permission.AD_ID")) assertFalse(name in permissions)
        assertTrue(PremiumManager.isPremiumSync())
        assertTrue(PremiumManager.isPremium.value)
    }

    @Test fun cleanProfileIsUnmarkedAndSupportsCustomization() {
        val initial = WatermarkStore.current(app)
        assertFalse(initial.active)
        try {
            assertTrue(WatermarkStore.save(app, initial.copy(enabled = true, showBottom = false)))
            val saved = WatermarkStore.current(app)
            assertTrue(saved.active)
            assertNull(saved.bottomContent)
        } finally {
            assertTrue(WatermarkStore.save(app, initial))
        }
    }
}
