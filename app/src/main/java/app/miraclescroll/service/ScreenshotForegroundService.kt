package app.miraclescroll.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaActionSound
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.miraclescroll.MainActivity
import app.miraclescroll.R
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.editor.EditorCaptureSource
import app.miraclescroll.editor.text.CaptureTextStore
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.external.ExternalCaptureTriggerActivity
import app.miraclescroll.service.CaptureConnectionRecovery.Step
import app.miraclescroll.service.ScrollAccessibilityService.Binding
import app.miraclescroll.service.ScrollAccessibilityService.ForegroundWindow
import app.miraclescroll.util.CaptureDiagnostics
import app.miraclescroll.util.EditorSessionStore
import app.miraclescroll.util.FinalImageExporter
import app.miraclescroll.util.FrameMotion
import app.miraclescroll.util.ImageStitcherOpenCV
import app.miraclescroll.util.PermissionManager
import app.miraclescroll.util.RecentCaptureStore
import app.miraclescroll.util.SettingsManager
import app.miraclescroll.util.StitchResult
import app.miraclescroll.util.captureLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class ScreenshotForegroundService : Service() {
  private lateinit var overlay: OverlayManager
  private lateinit var countdown: CountdownOverlay
  private var shutter: MediaActionSound? = null
  private var active: Session? = null
  private var captureNotBefore = 0L
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val localeChanged = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      updateNotificationChannel()
      refreshNotification()
    }
  }

  private class Session(val stitcher: ImageStitcherOpenCV, var windowCapture: WindowCapture?) {
    val id = SystemClock.elapsedRealtimeNanos()
    val progress = CaptureProgress()
    val recovery = CaptureConnectionRecovery()
    val lifetime = SupervisorJob().also { job -> job.invokeOnCompletion { stitcher.reset() } }
    val scope = CoroutineScope(Dispatchers.Main.immediate + lifetime)
    var operation: Job? = null
    var afterOperation: (() -> Unit)? = null
    var target: CaptureTarget? = null
    var firstTarget: CaptureTarget? = null
    var source: FrameSource? = null
    var replacement: CaptureTarget? = null
    var settingsPackage: String? = null
    var settingsWindowId: Int? = null
    var problem: Problem? = null
    var exporting = false
    var touchGuard: CaptureTouchGuard? = null
    var panelBounds: Rect? = null
    var inspectingJoin = false
    var addedRows = 0
    var hasMotion = false
    var appendTimeMs = 0L
  }

  private data class FrameSource(val generation: Any, val packageName: String, val fingerprint: ByteArray?)

  private enum class Problem(
    val message: Int,
    val settings: Boolean = false,
    val blocksScroll: Boolean = false
  ) {
    DISABLED(R.string.capture_recovery_disabled, settings = true),
    UNBOUND(R.string.capture_recovery_disconnected, settings = true),
    ACCESS_LOST(R.string.capture_access_lost, settings = true),
    READY_FIRST(R.string.capture_recovery_ready_first),
    READY_NEXT(R.string.capture_recovery_ready_next),
    RETURN_TO_TARGET(R.string.capture_recovery_return),
    SETTINGS_UNVERIFIED(R.string.capture_recovery_settings_window),
    VERIFY_WINDOW(R.string.capture_recovery_verify_window),
    TOO_SOON(R.string.capture_too_soon),
    PROTECTED(R.string.capture_protected),
    BLANK(R.string.capture_blank),
    DISPLAY_MISSING(R.string.capture_display_unavailable),
    DISPLAY_UNSUPPORTED(R.string.capture_multiple_displays, blocksScroll = true),
    WINDOW_CHANGED(R.string.capture_window_changed, blocksScroll = true),
    CAPTURE_FAILED(R.string.capture_failed),
    NO_SCROLL_ROOM(R.string.capture_scroll_unavailable),
    REJECTED(R.string.capture_gesture_rejected),
    INTERRUPTED(R.string.capture_gesture_interrupted),
    UNSETTLED(R.string.capture_scroll_unsettled),
    NO_OVERLAP(R.string.capture_overlap_uncertain),
    NO_MOVEMENT(R.string.capture_no_movement),
    MEMORY(R.string.capture_memory_limit, blocksScroll = true),
    EXPORT_FAILED(R.string.capture_export_failed)
  }

  companion object {
    private const val TAG = "ScreenshotFgService"
    internal const val CHANNEL_ID = "ScreenshotServiceChannel"
    private const val NOTIFICATION_ID = 1
    private const val START_BIND_GRACE_MS = 300L
    private const val CAPTURE_TIMEOUT_MS = 2500L
    private const val MAX_REQUESTS = 3
    private const val WINDOW_UPDATE_MS = 120L
    private const val RECOVERY_WINDOW_CHECKS = 5
    const val ACTION_CAPTURE = "app.miraclescroll.ACTION_CAPTURE"
    const val EXTRA_DISPLAY_ID = "app.miraclescroll.CAPTURE_DISPLAY_ID"
    private const val ACTION_CANCEL = "app.miraclescroll.CANCEL_CAPTURE"
    private const val EXTRA_SESSION_ID = "capture_session_id"
  }

  override fun onCreate() {
    super.onCreate()
    overlay = OverlayManager(this)
    countdown = CountdownOverlay(this)
    shutter = MediaActionSound().apply {
      try {
        load(MediaActionSound.SHUTTER_CLICK)
      } catch (error: RuntimeException) {
        Log.w(TAG, "Could not preload the shutter sound", error)
      }
    }
    updateNotificationChannel()
    ContextCompat.registerReceiver(this, localeChanged, IntentFilter(Intent.ACTION_LOCALE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    serviceScope.launch {
      availability().collect { refreshNotification() }
    }
  }

  private fun updateNotificationChannel() {
    val language = captureLanguage()
    val channel = NotificationChannel(CHANNEL_ID, language.getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
    channel.description = language.getString(R.string.notification_channel_desc)
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startForeground(NOTIFICATION_ID, notification())
    when (intent?.action) {
      ACTION_CAPTURE -> startCapture(intent.getIntExtra(EXTRA_DISPLAY_ID, android.view.Display.DEFAULT_DISPLAY))
      ACTION_CANCEL -> active?.takeIf {
        !it.exporting && it.id == intent.getLongExtra(EXTRA_SESSION_ID, 0)
      }?.let { finish(it, cancelled = true) }
    }
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun notification(): Notification {
    val language = captureLanguage()
    val enabled = PermissionManager.isAccessibilityServiceEnabled(this)
    val connected = ScrollAccessibilityService.connection.value != null
    val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val main = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), immutable)
    val settings = app.miraclescroll.CaptureConsentActivity.intent(this)
    val open = if (!enabled && active == null && settings.resolveActivity(packageManager) != null) {
      PendingIntent.getActivity(this, 2, settings, immutable)
    } else main
    val capture = PendingIntent.getActivity(
      this, 1, Intent(this, app.miraclescroll.external.TrustedCaptureActivity::class.java)
        .setAction(ExternalCaptureTriggerActivity.ACTION_EXTERNAL_CAPTURE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), immutable
    )
    val builder = NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle(language.getString(when {
        !enabled -> R.string.capture_service_off
        !connected -> R.string.capture_service_reconnecting
        else -> R.string.notification_title
      }))
      .setContentText(language.getString(when {
        !enabled -> R.string.capture_service_restore
        !connected -> R.string.capture_recovery_disconnected
        else -> R.string.notification_text
      }))
      .setSmallIcon(android.R.drawable.ic_menu_camera)
      .setContentIntent(open)
      .setOnlyAlertOnce(true)
      .setOngoing(true)
      .addAction(android.R.drawable.ic_menu_camera, language.getString(R.string.notification_action_capture), capture)

    active?.let { session ->
      val cancel = PendingIntent.getService(
        this, session.id.hashCode(), Intent(this, ScreenshotForegroundService::class.java)
          .setAction(ACTION_CANCEL).putExtra(EXTRA_SESSION_ID, session.id), immutable
      )
      builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, language.getString(R.string.overlay_cancel), cancel)
    }
    return builder.build()
  }

  private fun refreshNotification() {
    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
  }

  private fun startCapture(displayId: Int) {
    if (!app.miraclescroll.CaptureConsentActivity.accepted(this)) return
    if (active != null) {
      toast(captureLanguage().getString(R.string.capture_in_progress))
      return
    }
    if (displayId != android.view.Display.DEFAULT_DISPLAY) {
      CaptureDiagnostics.recordError(this, "target_display")
      toast(captureLanguage().getString(R.string.capture_multiple_displays))
      return
    }
    if (!PermissionManager.hasOverlayPermission(this)) {
      CaptureDiagnostics.recordError(this, "overlay_permission")
      toast(captureLanguage().getString(R.string.capture_overlay_permission))
      return
    }

    val session = Session(
      ImageStitcherOpenCV(applicationContext),
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) WindowCapture() else null
    )
    overlay.hide()
    active = session
    refreshNotification()
    observeConnection(session)
    runOperation(session) {
      // A cold-start Accessibility callback can be in flight alongside the capture trigger.
      if (ScrollAccessibilityService.connection.value == null && PermissionManager.isAccessibilityServiceEnabled(this)) {
        withTimeoutOrNull(START_BIND_GRACE_MS) { ScrollAccessibilityService.connection.filterNotNull().first() }
      }
      captureFirst(session, retry = true)
    }
  }

  private suspend fun captureFirst(session: Session, retry: Boolean = false) {
    val initial = accessibilityFor(session, Step.FIRST, retry) ?: return
    // A rejected first frame may already have sampled a different window.
    if (session.windowCapture?.initialized == true) session.windowCapture = WindowCapture()
    session.panelBounds = null
    if (!session.recovery.active) session.firstTarget = null
    overlay.hide()
    if (session.recovery.active) {
      delay(WINDOW_UPDATE_MS)
      session.firstTarget = findTarget(session, initial) ?: run { showPreview(session); return }
    }
    try {
      suspendCancellableCoroutine<Unit> { done ->
        countdown.show(SettingsManager.getCountdownSeconds(this).coerceIn(0, 15)) {
          if (done.isActive && active === session) done.resume(Unit)
        }
      }
    } finally {
      if (active === session) countdown.hide()
    }

    val connected = accessibilityFor(session, Step.FIRST) ?: return
    if (connected !== initial) {
      session.recovery.requireRetry()
      fail(session, Problem.READY_FIRST, "initial_connection_changed")
      return
    }
    overlay.hide()
    delay(WINDOW_UPDATE_MS)
    val expected = findTarget(session, connected) ?: run { showPreview(session); return }
    session.firstTarget = expected
    protectPage(session, connected, expected)
    if (!connected.service.awaitStableBounds(connected, expected)) {
      if (ScrollAccessibilityService.connection.value !== connected) parkCapture(session, Step.FIRST, "initial_connection")
      else fail(session, Problem.CAPTURE_FAILED, "initial_window_unsettled")
      return
    }
    val target = findTarget(session, connected) ?: run { showPreview(session); return }
    if (target.displayId != expected.displayId || target.windowId != expected.windowId) {
      fail(session, Problem.CAPTURE_FAILED, "initial_window_changed")
      return
    }
    session.firstTarget = target
    val first = when (val result = requestFrame(session, connected, target)) {
      is ScreenshotCapture.Frame -> result
      is ScreenshotCapture.Failure -> {
        recordFrameFailure(session, connected, "initial_capture", result)
        showPreview(session)
        return
      }
    }

    try {
      val confirmed = findTarget(session, connected) ?: run {
        showPreview(session)
        return
      }
      if (target.windowId != confirmed.windowId || target.windowBounds != confirmed.windowBounds) {
        fail(session, Problem.CAPTURE_FAILED, "initial_geometry")
        return
      }
      if (append(session, connected, first, confirmed, 0) == FrameDecision.ACCEPTED) {
        session.progress.acceptFirstFrame()
        session.target = confirmed
        session.firstTarget = null
        session.recovery.completed()
        recordAcceptedFrame(session)
        Log.i(TAG, "Initial frame accepted on display ${confirmed.displayId}, window ${confirmed.windowId}")
      }
    } finally {
      first.bitmap.recycle()
    }
    if (session.target != null) advance(session, connected) else showPreview(session)
  }

  private fun protectPage(session: Session, binding: Binding, target: CaptureTarget) {
    val guard = binding.service.touchGuard
    if (session.touchGuard !== guard) session.touchGuard?.clear()
    session.touchGuard = guard
    guard.cover(target)
    overlay.onPanelBoundsChanged = { panel ->
      session.panelBounds = panel
      guard.protectAround(panel, overlay.previewBounds)
    }
  }

  private fun releasePage(session: Session) {
    overlay.onPanelBoundsChanged = null
    session.touchGuard?.clear()
    session.touchGuard = null
  }

  private fun atLimit(session: Session): Boolean {
    val premium = PremiumManager.isPremium.value
    val limit = fragmentLimit(premium)
    return limit != null && session.progress.acceptedFragments >= limit
  }

  /** A tap consumes only the position already prepared for it. A rejected gesture
   * has no pending frame, so Retry attempts the missing movement first. */
  private suspend fun captureNext(session: Session, retry: Boolean = false) {
    session.inspectingJoin = false
    if (atLimit(session) || session.progress.endReached) return showPreview(session)
    val binding = accessibilityFor(session, Step.NEXT, retry) ?: return
    session.touchGuard?.protectAll()
    if (session.windowCapture != null) {
      overlay.showButtonLoading(OverlayManager.OverlayAction.SCROLL)
    } else {
      overlay.hideForCapture()
    }
    delay(WINDOW_UPDATE_MS)
    val target = findTarget(session, binding) ?: return showPreview(session)
    protectPage(session, binding, target)
    session.problem = null
    if (session.progress.pendingDistance == null) return advance(session, binding)

    val result = session.progress.capture { distance ->
      captureScrolledFrame(session, binding, target, distance)
    }
    when (result) {
      FrameDecision.ACCEPTED -> {
        session.recovery.completed()
        recordAcceptedFrame(session)
        Log.i(TAG, "Scrolled frame accepted, fragments=${session.progress.acceptedFragments}")
        advance(session, binding)
      }
      FrameDecision.END_REACHED -> {
        if (!session.progress.endReached) return advance(session, binding)
        Log.i(TAG, "End of page confirmed")
        showPreview(session)
      }
      FrameDecision.RETRY -> {
        if (session.problem == Problem.NO_MOVEMENT) session.progress.retryUnmovedPage()
        showPreview(session)
      }
    }
  }

  /** Never request a screenshot here. The next position belongs to a future tap. */
  private suspend fun advance(session: Session, binding: Binding) {
    val previous = checkNotNull(session.target)
    if (previous.canScrollForward == false) {
      session.progress.confirmBottom()
      Log.i(TAG, "End of page confirmed")
      return showPreview(session)
    }
    if (atLimit(session)) return showPreview(session)
    if (ScrollAccessibilityService.connection.value !== binding) {
      return parkCapture(session, null, "prepare_connection")
    }
    val target = findTarget(session, binding) ?: return showPreview(session)
    if (target.windowBounds != previous.windowBounds || binding.service.foregroundWindow(target.displayId)?.id != target.windowId) {
      return fail(session, Problem.RETURN_TO_TARGET, "prepare_window")
    }
    if (target.canScrollForward == false) {
      session.progress.confirmBottom()
      return showPreview(session)
    }
    // A full-window scroll node can include both translucent bars. Leave the
    // middle quarter available to compare the foreground beneath them.
    val step = SettingsManager.getScrollShiftPercent(this)
    val edgeToEdge = target.hasScrollNode && target.unobstructed == null &&
      target.scrollBounds == target.windowBounds && target.scrollBounds.top == 0
    val stepLimit = when {
      session.hasMotion -> 28
      edgeToEdge -> 38
      else -> step
    }
    val planned = planSwipe(
      target, minOf(step, stepLimit), SettingsManager.getFooterHeightPercent(this),
      resources.displayMetrics.density, SettingsManager.getNoFlingMicroBackPx(this)
    ) ?: return fail(session, Problem.NO_SCROLL_ROOM, "gesture_geometry")
    val panel = session.panelBounds?.takeIf { session.windowCapture != null }
    val viewport = target.unobstructed ?: target.scrollBounds
    val density = resources.displayMetrics.density
    val swipe = planned.avoidTray(panel, viewport, density)
      ?.avoidTray(overlay.previewBounds.takeIf { panel != null }, viewport, density)
      ?: return fail(session, Problem.NO_SCROLL_ROOM, "tray_clearance")

    val guard = binding.service.touchGuard
    protectPage(session, binding, target)
    val outcome = try {
      guard.allowSwipe(swipe)
      delay(WINDOW_UPDATE_MS)
      session.progress.prepare(swipe.expectedShift) {
        binding.service.performScrollDown(
          swipe, target, SettingsManager.getSwipeDuration(this), SettingsManager.getNoFlingHoldMs(this),
          SettingsManager.getNoFlingMicroBackMs(this)
        ) {
          isCaptureAllowed(session, binding, target) && binding.service.foregroundWindow(target.displayId)?.id == target.windowId
        }
      }
    } finally {
      if (active === session) guard.protectAll()
    }
    Log.i(TAG, "Scroll gesture ${outcome.name} on display ${swipe.displayId}, window ${target.windowId}, bounds ${target.scrollBounds}, distance ${swipe.expectedShift}")
    if (binding !== ScrollAccessibilityService.currentBinding()) {
      return parkCapture(session, null, "gesture_connection")
    }
    when (outcome) {
      GestureOutcome.REJECTED -> fail(session, Problem.REJECTED, "gesture_rejected")
      GestureOutcome.INTERRUPTED -> fail(session, Problem.INTERRUPTED, "gesture_interrupted")
      GestureOutcome.COMPLETED -> {
        session.recovery.completed()
        if (binding.service.foregroundWindow(target.displayId)?.id != target.windowId) {
          session.recovery.requireRetry()
          return fail(session, Problem.RETURN_TO_TARGET, "gesture_target")
        }
        showPreview(session)
      }
    }
  }

  private suspend fun captureScrolledFrame(
    session: Session,
    binding: Binding,
    target: CaptureTarget,
    distance: Int
  ): FrameDecision {
    val result = settledFrame(session, binding, target)
    if (result == null) {
      recordProblem(session, Problem.UNSETTLED, "settle")
      return FrameDecision.RETRY
    }
    if (result is ScreenshotCapture.Failure) {
      recordFrameFailure(session, binding, "scrolled_capture", result)
      return FrameDecision.RETRY
    }

    val bitmap = (result as ScreenshotCapture.Frame).bitmap
    try {
      val confirmed = findTarget(session, binding) ?: return FrameDecision.RETRY
      val decision = append(session, binding, result, confirmed, distance,
        readText = target.windowId == confirmed.windowId && target.windowBounds == confirmed.windowBounds)
      if (decision == FrameDecision.ACCEPTED) {
        session.target = confirmed
      }
      return decision
    } finally {
      bitmap.recycle()
    }
  }

  private fun availability() = combine(
    ScrollAccessibilityService.connection,
    configurationChanges()
  ) { binding, _ ->
    binding to PermissionManager.isAccessibilityServiceEnabled(this)
  }.distinctUntilChanged()

  private fun configurationChanges() = callbackFlow {
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
      override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    contentResolver.registerContentObserver(
      Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer
    )
    trySend(Unit)
    awaitClose { contentResolver.unregisterContentObserver(observer) }
  }

  private fun observeConnection(session: Session) {
    session.scope.launch {
      availability().collect { (binding, enabled) ->
        if (!enabled && session.recovery.active) session.recovery.requireRetry()
        // A bind can arrive during a gesture or while its failure preview is rendering.
        // Let that operation publish its pending distance and release the controls first.
        while (true) {
          val operation = session.operation?.takeIf { it.isActive } ?: break
          operation.join()
        }
        if (active !== session || session.afterOperation != null || ScrollAccessibilityService.connection.value !== binding ||
          PermissionManager.isAccessibilityServiceEnabled(this@ScreenshotForegroundService) != enabled
        ) return@collect
        val premium = PremiumManager.isPremium.value
        val limit = fragmentLimit(premium)
        if (session.progress.endReached || (limit != null && session.progress.acceptedFragments >= limit)) return@collect
        if (!enabled || binding == null) {
          val problem = if (enabled) Problem.UNBOUND else Problem.DISABLED
          if (session.recovery.active && session.problem != problem && !(enabled && session.problem == Problem.ACCESS_LOST)) {
            runOperation(session) { fail(session, problem, "accessibility_availability") }
          } else if (!session.recovery.active && session.target != null && !session.progress.endReached &&
            session.problem?.blocksScroll != true) {
            runOperation(session) { parkCapture(session, null, "accessibility_disconnected") }
          }
        } else if (session.recovery.active && ScrollAccessibilityService.currentBinding() === binding) {
          if (session.recovery.afterSettings) rememberSettingsWindow(session, binding)
          if (active !== session || session.afterOperation != null || session.operation?.isActive == true ||
            ScrollAccessibilityService.connection.value !== binding) return@collect
          when (session.recovery.takeOnBind()) {
            Step.FIRST -> runOperation(session) { captureFirst(session) }
            Step.NEXT -> runOperation(session) { captureNext(session) }
            null -> if (session.problem?.settings == true) {
              session.problem = if (session.target == null) Problem.READY_FIRST else Problem.READY_NEXT
              runOperation(session) { showPreview(session) }
            }
          }
        }
      }
    }
  }

  private suspend fun accessibilityFor(session: Session, step: Step?, retry: Boolean = false): Binding? {
    if (PermissionManager.isAccessibilityServiceEnabled(this)) {
      ScrollAccessibilityService.currentBinding(retry)?.let { return it }
    }
    parkCapture(session, step, "accessibility_wait")
    return null
  }

  private suspend fun parkCapture(session: Session, step: Step?, stage: String) {
    markDisconnected(session, step, stage)
    showPreview(session)
  }

  private fun markDisconnected(session: Session, step: Step?, stage: String) {
    val enabled = PermissionManager.isAccessibilityServiceEnabled(this)
    session.recovery.park(step, session.target != null || session.firstTarget != null, enabled)
    val problem = if (enabled) Problem.UNBOUND else Problem.DISABLED
    if (session.problem != problem) recordProblem(session, problem, stage)
  }

  private fun isCaptureAllowed(session: Session, binding: Binding, target: CaptureTarget): Boolean {
    if (active !== session || ScrollAccessibilityService.connection.value !== binding) return false
    if (!session.recovery.active) return true
    val foreground = binding.service.foregroundWindow(target.displayId) ?: return false
    return foreground.id == target.windowId && !ambiguousSettingsWindow(session, foreground)
  }

  private fun ambiguousSettingsWindow(session: Session, foreground: ForegroundWindow?): Boolean =
    foreground != null && session.recovery.afterSettings && foreground.packageName == session.settingsPackage &&
      (session.settingsWindowId == null || session.settingsWindowId == foreground.id)

  private suspend fun rememberSettingsWindow(session: Session, binding: Binding) {
    val original = session.target ?: session.firstTarget ?: return
    val host = session.settingsPackage ?: return
    if (session.settingsWindowId != null) return
    var sharedWindow = false
    repeat(RECOVERY_WINDOW_CHECKS) { attempt ->
      if (active !== session || ScrollAccessibilityService.connection.value !== binding || !session.recovery.afterSettings) return
      val window = binding.service.foregroundWindow(original.displayId)?.takeIf { it.packageName == host }?.id
      if (window != null && window != original.windowId) {
        session.settingsWindowId = window
        return
      }
      if (window == original.windowId) sharedWindow = true
      if (attempt + 1 < RECOVERY_WINDOW_CHECKS) delay(WINDOW_UPDATE_MS)
    }
    if (sharedWindow) session.settingsWindowId = original.windowId
  }

  private suspend fun findTarget(session: Session, binding: Binding): CaptureTarget? {
    val previous = session.target ?: session.firstTarget.takeIf { session.recovery.active }
    val checks = if (previous != null) RECOVERY_WINDOW_CHECKS else 1
    for (attempt in 1..checks) {
      if (ScrollAccessibilityService.connection.value !== binding) {
        markDisconnected(session, if (session.target == null) Step.FIRST else Step.NEXT, "target_connection")
        return null
      }
      val result = binding.service.captureTarget(previous)
      // Android publishes focus separately after we hide or defocus the tray.
      // Only wait for the already selected application to return.
      if (result == TargetLookup.Missing && attempt < checks) {
        delay(WINDOW_UPDATE_MS)
        continue
      }
      if (session.recovery.active) {
        val acceptedBounds = session.target?.windowBounds
        if (result is TargetLookup.Found && (acceptedBounds == null || acceptedBounds == result.target.windowBounds) &&
          isCaptureAllowed(session, binding, result.target)) return result.target
        // Android can briefly focus the disappearing controls. Only a previously identified
        // window is eligible to settle. A different application window is never adopted.
        if (attempt < checks && (result == TargetLookup.Missing || result is TargetLookup.Found)) {
          delay(WINDOW_UPDATE_MS)
          continue
        }
        session.recovery.requireRetry()
        if (session.target == null) {
          // No pixels were accepted. Release the provisional ID and ask the user to choose
          // the screen again. This callback cannot adopt the newly foreground window.
          session.firstTarget = null
          session.problem = Problem.READY_FIRST
          return null
        }
        session.replacement = if (result == TargetLookup.Changed) replacementTarget(session, binding) else null
        val problem = when {
          session.replacement != null -> Problem.VERIFY_WINDOW
          result is TargetLookup.Found && ambiguousSettingsWindow(session, binding.service.foregroundWindow(result.target.displayId)) ->
            Problem.SETTINGS_UNVERIFIED
          else -> Problem.RETURN_TO_TARGET
        }
        recordProblem(session, problem, "recovery_target")
      } else {
        when (result) {
          is TargetLookup.Found -> return result.target
          TargetLookup.Missing -> recordProblem(session, Problem.DISPLAY_MISSING, "target_window")
          TargetLookup.Changed -> recordProblem(session, Problem.WINDOW_CHANGED, "target_window_changed")
          TargetLookup.UnsupportedDisplay -> recordProblem(session, Problem.DISPLAY_UNSUPPORTED, "target_display")
        }
      }
      break
    }
    return null
  }

  /** A fresh Android binding can assign a new window ID. Package and geometry qualify a
   * candidate for explicit pixel verification. They never authorize a gesture. */
  private fun replacementTarget(session: Session, binding: Binding): CaptureTarget? {
    val prior = session.target ?: return null
    val source = session.source ?: return null
    if (source.generation === binding.generation || (session.recovery.afterSettings && source.packageName == session.settingsPackage)) return null
    val foreground = binding.service.foregroundWindow(prior.displayId) ?: return null
    if (foreground.id == prior.windowId || foreground.packageName != source.packageName) return null
    val found = binding.service.captureTarget() as? TargetLookup.Found ?: return null
    return found.target.takeIf { it.windowId == foreground.id && it.displayId == prior.displayId &&
      it.windowBounds == prior.windowBounds && it.scrollBounds == prior.scrollBounds && it.hasScrollNode == prior.hasScrollNode }
  }

  private suspend fun verifyReplacement(session: Session, expected: CaptureTarget) {
    session.recovery.requireRetry()
    session.replacement = null
    if (atLimit(session)) return showPreview(session)
    val binding = accessibilityFor(session, null, retry = true) ?: return
    val source = session.source ?: return fail(session, Problem.RETURN_TO_TARGET, "verify_source")
    if (session.windowCapture != null) overlay.showButtonLoading(OverlayManager.OverlayAction.SCROLL)
    else overlay.hide()
    delay(WINDOW_UPDATE_MS)
    val candidate = replacementTarget(session, binding)?.takeIf { it.windowId == expected.windowId }
      ?: return fail(session, Problem.RETURN_TO_TARGET, "verify_target")
    if (atLimit(session)) return showPreview(session)
    val frame = requestFrame(session, binding, candidate)
    if (frame is ScreenshotCapture.Failure) {
      recordFrameFailure(session, binding, "verify_capture", frame)
      session.recovery.requireRetry()
      showPreview(session)
      return
    }
    val bitmap = (frame as ScreenshotCapture.Frame).bitmap
    try {
      if (binding !== ScrollAccessibilityService.connection.value || replacementTarget(session, binding)?.windowId != candidate.windowId) {
        return fail(session, Problem.RETURN_TO_TARGET, "verify_foreground")
      }
      val same = source.fingerprint?.let { saved ->
        withContext(Dispatchers.Default) { windowFingerprint(bitmap, candidate.scrollBounds)?.contentEquals(saved) == true }
      } == true
      if (same) {
        session.source = source.copy(generation = binding.generation)
      } else {
        if (atLimit(session)) return showPreview(session)
        if (session.progress.pendingDistance == null) return fail(session, Problem.RETURN_TO_TARGET, "verify_pixels")
        val before = session.progress.acceptedFragments
        session.progress.capture { distance ->
          // Only a positive stitch of the existing position supplies evidence for the new ID.
          if (append(session, binding, frame, candidate, distance, readText = false) == FrameDecision.ACCEPTED) {
            FrameDecision.ACCEPTED
          } else FrameDecision.RETRY
        }
        if (before == session.progress.acceptedFragments) return fail(session, Problem.RETURN_TO_TARGET, "verify_overlap")
        recordAcceptedFrame(session)
      }
      session.target = candidate
      session.recovery.completed()
      session.problem = null
      protectPage(session, binding, candidate)
    } finally {
      bitmap.recycle()
    }
    if (session.progress.pendingDistance == null) advance(session, binding) else showPreview(session)
  }

  private suspend fun requestFrame(
    session: Session,
    binding: Binding,
    target: CaptureTarget,
    deadline: Long = Long.MAX_VALUE
  ): ScreenshotCapture {
    val result = requestFromSource(session, binding, target, deadline)
    if (session.windowCapture == null) return result
    if (result is ScreenshotCapture.Frame) {
      if (result.useDisplayForSession) {
        Log.d(TAG, "Using display calibration frame for incompatible window")
        session.windowCapture = null
      }
      return result
    }
    if (result !is ScreenshotCapture.Failure || !result.canSwitchToDisplay()) return result
    // Never retry a protected window or a changed target as a display capture.
    // On an incompatible implementation switch the whole session, including UI.
    Log.d(TAG, "Switching to display capture for this session: ${result.kind}")
    session.windowCapture = null
    overlay.hideForCapture()
    delay(WINDOW_UPDATE_MS)
    if (ScrollAccessibilityService.connection.value !== binding) {
      return ScreenshotCapture.Failure(ScreenshotFailureKind.ACCESS_LOST)
    }
    if (binding.service.foregroundWindow(target.displayId)?.id != target.windowId) {
      return ScreenshotCapture.Failure(ScreenshotFailureKind.TARGET_CHANGED)
    }
    // Keep the scroll position. Give the fallback its own bounded request budget.
    val retryDeadline = maxOf(deadline, SystemClock.uptimeMillis() + CAPTURE_TIMEOUT_MS)
    return requestFromSource(session, binding, target, retryDeadline, verifyWindow = true)
  }

  private suspend fun requestFromSource(
    session: Session,
    binding: Binding,
    target: CaptureTarget,
    deadline: Long,
    verifyWindow: Boolean = false
  ): ScreenshotCapture {
    val interval = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) 1050L else 360L
    repeat(MAX_REQUESTS) { attempt ->
      if (captureNotBefore >= deadline) return ScreenshotCapture.Failure(ScreenshotFailureKind.TOO_SOON)
      delay((captureNotBefore - SystemClock.uptimeMillis()).coerceAtLeast(0))
      val requestTime = SystemClock.uptimeMillis()
      captureNotBefore = requestTime + interval
      var received: Bitmap? = null
      var windowRequestStarted = false
      val result = try {
        withTimeoutOrNull(minOf(CAPTURE_TIMEOUT_MS, deadline - requestTime)) {
          binding.service.captureFrame(target, session.windowCapture) {
            when {
              ScrollAccessibilityService.connection.value !== binding -> ScreenshotFailureKind.ACCESS_LOST
              !isCaptureAllowed(session, binding, target) ||
                ((verifyWindow || session.windowCapture != null) &&
                  binding.service.foregroundWindow(target.displayId)?.id != target.windowId) ->
                ScreenshotFailureKind.TARGET_CHANGED
              else -> {
                windowRequestStarted = session.windowCapture != null
                null
              }
            }
          }.also { received = (it as? ScreenshotCapture.Frame)?.bitmap }
        }?.also { received = null } ?: return ScreenshotCapture.Failure(
          // Waiting for the gesture lock is not a failed request to the window API.
          if (windowRequestStarted) ScreenshotFailureKind.WINDOW_TIMEOUT else ScreenshotFailureKind.TIMED_OUT
        )
      } finally {
        received?.recycle()
      }
      if (result !is ScreenshotCapture.Failure || result.kind != ScreenshotFailureKind.TOO_SOON || attempt == MAX_REQUESTS - 1) {
        return result
      }
      Log.d(TAG, "Screenshot interval rejected request, retrying the same position")
      captureNotBefore = SystemClock.uptimeMillis() + maxOf(interval, 550L + attempt * 550L)
    }
    error("Screenshot request loop exited without a result")
  }

  private suspend fun settledFrame(session: Session, binding: Binding, target: CaptureTarget): ScreenshotCapture? {
    val accessibility = binding.service
    val quiet = SettingsManager.getSettleDelay(this).coerceIn(250, 2000)
    val start = SystemClock.uptimeMillis()
    var deadline = start + quiet + 4200
    var previous: FrameMotion.Sample? = null
    var pendingMotion: FrameMotion? = null
    var samples = 0
    while (samples < 4) {
      while (true) {
        val now = SystemClock.uptimeMillis()
        val lastChange = maxOf(start, accessibility.lastScrollTime(target.windowId))
        val wait = lastChange + quiet - now
        if (now + wait.coerceAtLeast(0) >= deadline) return null
        if (wait <= 0) break
        delay(wait.coerceAtMost(120))
      }
      val frameTime = SystemClock.uptimeMillis()
      val wasWindow = session.windowCapture != null
      val result = requestFrame(session, binding, target, deadline)
      if (result is ScreenshotCapture.Failure) return result
      if (wasWindow && session.windowCapture == null) {
        // Never interpret the change of capture source as document motion.
        previous = null
        pendingMotion = null
        samples = 0
        deadline = SystemClock.uptimeMillis() + 4200
      }
      samples++

      val frame = (result as ScreenshotCapture.Frame).bitmap
      var retained = false
      try {
        val sample = withContext(Dispatchers.Default) { FrameMotion.Sample(frame, target.scrollBounds) }
        val observation = previous?.compare(sample)
        // Require a second local change before classifying a repaint as animation.
        val quietWindow = accessibility.lastScrollTime(target.windowId) <= frameTime
        if (quietWindow && observation != null && (observation.motion == null || pendingMotion != null)) {
          val captured = result.copy(motion = observation.motion?.include(pendingMotion))
          retained = true
          return captured
        }
        pendingMotion = if (quietWindow) observation?.motion else null
        previous = sample
      } finally {
        if (!retained) frame.recycle()
      }
    }
    return null
  }

  /** Hash native pixels in the document interior. Flat screens cannot identify a replacement window. */
  private fun windowFingerprint(bitmap: Bitmap, region: Rect): ByteArray? {
    val bounds = Rect(region)
    if (!bounds.intersect(0, 0, bitmap.width, bitmap.height)) return null
    bounds.inset(bounds.width() / 10, bounds.height() / 8)
    if (bounds.isEmpty) return null
    val digest = MessageDigest.getInstance("SHA-256")
    val row = IntArray(bounds.width())
    val bytes = ByteBuffer.allocate(row.size * Int.SIZE_BYTES)
    val ints = bytes.asIntBuffer()
    val colors = Array(3) { HashSet<Int>() }
    for (y in 0 until bounds.height()) {
      bitmap.getPixels(row, 0, row.size, bounds.left, bounds.top + y, row.size, 1)
      ints.position(0)
      ints.put(row)
      digest.update(bytes.array())
      val band = colors[y * colors.size / bounds.height()]
      if (band.size < 12) {
        for (x in row.indices step 8) {
          band.add(row[x])
          if (band.size >= 12) break
        }
      }
    }
    return if (colors.all { it.size >= 12 }) digest.digest() else null
  }

  private suspend fun append(
    session: Session, binding: Binding, capture: ScreenshotCapture.Frame, target: CaptureTarget, distance: Int,
    readText: Boolean = true
  ): FrameDecision {
    val bitmap = capture.bitmap
    val started = SystemClock.elapsedRealtime()
    val owner = binding.service.foregroundWindow(target.displayId)?.takeIf { it.id == target.windowId }?.packageName
    val textRegions = if (readText && PremiumManager.isPremiumSync() && owner != null && active === session &&
      (session.source == null || session.source?.packageName == owner)) {
      CaptureTextReader.collect(session.scope, binding, owner, target, capture, windowOnly = session.windowCapture != null)
    } else emptyList()
    val body = target.unobstructed?.takeIf { it.left == 0 && it.right == bitmap.width }
    val statusBar = when {
      body != null -> null
      session.windowCapture != null -> session.windowCapture?.statusBarSample
      else -> binding.service.statusBarSample(binding, target, bitmap)
    }
    val source = if (owner == null) null else withContext(Dispatchers.Default) {
      FrameSource(binding.generation, owner, windowFingerprint(bitmap, target.scrollBounds))
    }
    val result = withContext(Dispatchers.Default) {
      session.stitcher.addFrame(bitmap, distance, body ?: target.scrollBounds.takeIf { target.hasScrollNode },
        target.windowBounds, statusBar, panelBoundsKnown = body != null, motion = capture.motion, textRegions = textRegions)
    }
    return when (result) {
      is StitchResult.Accepted -> {
        session.source = source
        session.hasMotion = capture.motion != null
        session.problem = null
        session.addedRows = result.newRows
        session.appendTimeMs = SystemClock.elapsedRealtime() - started
        FrameDecision.ACCEPTED
      }
      StitchResult.EndReached -> {
        // Some scroll views keep advertising forward motion at the bottom.
        // A clipped last step followed by a stationary capture corroborates the end.
        val clippedStep = session.progress.acceptedFragments >= 3 &&
          session.addedRows > 0 && session.addedRows < distance * 9 / 10
        if (target.canScrollForward == true && !clippedStep) {
          recordProblem(session, Problem.NO_MOVEMENT, "scroll_no_movement")
          FrameDecision.RETRY
        } else {
          FrameDecision.END_REACHED
        }
      }
      StitchResult.Uncertain -> {
        recordProblem(session, Problem.NO_OVERLAP, "stitch_overlap")
        FrameDecision.RETRY
      }
      StitchResult.GeometryChanged -> {
        recordProblem(session, Problem.WINDOW_CHANGED, "stitch_geometry")
        FrameDecision.RETRY
      }
      StitchResult.MemoryLimit -> {
        recordProblem(session, Problem.MEMORY, "stitch_memory")
        FrameDecision.RETRY
      }
    }
  }

  private fun recordAcceptedFrame(session: Session) {
    CaptureDiagnostics.recordSuccess(this)
    playShutter()
    Log.i(TAG, "Stitch accepted ${session.addedRows} new rows in ${session.appendTimeMs} ms")
  }

  private fun recordFrameFailure(session: Session, binding: Binding, stage: String, failure: ScreenshotCapture.Failure) {
    val problem = when (failure.kind) {
      ScreenshotFailureKind.ACCESS_LOST -> {
        val deniedWhileBound = ScrollAccessibilityService.connection.value === binding
        ScrollAccessibilityService.accessLost(binding)
        val enabled = PermissionManager.isAccessibilityServiceEnabled(this)
        val step = if (session.target == null) Step.FIRST else Step.NEXT
        session.recovery.park(step, session.target != null || session.firstTarget != null, enabled)
        if (deniedWhileBound) session.recovery.requireRetry()
        if (enabled) Problem.ACCESS_LOST else Problem.DISABLED
      }
      ScreenshotFailureKind.TARGET_CHANGED -> {
        session.recovery.requireRetry()
        Problem.RETURN_TO_TARGET
      }
      ScreenshotFailureKind.TOO_SOON -> Problem.TOO_SOON
      ScreenshotFailureKind.PROTECTED -> Problem.PROTECTED
      ScreenshotFailureKind.BLANK -> Problem.BLANK
      ScreenshotFailureKind.DISPLAY_UNAVAILABLE -> Problem.DISPLAY_MISSING
      ScreenshotFailureKind.INTERNAL, ScreenshotFailureKind.TIMED_OUT,
      ScreenshotFailureKind.WINDOW_TIMEOUT -> Problem.CAPTURE_FAILED
      ScreenshotFailureKind.MEMORY -> Problem.MEMORY
    }
    recordProblem(session, problem, stage, failure.systemCode)
  }

  private suspend fun fail(session: Session, problem: Problem, stage: String) {
    recordProblem(session, problem, stage)
    showPreview(session)
  }

  private fun recordProblem(session: Session, problem: Problem, stage: String, code: Int? = null) {
    session.problem = problem
    CaptureDiagnostics.recordError(this, stage, code)
    Log.w(TAG, "Capture issue ${problem.name} at $stage (system code $code)")
  }

  private suspend fun showPreview(session: Session) {
    if (active !== session) return
    val progress = session.progress
    val hasImage = progress.acceptedFragments > 0
    val premium = PremiumManager.isPremium.value
    val limit = fragmentLimit(premium)
    val limitReached = hasImage && limit != null && progress.acceptedFragments >= limit
    val problem = session.problem
    if (session.recovery.active || problem == Problem.WINDOW_CHANGED || problem == Problem.RETURN_TO_TARGET ||
      problem == Problem.DISPLAY_MISSING || problem == Problem.DISPLAY_UNSUPPORTED
    ) releasePage(session)
    val status = when {
      problem == Problem.MEMORY && !hasImage -> CaptureStatusText(R.string.capture_initial_memory)
      problem != null -> CaptureStatusText(problem.message)
      progress.endReached -> CaptureStatusText(R.string.capture_end_reached)
      limitReached -> CaptureStatusText(R.string.capture_free_limit)
      else -> null
    }
    val scrollLabel = when {
      progress.endReached -> R.string.overlay_ended
      limitReached -> null
      problem == Problem.VERIFY_WINDOW -> R.string.capture_recovery_verify
      problem == Problem.READY_FIRST && session.firstTarget == null -> R.string.capture_recovery_capture_screen
      problem != null || progress.pendingDistance == null || !hasImage -> R.string.capture_retry
      else -> R.string.capture_next_fragment
    }
    val onScroll: (() -> Unit)? = when {
      progress.endReached -> null
      (problem?.blocksScroll == true && (hasImage || problem != Problem.MEMORY)) || limitReached -> null
      else -> ({
        runOperation(session) {
          session.recovery.takeOnBind()
          val candidate = session.replacement
          when {
            problem == Problem.VERIFY_WINDOW && candidate != null -> verifyReplacement(session, candidate)
            hasImage -> captureNext(session, retry = true)
            else -> captureFirst(session, retry = true)
          }
        }
      })
    }
    val info = if (hasImage) session.stitcher.previewInfo() else null
    val thumbnail = if (info != null) {
      try {
        withContext(Dispatchers.Default) { session.stitcher.createThumbnail(256, 1600, watermarked = true) }
      } catch (error: OutOfMemoryError) {
        Log.w(TAG, "Could not allocate preview pixels", error)
        null
      }
    } else null
    val joinPreview = if (session.inspectingJoin && info?.lastJoinY != null) {
      val display = resources.displayMetrics
      val targetHeight = minOf((display.heightPixels * 0.38f).roundToInt(), (300 * display.density).roundToInt())
      try {
        withContext(Dispatchers.Default) {
          session.stitcher.createJoinPreview(display.widthPixels, targetHeight)
        }
      } catch (error: OutOfMemoryError) {
        Log.w(TAG, "Could not allocate join preview", error)
        null
      }
    } else null
    if (active !== session) {
      joinPreview?.recycle()
      return
    }
    val inspecting = session.inspectingJoin && info?.lastJoinY != null
    overlay.show(
      preview = CapturePreviewUi(
        thumbnail = thumbnail, joinPreview = joinPreview, acceptedFragments = progress.acceptedFragments,
        limit = limit, message = status, scrollLabel = scrollLabel,
        savePrimary = hasImage && (limitReached || progress.endReached || problem?.blocksScroll == true),
        expanded = inspecting,
        joinFocusX = if (joinPreview != null && info?.lastJoinX != null) info.lastJoinX - info.sampleLeft(joinPreview.width) else null
      ),
      onScroll = onScroll,
      onSave = { selectRecoveryAction(session) { save(session) } },
      onShare = if (hasImage) ({ selectRecoveryAction(session) { save(session, share = true) } }) else null,
      onEdit = {
        selectRecoveryAction(session) {
          edit(session, info?.lastJoinY.takeIf { inspecting }, info?.lastJoinX.takeIf { inspecting })
        }
      },
      onInspect = if (info?.lastJoinY != null) ({
        runOperation(session) {
          session.recovery.takeOnBind()
          session.inspectingJoin = !inspecting
          showPreview(session)
        }
      }) else null,
      onCancel = { finish(session, cancelled = true) },
      onSettings = if (problem?.settings == true) ({
        selectRecoveryAction(session) { openRecoverySettings(session) }
      }) else null
    )
  }

  private fun openRecoverySettings(session: Session) = runOperation(session) {
    session.recovery.requireRetry()
    // Keep the tapped overlay visible for the user-initiated activity launch.
    val hasAcceptedFrame = session.target != null
    releasePage(session)
    val settings = PermissionManager.openAccessibilitySettings(this, requireKnownHandler = hasAcceptedFrame) ?: return@runOperation
    session.recovery.openingSettings()
    session.settingsPackage = settings.packageName
    session.settingsWindowId = null
    if (!hasAcceptedFrame) {
      finish(session)
      toast(captureLanguage().getString(R.string.capture_recovery_restart))
    } else {
      session.problem = Problem.RETURN_TO_TARGET
      showPreview(session)
      ScrollAccessibilityService.connection.value?.let { rememberSettingsWindow(session, it) }
    }
  }

  private fun save(session: Session, share: Boolean = false, automatic: Boolean = false) = runOperation(session) {
    session.recovery.takeOnBind()
    session.exporting = true
    overlay.showButtonLoading(OverlayManager.OverlayAction.SAVE)
    try {
      val result = withContext(Dispatchers.IO) {
        var regions = emptyList<TextRegion>()
        val bitmap = session.stitcher.renderExport(watermarked = true,
          onText = if (share) null else { captured -> regions = captured }) ?: return@withContext null
        val exported = try {
          val context = currentCoroutineContext()
          if (share) FinalImageExporter.shareOptions(this@ScreenshotForegroundService, bitmap) {
            context.ensureActive()
          } else FinalImageExporter.export(
            this@ScreenshotForegroundService, bitmap,
            applyWatermark = false,
            checkActive = { context.ensureActive() }
          )
        } finally {
          bitmap.recycle()
        }
        if (exported is FinalImageExporter.Result.Saved && regions.isNotEmpty()) {
          val saved = exported.capture
          CaptureTextStore.save(this@ScreenshotForegroundService, saved.uri, saved.width, saved.height, regions) { PremiumManager.isPremiumSync() }
        }
        exported
      }
      when (result) {
        is FinalImageExporter.Result.Saved -> {
          finish(session)
          if (automatic) return@runOperation
          try {
            overlay.showSaved {
              if (!RecentCaptureStore.open(this, result.capture)) toast(captureLanguage().getString(R.string.export_open_failed))
            }
          } catch (error: RuntimeException) {
            Log.w(TAG, "Could not show the saved image action", error)
            toast(captureLanguage().getString(R.string.msg_screenshot_saved))
          }
        }
        FinalImageExporter.Result.Shared -> finish(session)
        is FinalImageExporter.Result.Error -> {
          toast(result.message)
          fail(session, Problem.EXPORT_FAILED, "save")
        }
        null -> fail(session, Problem.EXPORT_FAILED, "compose")
      }
    } finally {
      session.exporting = false
    }
  }

  private fun edit(session: Session, focusRow: Int?, focusColumn: Int?) = runOperation(session) {
    session.recovery.takeOnBind()
    session.exporting = true
    overlay.showButtonLoading(OverlayManager.OverlayAction.EDIT)
    try {
      val handoff = try {
        withContext(Dispatchers.IO) {
          var regions = emptyList<TextRegion>()
          val bitmap = session.stitcher.renderExport(watermarked = false) { regions = it } ?: return@withContext null
          val width = bitmap.width
          val height = bitmap.height
          val file = try {
            EditorSessionStore.writeEditableSource(this@ScreenshotForegroundService, bitmap)
          } finally {
            bitmap.recycle()
          }
          val draft = requireNotNull(EditorCaptureSource.fromHandoff(this@ScreenshotForegroundService, file))
          var retained = false
          try {
            if (regions.isNotEmpty()) {
              CaptureTextStore.save(this@ScreenshotForegroundService, file, width, height, regions) {
                PremiumManager.isPremiumSync()
              }
            }
            currentCoroutineContext().ensureActive()
            val intent = draft.prepareEditorIntent(this@ScreenshotForegroundService, focusRow, focusColumn)
            retained = true
            draft to intent
          } finally {
            if (!retained) draft.remove()
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        Log.w(TAG, "Could not retain editor handoff", error)
        fail(session, Problem.EXPORT_FAILED, "retain_edit")
        return@runOperation
      }
      if (handoff == null) {
        fail(session, Problem.EXPORT_FAILED, "compose_edit")
        return@runOperation
      }
      val (source, intent) = handoff
      try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      } catch (error: RuntimeException) {
        Log.w(TAG, "Could not launch editor", error)
        withContext(Dispatchers.IO) { source.remove() }
        fail(session, Problem.EXPORT_FAILED, "launch_edit")
        return@runOperation
      }
      // Android can accept the launch without displaying the activity. Keep the retained
      // screenshot discoverable from Home until the editor saves or discards it.
      finish(session)
    } finally {
      session.exporting = false
    }
  }

  private fun selectRecoveryAction(session: Session, action: () -> Unit) {
    if (active !== session || session.exporting || session.afterOperation != null) return
    if (session.recovery.active) {
      // A user can tap the existing controls while a replacement thumbnail is being rendered.
      session.recovery.requireRetry()
      if (session.operation?.isActive == true) {
        session.afterOperation = action
        return
      }
    }
    action()
  }

  private fun runOperation(session: Session, operation: suspend () -> Unit) {
    if (active !== session || session.operation?.isActive == true) return
    overlay.stopTimeout()
    val job = session.scope.launch(start = CoroutineStart.LAZY) {
      try {
        operation()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: OutOfMemoryError) {
        Log.w(TAG, "Not enough memory for capture operation", error)
        recover(session, Problem.MEMORY, "operation_memory")
      } catch (error: Exception) {
        Log.e(TAG, "Capture operation failed", error)
        recover(session, Problem.CAPTURE_FAILED, "operation")
      }
    }
    session.operation = job
    job.invokeOnCompletion {
      if (active === session && session.operation === job) {
        val selected = session.afterOperation
        session.afterOperation = null
        if (selected != null) {
          selected()
        } else if (session.progress.acceptedFragments > 0 && session.problem != Problem.EXPORT_FAILED) {
          overlay.startTimeout(SettingsManager.getAutoSaveSeconds(this)) {
            if (active === session && session.operation === job) save(session, automatic = true)
          }
        }
      }
    }
    job.start()
  }

  private suspend fun recover(session: Session, problem: Problem, stage: String) {
    if (active !== session) return
    try {
      fail(session, problem, stage)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      Log.w(TAG, "Could not show capture controls", error)
      toast(captureLanguage().getString(problem.message))
      finish(session)
    }
  }

  private fun playShutter() {
    try {
      shutter?.play(MediaActionSound.SHUTTER_CLICK)
    } catch (error: RuntimeException) {
      Log.w(TAG, "Could not play shutter sound", error)
    }
  }

  private fun toast(message: String) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
  }

  private fun finish(session: Session, cancelled: Boolean = false, updateNotification: Boolean = true) {
    if (active !== session) return
    if (cancelled) CaptureDiagnostics.recordCancel(this)
    active = null
    releasePage(session)
    session.afterOperation = null
    session.recovery.completed()
    countdown.hide()
    try {
      overlay.hide()
    } finally {
      session.lifetime.cancel()
    }
    if (cancelled) {
      toast(captureLanguage().getString(R.string.msg_screenshot_cancelled))
    }
    if (updateNotification) refreshNotification()
  }

  override fun onDestroy() {
    serviceScope.cancel()
    unregisterReceiver(localeChanged)
    active?.let { finish(it, updateNotification = false) }
    overlay.hide()
    shutter?.release()
    shutter = null
    super.onDestroy()
  }
}
