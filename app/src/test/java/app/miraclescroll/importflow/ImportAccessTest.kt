package app.miraclescroll.importflow

import app.miraclescroll.licensing.ImportLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ImportAccessTest {
  private var premium = true
  private var displayId = 7
  private fun access(count: Int = 0) = ImportAccess(count, { displayId }, {
    when (it) {
      7 -> 2000 to 1000
      8 -> 900 to 1200
      else -> null
    }
  }, { premium })

  @Test fun revokedAfterEncodingRechecksCount() {
    val access = access(6)
    access.screenshot(1000)
    access.checkAccess()
    premium = false
    assertEquals(ImportLimit.SCREENSHOT_COUNT, assertThrows(ImportRestricted::class.java, access::checkAccess).reason)
  }

  @Test fun revokedAfterDecodingRechecksTallestSourceOnActiveDisplay() {
    val access = access(2)
    access.screenshot(3001)
    access.screenshot(1000)
    premium = false
    val error = assertThrows(ImportRestricted::class.java, access::checkAccess)
    assertEquals(ImportLimit.SCREENSHOT_HEIGHT, error.reason)
    assertEquals(3000L, error.maxHeight)
  }

  @Test fun exactLimitsSurviveRevocationButMovingToSmallerDisplayChangesHeightLimit() {
    val access = access(5)
    access.screenshot(3000)
    premium = false
    access.checkAccess()
    displayId = 8
    assertEquals(1800L, assertThrows(ImportRestricted::class.java, access::checkAccess).maxHeight)
    displayId = 9
    assertThrows(ImportFailure::class.java, access::checkAccess)
  }

  @Test fun durationKeepsLongestMetadataOrTimestampAcrossPasses() {
    for (durations in listOf(listOf(5_000_001L, 1L), listOf(1L, 5_000_001L))) {
      val access = access()
      premium = true
      durations.forEach(access::recording)
      premium = false
      assertEquals(ImportLimit.VIDEO_DURATION, assertThrows(ImportRestricted::class.java, access::checkAccess).reason)
    }
    access().recording(5_000_000L)
  }
}
