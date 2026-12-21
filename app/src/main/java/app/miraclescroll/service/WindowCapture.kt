package app.miraclescroll.service

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.WindowInsets
import android.view.WindowManager
import app.miraclescroll.util.StatusBarSample

/**
 * Window screenshots omit system bars. Before displaying our controls we can
 * observe both surfaces. Only reuse a system strip while the underlying app
 * pixels still match: an edge-to-edge feed may scroll behind the system UI.
 */
internal class WindowCapture {
  private class Strip(val bounds: Rect, window: Bitmap, display: Bitmap) {
    private val client = read(window)
    private val system = read(display)

    private fun read(bitmap: Bitmap) = IntArray(bounds.width() * bounds.height()).also {
      bitmap.getPixels(it, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
    }

    fun restore(bitmap: Bitmap, first: Boolean) {
      if (!first && !client.contentEquals(read(bitmap))) return
      bitmap.setPixels(system, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
    }
  }

  private var bounds: Rect? = null
  private var windowId: Int? = null
  private var strips = emptyList<Strip>()
  val initialized: Boolean get() = bounds != null
  var statusBarSample: StatusBarSample? = null
    private set

  fun prepare(manager: WindowManager, target: CaptureTarget, window: Bitmap, display: Bitmap): Boolean {
    val metrics = manager.maximumWindowMetrics
    val screen = metrics.bounds
    if (target.windowBounds != screen || screen.left != 0 || screen.top != 0 ||
        window.width != display.width || window.height != display.height ||
        window.width != screen.width() || window.height != screen.height()) return false
    val bars = metrics.windowInsets
    val top = bars.getInsets(WindowInsets.Type.statusBars()).top
    val nav = bars.getInsets(WindowInsets.Type.navigationBars())
    val w = window.width
    val h = window.height
    val visible = Rect(nav.left, top, w - nav.right, h - nav.bottom)
    if (visible.isEmpty || !visible.intersect(target.scrollBounds)) return false
    // Reject missing layers, translated buffers and unexpected scaling before
    // committing to this source. Allow small animations and color rounding.
    var matching = 0
    for (i in 0 until 256) {
      val x = visible.left + (2 * (i % 16) + 1) * visible.width() / 32
      val y = visible.top + (2 * (i / 16) + 1) * visible.height() / 32
      val a = window.getPixel(x, y)
      val b = display.getPixel(x, y)
      if (a ushr 24 == 255 && (0..16 step 8).all {
          kotlin.math.abs((a shr it and 255) - (b shr it and 255)) <= 3
        }) matching++
    }
    if (matching < 240) return false
    strips = listOf(
      Rect(0, 0, w, top), Rect(0, h - nav.bottom, w, h),
      Rect(0, top, nav.left, h - nav.bottom), Rect(w - nav.right, top, w, h - nav.bottom)
    ).filterNot { it.isEmpty }.map { Strip(it, window, display) }
    bounds = Rect(screen)
    windowId = target.windowId
    return true
  }

  fun restore(target: CaptureTarget, bitmap: Bitmap, first: Boolean, statusBar: Rect? = null): Boolean {
    statusBarSample = null
    val screen = bounds ?: return false
    if (target.windowId != windowId || target.windowBounds != screen ||
        bitmap.width != screen.width() || bitmap.height != screen.height()) return false
    // A translucent app header can move behind an opaque system clock. Keep the
    // original client pixels for seam verification before restoring system ink.
    if (statusBar != null && statusBar.left == 0 && statusBar.top == 0 &&
        statusBar.width() == bitmap.width && statusBar.height() in 1 until bitmap.height) {
      val pixels = IntArray(bitmap.width * statusBar.height())
      bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, statusBar.height())
      statusBarSample = StatusBarSample(bitmap.width, statusBar.height(), pixels)
    }
    strips.forEach { it.restore(bitmap, first) }
    return true
  }
}
