package app.miraclescroll.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.WindowManager
import app.miraclescroll.util.CaptureDiagnostics
import app.miraclescroll.boot.restoreCaptureNotification
import app.miraclescroll.util.SettingsManager
import app.miraclescroll.util.StatusBarSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import app.miraclescroll.util.FrameMotion
import java.util.concurrent.Executors
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

internal enum class ScreenshotFailureKind {
  ACCESS_LOST, TARGET_CHANGED, TOO_SOON, PROTECTED, DISPLAY_UNAVAILABLE, BLANK, INTERNAL, TIMED_OUT, WINDOW_TIMEOUT, MEMORY
}

internal sealed interface ScreenshotCapture {
  data class Frame(
    val bitmap: Bitmap,
    val motion: FrameMotion? = null,
    val useDisplayForSession: Boolean = false,
    val capturedAt: Long = 0L
  ) : ScreenshotCapture
  data class Failure(val kind: ScreenshotFailureKind, val systemCode: Int? = null) : ScreenshotCapture {
    fun canSwitchToDisplay(): Boolean = when (kind) {
      ScreenshotFailureKind.INTERNAL, ScreenshotFailureKind.WINDOW_TIMEOUT -> true
      ScreenshotFailureKind.TOO_SOON -> systemCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
      ScreenshotFailureKind.DISPLAY_UNAVAILABLE -> Build.VERSION.SDK_INT >= 34 &&
        systemCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW
      else -> false
    }
  }
}

internal enum class GestureOutcome { COMPLETED, REJECTED, INTERRUPTED }

class ScrollAccessibilityService : AccessibilityService() {
  internal val touchGuard by lazy { CaptureTouchGuard(this) }
  private val gestures = Mutex()
  private var lastWindowRequest = 0L
  private var lastDisplayRequest = 0L
  private val targets by lazy { AccessibilityCaptureTargets(this) }
  private val handler = Handler(Looper.getMainLooper())
  private var recentInteraction: AccessibilityEvent? = null
  private val forgetInteraction = Runnable { clearInteraction() }

  internal class Binding(val service: ScrollAccessibilityService) {
    val generation = Any()
  }
  internal data class ForegroundWindow(val id: Int, val packageName: String)

  companion object {
    private const val TAG = "ScrollA11yService"
    private const val INTERACTION_LIFETIME_MS = 15_000L
    private var systemBinding: Binding? = null
    private val connectedService = MutableStateFlow<Binding?>(null)
    internal val connection = connectedService.asStateFlow()
    private val diagnosticWrites = Executors.newSingleThreadExecutor()
    private val screenshotExecutor = Executor { task ->
      Dispatchers.IO.dispatch(EmptyCoroutineContext, task)
    }

    /** Called on the main thread. Only a user retry may reconsider a denied, still-bound instance. */
    internal fun currentBinding(retry: Boolean = false): Binding? {
      val candidate = (if (retry) systemBinding else connection.value) ?: return null
      val available = try {
        candidate.service.serviceInfo != null
      } catch (error: RuntimeException) {
        Log.w(TAG, "Could not verify the Accessibility connection", error)
        false
      }
      if (!available) {
        accessLost(candidate)
        return null
      }
      if (retry) connectedService.value = candidate
      return candidate
    }

    internal fun accessLost(binding: Binding) {
      connectedService.compareAndSet(binding, null)
    }
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    val binding = Binding(this)
    systemBinding = binding
    connectedService.value = binding
    recordConnection(true)
    restoreCaptureNotification(this)
    Log.i(TAG, "Accessibility connected")
  }

