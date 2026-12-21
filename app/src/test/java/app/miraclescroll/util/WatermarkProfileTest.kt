package app.miraclescroll.util

import org.junit.Assert.*
import org.junit.Test

class WatermarkProfileTest {
    @Test fun sharedArtworkAndPlacementAreIndependent() {
        val shared = WatermarkContent("Studio", "top logo")
        val other = WatermarkContent("Archive", "bottom logo")
        val profile = WatermarkProfile(top = shared, bottom = other)
        assertEquals(shared, profile.topContent)
        assertEquals(shared, profile.bottomContent)
        assertEquals(shared, profile.copy(showTop = false).bottomContent)
        assertNull(profile.copy(showTop = false).topContent)
        assertNull(profile.copy(showBottom = false).bottomContent)
        assertEquals(other, profile.copy(linked = false).bottomContent)
        assertNull(profile.copy(enabled = false).bottomContent)
        assertNull(profile.copy(enabled = false).topContent)
        assertFalse(profile.copy(enabled = false).active)
        assertEquals("Made with Miracle Scroll", WatermarkProfile.standard.topContent?.text)
    }
}
