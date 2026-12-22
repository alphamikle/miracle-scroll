package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import app.miraclescroll.R
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.licensing.ImportLimit

internal class ImportRestricted(val reason: ImportLimit, val maxHeight: Long? = null) : Exception() {
  fun messageForUser() = ImportError(when (reason) {
    ImportLimit.SCREENSHOT_COUNT -> R.string.limit_count
    ImportLimit.SCREENSHOT_HEIGHT -> R.string.limit_height
    ImportLimit.VIDEO_DURATION -> R.string.limit_duration
  }, premium = true, maxHeight = maxHeight)
}

internal fun checkCount(count: Int) {
  PremiumManager.access.screenshotCount(count)?.let { throw ImportRestricted(it) }
}

internal fun checkDuration(durationUs: Long) {
  PremiumManager.access.videoDuration(durationUs)?.let { throw ImportRestricted(it) }
}

// Use display pixels including system bars. The app can be in a much smaller split window.
@Suppress("DEPRECATION")
internal fun Context.checkScreenshotHeight(height: Int) {
  if (PremiumManager.isPremiumSync()) return
  val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    ?: throw ImportFailure()
  val size = Point()
  display.getRealSize(size)
  val access = PremiumManager.access
  access.screenshotHeight(height, size.x, size.y)?.let {
    throw ImportRestricted(it, access.maximumHeight(size.x, size.y))
  }
}
