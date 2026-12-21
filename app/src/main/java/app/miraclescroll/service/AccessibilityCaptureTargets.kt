package app.miraclescroll.service

import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.max
import kotlin.math.roundToInt

internal data class CaptureTarget(
  val displayId: Int,
  val windowId: Int,
  val windowBounds: Rect,
  val scrollBounds: Rect,
  val hasScrollNode: Boolean,
  val canScrollForward: Boolean? = null,
  val unobstructed: Rect? = null
)

/** Only consider panels outside scrollable subtrees. A wide message inside a list is content. */
internal fun unobstructedBody(scroll: Rect, panels: List<Rect>, density: Float): Rect? {
  val height = scroll.height()
  var top = scroll.top
  var bottom = scroll.bottom
  for (panel in panels) {
    if (panel.left > scroll.left || panel.right < scroll.right || panel.height() > height / 3) continue
    if (panel.top <= scroll.top) top = maxOf(top, panel.bottom)
    if (panel.bottom >= scroll.bottom) bottom = minOf(bottom, panel.top)
  }
  if (scroll.bottom - bottom < 48 * density) return null
  // Leave room for fading toolbars and a floating action above a bottom panel.
  if (top > scroll.top) top += minOf((52 * density).roundToInt(), height / 12)
  bottom -= minOf((88 * density).roundToInt(), height / 8)
  if (bottom - top < height * 2 / 5) return null
  return Rect(scroll.left, top, scroll.right, bottom)
}

/** A visible system window must corroborate the Android status-bar inset. */
internal fun confirmedStatusBar(body: Rect, statusBar: Rect, systemWindows: Sequence<Rect>): Rect? {
  if (statusBar.isEmpty || statusBar.bottom <= body.top || statusBar.bottom >= body.bottom ||
    statusBar.top > body.top || statusBar.left > body.left || statusBar.right < body.right
  ) return null
  return statusBar.takeIf { expected ->
    systemWindows.filter { Rect.intersects(expected, it) }.singleOrNull() == expected
  }
}

@Suppress("DEPRECATION")
internal fun AccessibilityService.visibleStatusBar(target: CaptureTarget): Rect? {
  val body = if (target.hasScrollNode) target.scrollBounds else target.windowBounds
  if (target.displayId != Display.DEFAULT_DISPLAY || target.windowBounds.left != 0 || target.windowBounds.top != 0) return null
  return try {
    val metrics = getSystemService(WindowManager::class.java).maximumWindowMetrics
    val display = metrics.bounds
    val height = metrics.windowInsets.getInsets(WindowInsets.Type.statusBars()).top
    val bar = Rect(display.left, display.top, display.right, display.top + height)
    if (bar.top != 0 || bar.left != 0 || bar.bottom <= body.top || height == 0) return null
    val visible = windows
    try {
      val targetWindow = visible.firstOrNull { it.id == target.windowId } ?: return null
      val covering = visible.asSequence().filter { it.layer > targetWindow.layer }.map { window ->
        window to Rect().also(window::getBoundsInScreen)
      }.filter { (_, bounds) -> Rect.intersects(bar, bounds) }.singleOrNull() ?: return null
      val (window, bounds) = covering
      if (window.type != AccessibilityWindowInfo.TYPE_SYSTEM || window.isActive || window.isFocused ||
        confirmedStatusBar(body, bar, sequenceOf(bounds)) == null
      ) return null
      val root = window.root ?: return null
      val owner = try { root.packageName?.toString() } finally { root.recycle() }
      if (owner == null ||
        packageManager.checkPermission("android.permission.STATUS_BAR_SERVICE", owner) != PackageManager.PERMISSION_GRANTED
      ) return null
      bar
    } finally {
      visible.forEach(AccessibilityWindowInfo::recycle)
    }
  } catch (_: RuntimeException) {
    // Both window lists can change while Android disconnects a display or service.
    null
  }
}

internal sealed interface TargetLookup {
  data class Found(val target: CaptureTarget) : TargetLookup
  data object Missing : TargetLookup
  data object Changed : TargetLookup
  data object UnsupportedDisplay : TargetLookup
}

internal data class SwipePlan(
  val displayId: Int,
  val x: Float,
  val startY: Float,
  val endY: Float,
  val backPx: Int
) {
  val expectedShift: Int get() = (startY - endY).roundToInt() - backPx
}

