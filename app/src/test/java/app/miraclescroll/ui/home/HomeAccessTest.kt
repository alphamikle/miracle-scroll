package app.miraclescroll.ui.home

import app.miraclescroll.model.AccessibilityServiceState
import app.miraclescroll.model.AccessibilityServiceState.CONNECTED
import app.miraclescroll.model.AccessibilityServiceState.ENABLED_DISCONNECTED
import org.junit.Assert.*
import org.junit.Test

class HomeAccessTest {
  @Test fun readinessTruthTable() {
    for (state in AccessibilityServiceState.entries) {
      for (mask in 0..7) {
        val access = HomeAccess(
          overlay = mask and 1 != 0, accessibility = state,
          notifications = mask and 2 != 0, tileInstalled = mask and 4 != 0
        )
        assertEquals(access.toString(), state == CONNECTED && mask in setOf(3, 5, 7), access.ready)
      }
    }
  }

  @Test fun losingLastLauncherAndServiceDisconnectInvalidateReadiness() {
    val both = HomeAccess(true, CONNECTED, notifications = true, tileInstalled = true)
    val tileOnly = both.copy(notifications = false)
    assertTrue(tileOnly.ready)
    assertFalse(tileOnly.copy(tileInstalled = false).ready)
    val reconnecting = tileOnly.copy(accessibility = ENABLED_DISCONNECTED)
    assertFalse(reconnecting.ready)
    assertTrue(reconnecting.copy(accessibility = CONNECTED).ready)
    assertTrue(both.copy(tileInstalled = false).ready)
  }
}
