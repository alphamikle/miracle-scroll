package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import app.miraclescroll.R
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.licensing.ImportLimit

internal class ImportRestricted(val reason: ImportLimit, val maxHeight: Long? = null) : Exception() {
  fun messageForUser() = ImportError(when (reason) {
    ImportLimit.SCREENSHOT_COUNT -> R.string.limit_count
    ImportLimit.SCREENSHOT_HEIGHT -> R.string.limit_height
    ImportLimit.VIDEO_DURATION -> R.string.limit_duration
  }, premium = true, maxHeight = maxHeight)
}

// One instance per selection or export. Preserve the largest inputs across both decoding passes.
internal class ImportAccess(
  private val screenshotCount: Int,
  private val displayId: () -> Int?,
  private val displaySize: (Int) -> Pair<Int, Int>?,
  private val premium: () -> Boolean = PremiumManager::isPremiumSync
) {
  private val free = AccessPolicy(false)
  private var tallest = 0
  private var longestUs = 0L

  fun screenshot(height: Int) {
    tallest = maxOf(tallest, height)
    checkAccess()
  }

  fun recording(durationUs: Long) {
    longestUs = maxOf(longestUs, durationUs)
    checkAccess()
  }

  fun checkAccess() {
    if (premium()) return
    free.screenshotCount(screenshotCount)?.let { throw ImportRestricted(it) }
    free.videoDuration(longestUs)?.let { throw ImportRestricted(it) }
    if (tallest == 0) return
    val (width, height) = displayId()?.let(displaySize) ?: throw ImportFailure()
    free.screenshotHeight(tallest, width, height)?.let {
      throw ImportRestricted(it, free.maximumHeight(width, height))
    }
  }
}

// Use display pixels including system bars, even in a smaller split window.
@Suppress("DEPRECATION")
internal fun Context.importAccess(count: Int, displayId: () -> Int? = { null }) =
  ImportAccess(count, displayId, { id ->
    getSystemService(DisplayManager::class.java).getDisplay(id)?.let { display ->
      val size = Point()
      display.getRealSize(size)
      size.x to size.y
    }
  })