internal fun planSwipe(
  target: CaptureTarget,
  stepPercent: Int,
  footerSearchPercent: Int,
  density: Float,
  microBack: Int
): SwipePlan? {
  val bounds = target.unobstructed ?: target.scrollBounds
  val height = bounds.height()
  val margin = max(8, (8 * density).roundToInt()).coerceAtMost(height / 8)
  // A view can paint a sticky footer inside the bounds of its scroll node.
  val footerAllowance = height * footerSearchPercent.coerceIn(0, 45) / 100
  val bodyHeight = height - footerAllowance
  val endY = bounds.top + margin
  val lowestY = bounds.top + bodyHeight - margin
  val minimumOverlap = max(24, (bodyHeight * if (target.unobstructed == null) 0.21f else 0.3f).roundToInt())
  val distance = (target.scrollBounds.height() * stepPercent.coerceIn(25, 75) / 100f).roundToInt()
    .coerceAtMost(bodyHeight - minimumOverlap)
    .coerceAtMost(lowestY - endY)
  if (distance < max(12, (12 * density).roundToInt())) return null
  val back = microBack.coerceIn(0, distance - 1)
  return SwipePlan(
    target.displayId,
    bounds.exactCenterX(),
    (endY + distance).toFloat(),
    endY.toFloat(),
    back
  )
}

@Suppress("DEPRECATION")
internal class AccessibilityCaptureTargets(private val service: AccessibilityService) {
  private data class Interaction(val windowId: Int, val x: Int, val y: Int, val time: Long)
  private data class ScrollNode(
    val bounds: Rect,
    val vertical: Boolean,
    val focused: Boolean,
    val canScrollForward: Boolean?
  )
  private data class ScrollUpdate(val time: Long, val atBottom: Boolean)

  private var interaction: Interaction? = null
  private val scrollUpdates = linkedMapOf<Int, ScrollUpdate>()

