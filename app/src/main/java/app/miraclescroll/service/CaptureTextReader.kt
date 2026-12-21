package app.miraclescroll.service

import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import app.miraclescroll.editor.text.MAX_REGION_CHARS
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.service.ScrollAccessibilityService.Binding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Called only for an explicit, successfully captured viewport, never for accessibility events or probes. */
internal object CaptureTextReader {
  private const val MAX_FRAME_AGE_MS = 600L
  private const val READ_MS = 180L
  private const val MAX_NODES = 220
  private const val MAX_LABELS = 64
  private const val MAX_CHARS = 6144
  private val reading = Mutex()

  suspend fun collect(
    scope: CoroutineScope, binding: Binding, owner: String, target: CaptureTarget,
    frame: ScreenshotCapture.Frame, windowOnly: Boolean
  ): List<TextRegion> {
    fun current() = ScrollAccessibilityService.connection.value === binding &&
      binding.service.lastScrollTime(target.windowId) <= frame.capturedAt
    if (target.displayId != Display.DEFAULT_DISPLAY || frame.capturedAt <= 0 || !current() ||
      SystemClock.uptimeMillis() - frame.capturedAt !in 0..MAX_FRAME_AGE_MS) return emptyList()
    val width = frame.bitmap.width
    val height = frame.bitmap.height
    val deadline = minOf(SystemClock.uptimeMillis() + READ_MS, frame.capturedAt + MAX_FRAME_AGE_MS)
    // A remote view can block in Binder past the deadline. Never hand the borrowed bitmap
    // to this worker, wait for a stuck provider, or queue another traversal behind it.
    val completed = ArrayList<CaptureTextCandidate>()
    val task = scope.launch(Dispatchers.IO) {
      if (!reading.tryLock()) return@launch
      try {
        val snapshot = Snapshot(binding, owner, target, deadline) {
          isActive && SystemClock.uptimeMillis() < deadline && ScrollAccessibilityService.connection.value === binding
        }
        snapshot.read(width, height, windowOnly) { synchronized(completed) { completed.add(it) } }
      } catch (_: Exception) {
        // The window or a view may have disappeared during an extra-data request.
      } catch (_: OutOfMemoryError) {
        synchronized(completed) { completed.clear() }
      } finally {
        reading.unlock()
      }
    }
    try {
      withTimeoutOrNull(READ_MS + 25) { task.join() }
    } finally {
      task.cancel()
    }
    // A single slow provider must not discard earlier, fully verified nodes.
    val candidates = synchronized(completed) { completed.toList() }
    if (candidates.isEmpty() || !current()) return emptyList()
    return withContext(Dispatchers.Default) {
      try {
        verifiedCaptureText(frame.bitmap, frame.motion, candidates)
      } catch (_: RuntimeException) {
        emptyList()
      } catch (_: OutOfMemoryError) {
        emptyList()
      }
    }
  }

