package app.miraclescroll.service

import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.roundToInt

/** A transparent accessibility overlay consumes input without obscuring the target node tree. */
internal class CaptureTouchGuard(private val service: ScrollAccessibilityService) {
  private val manager = service.getSystemService(WindowManager::class.java)
  private val handler = Handler(Looper.getMainLooper())
  private val panes = mutableListOf<View>()
  private val bounds = Rect()
  private val targetBounds = Rect()
  private var windowId: Int? = null
  private val opening = Rect()
  private val preview = Rect()
  private var obscured = false
  private val watch = object : Runnable {
    override fun run() {
      onWindowsChanged()
      if (windowId != null) handler.postDelayed(this, 300)
    }
  }

  fun onWindowsChanged() {
    val target = windowId ?: return
    if (ScrollAccessibilityService.connection.value?.service !== service) return clear()
    val area = visibleBounds(target)
    if (area == null && !obscured) {
      obscured = true
      trim(0)
    } else if (area != null && (obscured || area != targetBounds)) {
      if (!updateBounds(area)) return clear()
      obscured = false
      applyOpening()
    }
  }

  @Suppress("DEPRECATION")
  private fun visibleBounds(id: Int): Rect? {
    val windows = service.windows
    try {
      val top = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        .maxByOrNull { it.layer } ?: return null
      return if (top.id == id) Rect().also(top::getBoundsInScreen) else null
    } finally {
      windows.forEach(AccessibilityWindowInfo::recycle)
    }
  }

  private fun updateBounds(window: Rect): Boolean {
    val metrics = manager.maximumWindowMetrics
    val inset = metrics.windowInsets.getInsetsIgnoringVisibility(
      WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
    )
    val area = Rect(metrics.bounds).apply {
      set(left + inset.left, top + inset.top, right - inset.right, bottom - inset.bottom)
    }
    if (!area.intersect(window)) return false
    targetBounds.set(window)
    bounds.set(area)
    return true
  }

  fun cover(target: CaptureTarget) {
    if (!updateBounds(target.windowBounds)) return clear()
    windowId = target.windowId
    obscured = false
    protectAll()
    handler.removeCallbacks(watch)
    handler.postDelayed(watch, 300)
  }

  fun protectAll() {
    preview.setEmpty()
    opening.setEmpty()
    applyOpening()
  }

  fun protectAround(panel: Rect, thumbnail: Rect? = null) {
    if (thumbnail == null || panel.isEmpty) preview.setEmpty() else preview.set(thumbnail)
    opening.set(panel)
    applyOpening()
  }

  /** Android routes the rest of a touch stream to the window receiving its DOWN. */
  fun allowSwipe(plan: SwipePlan) {
    if (windowId == null) return
    val x = plan.x.roundToInt()
    val y = plan.startY.roundToInt()
    preview.setEmpty()
    opening.set(x - 1, y - 1, x + 2, y + 2)
    applyOpening()
  }

  // Cover all four gutters around the floating tray, including the bottom gap.
  private fun applyOpening() {
    if (windowId == null || obscured) return
    val binding = ScrollAccessibilityService.connection.value
    if (binding?.service !== service) return clear()
    val blocked = android.graphics.Region(bounds)
    blocked.op(opening, android.graphics.Region.Op.DIFFERENCE)
    blocked.op(preview, android.graphics.Region.Op.DIFFERENCE)
    val areas = android.graphics.RegionIterator(blocked)
    val r = Rect()
    var count = 0
    try {
      while (areas.next(r)) setPane(count++, r.left, r.top, r.right, r.bottom)
      trim(count)
    } catch (error: WindowManager.BadTokenException) {
      // Android can revoke the service token during a tray layout callback,
      // before onUnbind runs. Drop only that binding and release every pane.
      Log.w("CaptureTouchGuard", "Accessibility window token expired", error)
      clear()
      ScrollAccessibilityService.accessLost(binding)
    }
  }

  private fun setPane(index: Int, left: Int, top: Int, right: Int, bottom: Int) {
    val params = WindowManager.LayoutParams(
      right - left, bottom - top, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT
    ).apply {
      gravity = Gravity.TOP or Gravity.LEFT
      x = left
      y = top
      setFitInsetsTypes(0)
      if (android.os.Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
      setTitle("Capture touch guard")
    }
    if (index < panes.size) {
      manager.updateViewLayout(panes[index], params)
    } else {
      val blocker = object : View(service) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = true
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = true
      }
      blocker.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      manager.addView(blocker, params)
      panes.add(blocker)
    }
  }

  private fun trim(count: Int) {
    while (panes.size > count) {
      val view = panes.removeAt(panes.lastIndex)
      try {
        if (view.parent != null) manager.removeViewImmediate(view)
      } catch (error: IllegalArgumentException) {
        Log.d("CaptureTouchGuard", "Window already removed by Android", error)
      }
    }
  }

  fun clear() {
    handler.removeCallbacks(watch)
    windowId = null
    obscured = false
    preview.setEmpty()
    opening.setEmpty()
    trim(0)
  }
}