  fun recordEvent(event: AccessibilityEvent) {
    if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
      scrollUpdates.remove(event.windowId)
      val atBottom = event.maxScrollY > 0 && event.scrollY >= 0 && event.maxScrollY - event.scrollY <= 4
      scrollUpdates[event.windowId] = ScrollUpdate(SystemClock.uptimeMillis(), atBottom)
      if (scrollUpdates.size > 16) scrollUpdates.remove(scrollUpdates.keys.first())
    } else if (event.eventType in INTERACTION_EVENTS && event.packageName != service.packageName) {
      val source = event.source ?: return
      try {
        val bounds = Rect().also(source::getBoundsInScreen)
        if (!bounds.isEmpty) {
          interaction = Interaction(event.windowId, bounds.centerX(), bounds.centerY(), SystemClock.uptimeMillis())
        }
      } finally {
        source.recycle()
      }
    }
  }

  fun lastScrollTime(windowId: Int): Long = scrollUpdates[windowId]?.time ?: 0

  fun reachedBottom(windowId: Int): Boolean = scrollUpdates[windowId]?.atBottom == true

  fun find(previous: CaptureTarget?): TargetLookup {
    val byDisplay = service.windowsOnAllDisplays
    val windows = (0 until byDisplay.size()).flatMap { byDisplay.valueAt(it) }
    try {
      val applicationWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
      val focused = applicationWindows.filter { it.isActive || it.isFocused }
      if (focused.map { it.displayId }.distinct().size > 1) return TargetLookup.UnsupportedDisplay
      if (focused.isEmpty() && windows.any { it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused }) {
        return TargetLookup.Missing
      }

      val selected = focused.maxWithOrNull(compareBy<AccessibilityWindowInfo> { it.isActive }.thenBy { it.layer })
        ?: applicationWindows.singleOrNull()
        ?: return if (byDisplay.size() > 1) TargetLookup.UnsupportedDisplay else TargetLookup.Missing

      // These entry points show the controls on the primary display.
      if (selected.displayId != Display.DEFAULT_DISPLAY) return TargetLookup.UnsupportedDisplay
      if (previous != null && (previous.windowId != selected.id || previous.displayId != selected.displayId)) {
        return TargetLookup.Changed
      }

      val display = service.getSystemService(DisplayManager::class.java)?.getDisplay(selected.displayId)
        ?: return TargetLookup.Missing
      val size = Point().also(display::getRealSize)
      val windowBounds = Rect().also(selected::getBoundsInScreen)
      if (!windowBounds.intersect(0, 0, size.x, size.y)) return TargetLookup.Missing

      val panels = mutableListOf<Rect>()
      val scrollNode = findScrollNode(selected, windowBounds, previous, panels)
      if (scrollNode == null && previous?.hasScrollNode == true) return TargetLookup.Changed
      val density = service.resources.displayMetrics.density
      val clear = scrollNode?.let { unobstructedBody(it.bounds, panels, density) }
      return TargetLookup.Found(
        CaptureTarget(
          selected.displayId, selected.id, windowBounds, scrollNode?.bounds ?: windowBounds,
          scrollNode != null, scrollNode?.canScrollForward, clear
        )
      )
    } finally {
      windows.forEach(AccessibilityWindowInfo::recycle)
    }
  }

  private fun findScrollNode(
    window: AccessibilityWindowInfo,
    windowBounds: Rect,
    previous: CaptureTarget?,
    panels: MutableList<Rect>
  ): ScrollNode? {
    val root = window.root ?: return null
    val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
    val nodes = mutableListOf<ScrollNode>()
    val contact = interaction?.takeIf { it.windowId == window.id && SystemClock.uptimeMillis() - it.time < 15_000 }
    queue.addLast(root to false)
    var visited = 0
    try {
      while (queue.isNotEmpty() && visited++ < MAX_NODES) {
        val (node, insideScroll) = queue.removeFirst()
        try {
          if (!node.isVisibleToUser) continue
          val bounds = Rect().also(node::getBoundsInScreen)
          if (!insideScroll && !node.isScrollable && bounds.height() in 1..windowBounds.height() / 3) {
            panels.add(bounds)
          }
          if (bounds.intersect(windowBounds) && node.isScrollable && bounds.height() >= 48) {
            val actions = node.actionList
            val vertical = AccessibilityAction.ACTION_SCROLL_DOWN in actions || AccessibilityAction.ACTION_SCROLL_UP in actions
            val horizontal = AccessibilityAction.ACTION_SCROLL_LEFT in actions || AccessibilityAction.ACTION_SCROLL_RIGHT in actions ||
              node.className?.toString()?.endsWith("HorizontalScrollView") == true
            if (vertical || !horizontal) {
              val canScrollForward = when {
                AccessibilityAction.ACTION_SCROLL_DOWN in actions ||
                  AccessibilityAction.ACTION_SCROLL_FORWARD in actions -> true
                AccessibilityAction.ACTION_SCROLL_UP in actions ||
                  AccessibilityAction.ACTION_SCROLL_BACKWARD in actions -> false
                else -> null
              }
              nodes += ScrollNode(bounds, vertical, node.isFocused || node.isAccessibilityFocused, canScrollForward)
            }
          }
          for (index in 0 until node.childCount) {
            if (visited + queue.size >= MAX_NODES) break
            node.getChild(index)?.let { queue.addLast(it to (insideScroll || node.isScrollable)) }
          }
        } finally {
          node.recycle()
        }
      }
    } finally {
      queue.forEach { it.first.recycle() }
    }

    if (previous?.hasScrollNode == true) {
      val priorBounds = previous.scrollBounds
      return nodes
        .map { it to overlap(it.bounds, priorBounds) }
        .filter { (_, overlap) -> overlap >= 0.5 }
        .maxByOrNull { (_, overlap) -> overlap }
        ?.first
    }
    return nodes.maxWithOrNull(compareBy<ScrollNode> {
      contact != null && it.bounds.contains(contact.x, contact.y)
    }.thenBy { it.focused }.thenBy { it.vertical }.thenBy { area(it.bounds) })
  }

  private fun overlap(first: Rect, second: Rect): Double {
    val intersection = Rect(first)
    if (!intersection.intersect(second)) return 0.0
    val common = area(intersection)
    return common.toDouble() / (area(first) + area(second) - common)
  }

  private fun area(bounds: Rect): Long = bounds.width().toLong() * bounds.height()

  private companion object {
    const val MAX_NODES = 220
    val INTERACTION_EVENTS = setOf(
      AccessibilityEvent.TYPE_VIEW_CLICKED,
      AccessibilityEvent.TYPE_VIEW_FOCUSED,
      AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
    )
  }
}