  @Suppress("DEPRECATION")
  private class Snapshot(
    private val binding: Binding, private val owner: String, private val target: CaptureTarget, private val deadline: Long,
    private val active: () -> Boolean
  ) {
    private data class Visit(val node: Node, val parent: Rect)
    private data class Label(val node: Node, val bounds: Rect, val clip: Rect, val parentRight: Int)

    fun read(width: Int, height: Int, windowOnly: Boolean, accept: (CaptureTextCandidate) -> Unit) {
      if (!active()) return
      val service = binding.service
      val metrics = service.getSystemService(WindowManager::class.java).maximumWindowMetrics
      val display = metrics.bounds
      val frame = when {
        width == display.width() && height == display.height() -> display
        windowOnly && width == target.windowBounds.width() && height == target.windowBounds.height() -> target.windowBounds
        else -> return
      }
      val bars = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
      val client = Rect(display.left + bars.left, display.top + bars.top,
        display.right - bars.right, display.bottom - bars.bottom)
      if (!client.intersect(target.windowBounds)) return
      val windows = service.windows
      try {
        val window = windows.singleOrNull { it.isActive && it.displayId == target.displayId } ?: return
        if (window.id != target.windowId || window.type != Window.TYPE_APPLICATION ||
          windows.any { it.isFocused && it.id != window.id }) return
        val visible = Region().also(window::getRegionInScreen)
        if (!visible.op(display, Region.Op.INTERSECT) || visible.bounds != target.windowBounds ||
          !visible.op(client, Region.Op.INTERSECT)) return
        // A window capture contains the client (and restored system bars), never the floating tray.
        if (!windowOnly) for (other in windows) {
          if (other.layer <= window.layer || other.displayId != target.displayId) continue
          // These panes consume input but draw nothing over the captured page.
          if (other.type == Window.TYPE_ACCESSIBILITY_OVERLAY && other.title == "Capture touch guard") continue
          if (!visible.op(Rect().also(other::getBoundsInScreen), Region.Op.DIFFERENCE)) return
        }
        if (!active()) return
        val root = window.root ?: return
        val nodes = arrayListOf(Visit(root, client))
        try {
          scan(nodes, visible, frame, accept)
        } finally {
          nodes.forEach { it.node.recycle() }
        }
      } finally {
        windows.forEach(Window::recycle)
      }
    }

    private fun scan(nodes: ArrayList<Visit>, visible: Region, frame: Rect, accept: (CaptureTextCandidate) -> Unit) {
      val labels = ArrayList<Label>()
      val leaves = ArrayList<Rect>()
      // Reserve part of the deadline for per-label character and rendering requests. Even
      // when discovery stops, inspect already fetched nodes without requesting more children.
      val discoverUntil = (SystemClock.uptimeMillis() + deadline) / 2
      var visits = 1
      var index = 0
      while (index < nodes.size && active()) {
        val (node, parent) = nodes[index++]
        if (!node.isVisibleToUser || node.windowId != target.windowId) continue
        val bounds = Rect().also(node::getBoundsInScreen)
        val clip = Rect(bounds)
        if (!clip.intersect(parent) || visible.quickReject(clip)) continue
        if (!safe(node)) {
          leaves.add(clip)
          continue
        }
        if (node.childCount > 0) {
          for (child in 0 until node.childCount) {
            if (++visits > MAX_NODES || !active() || SystemClock.uptimeMillis() >= discoverUntil) break
            node.getChild(child)?.let { nodes.add(Visit(it, clip)) }
          }
        } else {
          leaves.add(clip)
          if (Node.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY in node.availableExtraData) {
            labels.add(Label(node, bounds, clip, parent.right))
          }
        }
      }

      var remaining = MAX_CHARS
      for (label in labels.take(MAX_LABELS)) {
        if (remaining <= 0 || !active()) break
        val allowed = Region(visible)
        if (!allowed.op(label.clip, Region.Op.INTERSECT)) continue
        // A visible-to-user leaf can still sit under a sibling, e.g. a pinned header.
        for (other in leaves) {
          if (other !== label.clip && Rect.intersects(other, label.clip)) allowed.op(other, Region.Op.DIFFERENCE)
        }
        if (allowed.isEmpty || !active()) continue
        val value = label.node.text ?: continue
        if (value.length !in 1..minOf(remaining, MAX_REGION_CHARS)) continue
        remaining -= value.length
        val text = value.toString()
        if (text.isBlank() || text.contains("•••") || text.contains("●●●") || text.contains("***")) continue
        try {
          readLabel(label, text, allowed, frame)?.let(accept)
        } catch (_: RuntimeException) {
          // A stale virtual child or malformed extras should cost only this label.
        }
      }
    }

    private fun safe(node: Node): Boolean =
      node.windowId == target.windowId && node.packageName?.toString() == owner && node.isVisibleToUser &&
        !node.isPassword && !passwordInput(node.inputType) && !node.isShowingHintText && !node.isTextEntryKey &&
        (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)

    private fun readLabel(label: Label, text: String, visible: Region, frame: Rect): CaptureTextCandidate? {
      val node = label.node
      val limit = node.maxTextLength
      if (limit != -1 && limit < text.length) return null
      fun refresh(key: String, args: Bundle): Boolean =
        active() && node.refreshWithExtraData(key, args) && active() && safe(node) && node.childCount == 0 &&
          node.maxTextLength == limit && Rect().also(node::getBoundsInScreen) == label.bounds &&
          node.text?.toString() == text

      if (Node.EXTRA_DATA_RENDERING_INFO_KEY in node.availableExtraData &&
        !refresh(Node.EXTRA_DATA_RENDERING_INFO_KEY, Bundle())) return null
      val size = node.extraRenderingInfo?.textSizeInPx?.takeIf { it.isFinite() && it > 0f } ?: 0f
      val args = Bundle().apply {
        putInt(Node.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
        putInt(Node.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, text.length)
      }
      val key = Node.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
      if (!refresh(key, args)) return null
      val positions = node.extras.getParcelableArray(key) ?: return null
      if (positions.size != text.length) return null
      // getBoundsInScreen may already have been clipped by an ancestor. Only correct a
      // native TextView's end advance at its own, unobstructed edge inside that ancestor.
      val intactTextView = node.className?.toString() == "android.widget.TextView" &&
        !node.isEditable && !node.isScrollable && size > 0f && label.bounds.right < label.parentRight &&
        visible.quickContains(label.bounds)
      return captureTextCandidate(text, positions.map { it as? RectF }, visible, frame, size, limit, intactTextView)
    }
  }
}

internal fun passwordInput(inputType: Int): Boolean {
  val variation = inputType and InputType.TYPE_MASK_VARIATION
  return when (inputType and InputType.TYPE_MASK_CLASS) {
    InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
      variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
    InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    else -> false
  }
}