  @Suppress("DEPRECATION")
  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null || !app.miraclescroll.CaptureConsentActivity.accepted(this)) return
    when (event.eventType) {
      AccessibilityEvent.TYPE_WINDOWS_CHANGED -> touchGuard.onWindowsChanged()
      AccessibilityEvent.TYPE_VIEW_SCROLLED -> targets.recordEvent(event)
      AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_FOCUSED,
      AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> {
        if (event.packageName == packageName || event.isPassword) return
        clearInteraction()
        val expires = event.eventTime + INTERACTION_LIFETIME_MS
        if (expires > SystemClock.uptimeMillis()) {
          // The framework owns the callback event. Resolve its source only when choosing a pane.
          recentInteraction = AccessibilityEvent.obtain(event)
          handler.postAtTime(forgetInteraction, expires)
        }
      }
    }
  }

  override fun onInterrupt() = Unit

  override fun onUnbind(intent: Intent?): Boolean {
    disconnect()
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    disconnect()
    super.onDestroy()
  }

  private fun disconnect() {
    touchGuard.clear()
    clearInteraction()
    val binding = systemBinding?.takeIf { it.service === this } ?: return
    systemBinding = null
    accessLost(binding)
    recordConnection(false)
    Log.i(TAG, "Accessibility disconnected")
  }

  private fun recordConnection(connected: Boolean) {
    val app = applicationContext
    diagnosticWrites.execute { CaptureDiagnostics.recordConnection(app, connected) }
  }

  @Suppress("DEPRECATION")
  private fun clearInteraction() {
    handler.removeCallbacks(forgetInteraction)
    recentInteraction?.recycle()
    recentInteraction = null
  }

  internal fun captureTarget(previous: CaptureTarget? = null): TargetLookup {
    val hint = recentInteraction
    if (previous != null || hint == null || SystemClock.uptimeMillis() - hint.eventTime >= INTERACTION_LIFETIME_MS) {
      return targets.find(previous)
    }
    return AccessibilityCaptureTargets(this).apply { recordEvent(hint) }.find(null)
  }

  /** Activity entrance can briefly report an inset or translated rectangle for the same window. */
  @Suppress("DEPRECATION")
  internal suspend fun awaitStableBounds(binding: Binding, target: CaptureTarget): Boolean {
    val deadline = SystemClock.uptimeMillis() + 1000L
    var previous: Rect? = null
    var changedAt = SystemClock.uptimeMillis()
    while (connection.value === binding && SystemClock.uptimeMillis() < deadline) {
      val visible = windows
      val bounds = try {
        visible.firstOrNull { it.id == target.windowId && it.displayId == target.displayId && it.isActive }
          ?.let { Rect().also(it::getBoundsInScreen) }
      } finally {
        visible.forEach(AccessibilityWindowInfo::recycle)
      }
      val now = SystemClock.uptimeMillis()
      if (bounds != previous) {
        previous = bounds
        changedAt = now
      } else if (bounds != null && now - changedAt >= 240L) {
        return true
      }
      delay(80)
    }
    return false
  }

  @Suppress("DEPRECATION")
  internal fun foregroundWindow(displayId: Int): ForegroundWindow? {
    val displays = windowsOnAllDisplays
    val all = (0 until displays.size()).flatMap { displays.valueAt(it) }
    try {
      // Keep system windows in the selection: a focused dialog can obscure the app below.
      val window = all.singleOrNull { it.displayId == displayId && it.isActive } ?: return null
      if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
        all.any { it.displayId == displayId && it.isFocused && it.id != window.id }) return null
      val root = window.root ?: return null
      try {
        val foregroundPackage = root.packageName?.toString() ?: return null
        if (root.windowId != window.id) return null
        return ForegroundWindow(window.id, foregroundPackage)
      } finally {
        root.recycle()
      }
    } finally {
      all.forEach(AccessibilityWindowInfo::recycle)
    }
  }

  internal fun lastScrollTime(windowId: Int): Long = targets.lastScrollTime(windowId)

  internal suspend fun performScrollDown(
    plan: SwipePlan,
    target: CaptureTarget,
    duration: Long,
    hold: Long,
    microBackDuration: Long,
    canDispatch: () -> Boolean
  ): GestureOutcome = gestures.withLock {
    val binding = connection.value ?: return@withLock GestureOutcome.REJECTED
    if (!canDispatch()) return@withLock GestureOutcome.REJECTED
    val moveDuration = duration.coerceIn(1, 2500)
    val holdDuration = hold.coerceIn(60, 800)
    val backDuration = microBackDuration.coerceIn(32, 400)
    val move = GestureDescription.StrokeDescription(
      swipePath(plan.x, plan.startY, plan.endY), 0, moveDuration, true
    )
    var fingerDown = false
    try {
      withTimeoutOrNull(moveDuration + holdDuration + backDuration + 1500) {
        when (dispatchStroke(plan.displayId, move) { fingerDown = true }) {
          GestureOutcome.REJECTED -> return@withTimeoutOrNull GestureOutcome.REJECTED
          GestureOutcome.INTERRUPTED -> {
            fingerDown = false
            return@withTimeoutOrNull GestureOutcome.INTERRUPTED
          }
          GestureOutcome.COMPLETED -> Unit
        }

        // Android keeps the pointer down between gestures. A stationary segment that
        // also continues would produce no MotionEvents and fails the injection.
        delay(holdDuration)
        if (!canDispatch()) return@withTimeoutOrNull GestureOutcome.INTERRUPTED
        // Reversing even a pixel can pull a ScrollView away from its last row.
        val atBottom = targets.reachedBottom(target.windowId)
        val back = if (atBottom) 0 else plan.backPx
        // A horizontal pixel sends a MOVE after the hold even with no vertical
        // micro-back. At the bottom a stationary release preserves the last row.
        val releaseX = if (atBottom) plan.x else plan.x + 1
        val releaseDuration = if (atBottom) 1L else backDuration
        val release = move.continueStroke(
          swipePath(plan.x, plan.endY, plan.endY + back, endX = releaseX),
          0, releaseDuration, false
        )
        val result = dispatchStroke(plan.displayId, release)
        if (result != GestureOutcome.REJECTED) fingerDown = false
        if (result == GestureOutcome.COMPLETED) result else GestureOutcome.INTERRUPTED
      } ?: GestureOutcome.INTERRUPTED
    } finally {
      if (fingerDown && connection.value === binding && foregroundWindow(target.displayId)?.id == target.windowId) {
        withContext(NonCancellable) {
          withTimeoutOrNull(moveDuration + 750) {
            val release = move.continueStroke(
              swipePath(plan.x, plan.endY, plan.endY), 0, 1, false
            )
            dispatchStroke(plan.displayId, release)
          }
        }
      }
    }
  }

  private fun swipePath(x: Float, startY: Float, endY: Float, endX: Float = x) = Path().apply {
    moveTo(x, startY)
    lineTo(endX, endY)
  }

  private suspend fun dispatchStroke(
    displayId: Int,
    stroke: GestureDescription.StrokeDescription,
    onDispatched: () -> Unit = {}
  ): GestureOutcome = suspendCancellableCoroutine { continuation ->
    val gesture = GestureDescription.Builder().setDisplayId(displayId).addStroke(stroke).build()
    val sent = try {
      dispatchGesture(gesture, object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
          continuation.resume(GestureOutcome.COMPLETED)
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
          continuation.resume(GestureOutcome.INTERRUPTED)
        }
      }, null)
    } catch (error: RuntimeException) {
      Log.w(TAG, "Could not dispatch scroll gesture", error)
      false
    }
    if (sent) onDispatched() else continuation.resume(GestureOutcome.REJECTED)
  }

  internal suspend fun captureFrame(
    target: CaptureTarget,
    window: WindowCapture? = null,
    checkTarget: () -> ScreenshotFailureKind?
  ): ScreenshotCapture = gestures.withLock {
    checkTarget()?.let { return@withLock ScreenshotCapture.Failure(it) }
    if (window != null) {
      val client = takeFrame(target, windowOnly = true)
      if (client !is ScreenshotCapture.Frame) return@withLock client
      var keep = false
      try {
        val first = !window.initialized
        if (first) {
          // The very first capture is the only time the display is clean.
          checkTarget()?.let { return@withLock ScreenshotCapture.Failure(it) }
          val display = takeFrame(target)
          if (display !is ScreenshotCapture.Frame) return@withLock display
          var keepDisplay = false
          try {
            val manager = getSystemService(WindowManager::class.java)
            if (!withContext(Dispatchers.Default) { window.prepare(manager, target, client.bitmap, display.bitmap) }) {
              // The unobscured calibration frame is already the full display.
              // Reuse it instead of re-requesting the same frame inside Android's rate limit.
              checkTarget()?.let { return@withLock ScreenshotCapture.Failure(it) }
              if (withContext(Dispatchers.Default) { hasBlackInterior(display.bitmap, target.scrollBounds) }) {
                return@withLock ScreenshotCapture.Failure(ScreenshotFailureKind.BLANK)
              }
              val fallback = display.copy(useDisplayForSession = true)
              keepDisplay = true
              return@withLock fallback
            }
          } finally {
            if (!keepDisplay) display.bitmap.recycle()
          }
        }
        val bar = visibleStatusBar(target)
        if (!withContext(Dispatchers.Default) { window.restore(target, client.bitmap, first, bar) }) {
          return@withLock ScreenshotCapture.Failure(ScreenshotFailureKind.INTERNAL)
        }
        keep = true
        return@withLock client
      } finally {
        if (!keep) client.bitmap.recycle()
      }
    }
    val capture = takeFrame(target)
    if (capture !is ScreenshotCapture.Frame) return@withLock capture
    var keep = false
    try {
      val black = withContext(Dispatchers.Default) {
        hasBlackInterior(capture.bitmap, target.scrollBounds)
      }
      if (black) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
          return@withLock ScreenshotCapture.Failure(ScreenshotFailureKind.BLANK)
        }
        // Display screenshots can succeed with secure layers blacked out. Query the
        // selected window through Android to distinguish that from a usable dark screen.
        checkTarget()?.let { return@withLock ScreenshotCapture.Failure(it) }
        val probe = takeFrame(target, windowOnly = true)
        if (probe is ScreenshotCapture.Failure) {
          return@withLock if (probe.kind == ScreenshotFailureKind.INTERNAL) {
            ScreenshotCapture.Failure(ScreenshotFailureKind.BLANK, probe.systemCode)
          } else probe
        }
        (probe as ScreenshotCapture.Frame).bitmap.recycle()
      }
      keep = true
      capture
    } finally {
      if (!keep) capture.bitmap.recycle()
    }
  }

  internal suspend fun statusBarSample(binding: Binding, target: CaptureTarget, display: Bitmap): StatusBarSample? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || connection.value !== binding) return null
    val diagnostic = SettingsManager.getSaveIntermediateImages(this)
    val bar = visibleStatusBar(target) ?: run {
      if (diagnostic) Log.i(TAG, "Client strip unavailable without a verified status bar")
      return null
    }
    val body = if (target.hasScrollNode) target.scrollBounds else target.windowBounds
    if (bar.width() != display.width || body.left != 0 || body.right != display.width ||
      foregroundWindow(target.displayId)?.id != target.windowId
    ) return null

    fun sameTarget() = connection.value === binding && foregroundWindow(target.displayId)?.id == target.windowId

    suspend fun probe(windowOnly: Boolean): Bitmap? {
      repeat(2) { attempt ->
        // Android limits display captures and repeated captures of the same window separately.
        val last = if (windowOnly) lastWindowRequest else lastDisplayRequest
        delay((last + 425L - SystemClock.uptimeMillis()).coerceAtLeast(0))
        if (!sameTarget()) return null
        var received: Bitmap? = null
        val capture = try {
          withTimeoutOrNull(1200L) {
            takeFrame(target, windowOnly).also { received = (it as? ScreenshotCapture.Frame)?.bitmap }
          }?.also { received = null }
        } finally {
          received?.recycle()
        }
        if (capture is ScreenshotCapture.Frame) return capture.bitmap
        if (capture is ScreenshotCapture.Failure && capture.kind != ScreenshotFailureKind.TOO_SOON) return null
        if (diagnostic && attempt == 0) Log.i(TAG, "Retrying optional client-strip capture, window=$windowOnly")
      }
      return null
    }

    suspend fun clientPixels(): IntArray? {
      val client = probe(windowOnly = true) ?: return null
      try {
        return withContext(Dispatchers.Default) { alignedStatusBarPixels(display, client, bar.bottom, body.bottom) }
      } finally {
        client.recycle()
      }
    }

    val started = SystemClock.elapsedRealtime()
    var stage = "first client"
    val sample = withTimeoutOrNull(4500L) {
      val before = clientPixels() ?: return@withTimeoutOrNull null
      // A ticker can redraw underneath an opaque clock without changing any pixels below the bar.
      // Bracket an identical display frame with two observations of the client surface.
      stage = "display"
      val middle = probe(windowOnly = false) ?: return@withTimeoutOrNull null
      val sameDisplay = try {
        withContext(Dispatchers.Default) { display.sameAs(middle) }
      } finally {
        middle.recycle()
      }
      if (!sameDisplay) return@withTimeoutOrNull null
      stage = "second client"
      val after = clientPixels() ?: return@withTimeoutOrNull null
      if (!sameTarget() || visibleStatusBar(target) != bar) return@withTimeoutOrNull null
      stage = "client comparison"
      withContext(Dispatchers.Default) {
        if (before.contentEquals(after)) {
          try {
            StatusBarSample(display.width, bar.bottom, after)
          } catch (_: OutOfMemoryError) {
            null
          }
        } else null
      }
    }
    if (diagnostic) Log.i(TAG, "Client strip available=${sample != null}, phase=$stage, elapsed=${SystemClock.elapsedRealtime() - started}ms")
    return sample
  }

  private fun alignedStatusBarPixels(display: Bitmap, client: Bitmap, barBottom: Int, bodyBottom: Int): IntArray? {
    val width = display.width
    if (width != client.width || bodyBottom > minOf(display.height, client.height) || bodyBottom <= barBottom) return null
    return try {
      val screenRow = IntArray(width)
      val clientRow = IntArray(width)
      var detailedRows = 0
      // The window and display are separate Android snapshots. Require stationary, aligned
      // content across the viewport before accepting the application's pixels behind the bar.
      for (row in 0 until 32) {
        val y = barBottom + ((bodyBottom - barBottom - 1L) * row / 31).toInt()
        display.getPixels(screenRow, 0, width, 0, y, width, 1)
        client.getPixels(clientRow, 0, width, 0, y, width, 1)
        if (!screenRow.contentEquals(clientRow)) return null
        if (clientRow.any { it != clientRow[0] }) detailedRows++
      }
      if (detailedRows < 2) return null
      val pixels = IntArray(width * barBottom)
      client.getPixels(pixels, 0, width, 0, 0, width, barBottom)
      pixels
    } catch (_: OutOfMemoryError) {
      null
    }
  }

  private fun hasBlackInterior(bitmap: Bitmap, region: Rect): Boolean {
    val bounds = Rect(region)
    if (!bounds.intersect(0, 0, bitmap.width, bitmap.height)) return false
    val insetX = bounds.width() / 10
    val insetY = bounds.height() / 10
    bounds.inset(insetX, insetY)
    for (y in bounds.top until bounds.bottom step maxOf(1, bounds.height() / 20)) {
      for (x in bounds.left until bounds.right step maxOf(1, bounds.width() / 20)) {
        if (bitmap.getPixel(x, y) and 0x00ffffff != 0) return false
      }
    }
    val row = IntArray(bounds.width())
    for (y in bounds.top until bounds.bottom) {
      bitmap.getPixels(row, 0, row.size, bounds.left, y, row.size, 1)
      if (row.any { it and 0x00ffffff != 0 }) return false
    }
    return true
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  private suspend fun takeFrame(target: CaptureTarget, windowOnly: Boolean = false): ScreenshotCapture =
    suspendCancellableCoroutine { continuation ->
      fun fail(kind: ScreenshotFailureKind, code: Int? = null) {
        continuation.resume(ScreenshotCapture.Failure(kind, code))
      }

      if (connection.value?.service !== this) {
        fail(ScreenshotFailureKind.ACCESS_LOST)
        return@suspendCancellableCoroutine
      }

      try {
        val callback = object : TakeScreenshotCallback {
          override fun onSuccess(screenshot: ScreenshotResult) {
            try {
              val bitmap = screenshot.hardwareBuffer.use { buffer ->
                if (!continuation.isActive) return
                val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                  ?: return@use null
                try {
                  hardware.copy(Bitmap.Config.ARGB_8888, windowOnly)
                } finally {
                  hardware.recycle()
                }
              }
              if (bitmap == null) {
                fail(ScreenshotFailureKind.INTERNAL)
              } else {
                continuation.resume(ScreenshotCapture.Frame(bitmap, capturedAt = screenshot.timestamp)) { bitmap.recycle() }
              }
            } catch (error: OutOfMemoryError) {
              Log.w(TAG, "Could not allocate screenshot pixels", error)
              fail(ScreenshotFailureKind.MEMORY)
            } catch (error: RuntimeException) {
              Log.w(TAG, "Could not read screenshot pixels", error)
              fail(ScreenshotFailureKind.INTERNAL)
            }
          }

          override fun onFailure(errorCode: Int) {
            val kind = when (errorCode) {
              ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> ScreenshotFailureKind.TOO_SOON
              ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> ScreenshotFailureKind.ACCESS_LOST
              ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> ScreenshotFailureKind.PROTECTED
              ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY,
              ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> ScreenshotFailureKind.DISPLAY_UNAVAILABLE
              else -> ScreenshotFailureKind.INTERNAL
            }
            fail(kind, errorCode)
          }
        }
        if (windowOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
          lastWindowRequest = SystemClock.uptimeMillis()
          Log.d(TAG, "Requesting window screenshot")
          takeScreenshotOfWindow(target.windowId, screenshotExecutor, callback)
        } else {
          lastDisplayRequest = SystemClock.uptimeMillis()
          Log.d(TAG, "Requesting display screenshot")
          takeScreenshot(target.displayId, screenshotExecutor, callback)
        }
      } catch (error: SecurityException) {
        Log.w(TAG, "Screenshot access lost", error)
        fail(ScreenshotFailureKind.ACCESS_LOST)
      } catch (error: RuntimeException) {
        Log.w(TAG, "Could not request screenshot", error)
        fail(ScreenshotFailureKind.INTERNAL)
      }
    }
}
