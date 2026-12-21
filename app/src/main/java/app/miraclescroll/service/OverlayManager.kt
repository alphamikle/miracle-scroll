package app.miraclescroll.service

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnPreDraw
import androidx.core.animation.doOnEnd
import com.google.android.material.R.attr as MaterialAttr
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import app.miraclescroll.R
import app.miraclescroll.util.captureLocales
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal data class CaptureStatusText(@StringRes val label: Int, val count: Int? = null) {
  fun resolve(context: Context): String =
    if (count == null) context.getString(label) else context.getString(label, count)
}

/**
 * The thumbnail is borrowed from the stitcher's cache.
 * show() takes ownership of the native-resolution join sample centered on the accepted boundary.
 * The producer must not mutate or recycle that sample after handoff. Displayed pixels are
 * released by the runtime when both the UI and RenderThread are finished with them.
 */
internal data class CapturePreviewUi(
  val thumbnail: Bitmap?,
  val joinPreview: Bitmap?,
  val acceptedFragments: Int,
  val limit: Int?,
  val message: CaptureStatusText?,
  val scrollLabel: Int?,
  val savePrimary: Boolean,
  val expanded: Boolean,
  val joinFocusX: Int? = null
)

internal class OverlayManager(private val context: Context) {
  var onPanelBoundsChanged: ((Rect) -> Unit)? = null
  private val windowContext by lazy {
    val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    context.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
  }
  private var tray: CaptureTray? = null
  private var placement = TrayPlacement()
  private var movingTray = false
  private var dismissingForCapture = false
  private val handler = Handler(Looper.getMainLooper())
  private val dismissSaved = Runnable { dismissWithMotion() }
  private var overlayView: OverlaySurface? = null
  private val previewWindow by lazy {
    CapturePreviewWindow(windowContext) { touching -> overlayView?.previewInteraction(touching) }
  }
  val previewBounds: Rect get() = previewWindow.bounds
  private var timeout: CaptureTimeout? = null
  private val controls = mutableMapOf<Int, View>()
  private val saveButton get() = controls[OverlayAction.SAVE.key] as? SaveProgressButton
  private var loading: OverlayAction? = null
  private var scrollSpinner: Drawable? = null
  private var lastAccepted = 0
  private var lastMessage: CaptureStatusText? = null
  private var hidingForCapture = false

  enum class OverlayAction(val key: Int) {
    SCROLL(R.string.flow_next), EDIT(R.string.flow_edit), SAVE(R.string.flow_save),
    CANCEL(R.string.flow_cancel), SETTINGS(R.string.flow_settings)
  }

  private enum class Weight { PRIMARY, SECONDARY, PLAIN }

  fun show(
    preview: CapturePreviewUi,
    onScroll: (() -> Unit)?,
    onSave: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    onInspect: (() -> Unit)?,
    onCancel: () -> Unit,
    onSettings: (() -> Unit)? = null
  ) {
    val hasImage = preview.acceptedFragments > 0
    val hasJoin = preview.acceptedFragments >= 2
    val expanded = hasJoin && preview.expanded
    val ui = preview.copy(thumbnail = preview.thumbnail.displayCopy())
    val limitReached = ui.limit != null && ui.acceptedFragments >= ui.limit
    val savePrimary = ui.savePrimary || limitReached || ui.scrollLabel == R.string.overlay_ended
    placement.movable = hasImage
    if (ui.scrollLabel != null || onSave != null) hidingForCapture = false

    var thumbnail: View? = null
    var countLabel: TextView? = null
    var messageLabel: TextView? = null
    display(R.string.flow_capture_controls, if (expanded) onInspect else null) { theme ->
      fun captureButton(resource: Int): MaterialButton {
        val title = when (resource) {
          R.string.overlay_scroll_down -> R.string.flow_next
          R.string.capture_retry -> R.string.flow_retry
          R.string.overlay_ended -> R.string.flow_ended
          else -> resource
        }
        val next = onScroll?.takeUnless { limitReached }?.let { scroll ->
          {
            hidingForCapture = true
            scroll()
          }
        }
        return button(theme, title, OverlayAction.SCROLL.key,
          if (savePrimary) Weight.SECONDARY else Weight.PRIMARY, next)
      }
      fun saveButton() = button(theme, R.string.flow_save, OverlayAction.SAVE.key,
        if (savePrimary) Weight.PRIMARY else Weight.SECONDARY, onSave)

      thumbnail = ui.thumbnail?.let { overview(theme, it, expanded, onInspect?.takeIf { hasJoin }) }
      previewWindow.bind(thumbnail, ui.thumbnail)
      column(theme).apply {
        if (expanded) {
          val detail = joinDetail(theme, ui.joinPreview, ui.joinFocusX, onInspect)
          addView(detail, rowParams(theme, top = 0))
          detail.alpha = 0f
          detail.animate().alpha(1f).setDuration(180).start()
        }
        ui.message?.resolve(theme)?.let {
          val message = label(theme, it, 14f)
          message.setPadding(theme.overlayDp(9), 0, theme.overlayDp(9), theme.overlayDp(6))
          messageLabel = message
          addView(message, rowParams(theme, top = 0))
        }
        val actions = OverlayActionRows(theme)
        if (hasImage) {
          val count = label(theme, ui.acceptedFragments.toString(), 15f).apply {
            gravity = Gravity.CENTER
            minWidth = theme.overlayDp(32)
            minHeight = theme.overlayDp(48)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            contentDescription = countText(theme, ui)
            tooltipText = contentDescription
            setOnLongClickListener { tray?.switchEdge(); true }
            val move = if (placement.top) R.string.tray_to_bottom else R.string.tray_to_top
            androidx.core.view.ViewCompat.replaceAccessibilityAction(this,
              androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
              context.getText(move)) { view, _ -> view.performLongClick() }
          }
          countLabel = count
          actions.addView(count)
        }
        ui.scrollLabel?.let { resource ->
          val icon = when (resource) {
            R.string.overlay_ended -> R.drawable.editor_check
            R.string.capture_retry -> R.drawable.bls_retry
            else -> R.drawable.bls_capture
          }
          actions.addView(captureButton(resource).asTool(icon))
        }
        if (hasImage) {
          actions.addView(button(theme, if (expanded) R.string.flow_crop else R.string.flow_edit,
            OverlayAction.EDIT.key, Weight.PLAIN, onEdit).asTool(R.drawable.bls_crop))
          if (onShare != null) actions.addView(button(theme, R.string.flow_share, R.string.flow_share,
            Weight.PLAIN, onShare).asTool(R.drawable.flow_share_24))
          actions.addView(saveButton().asTool(R.drawable.bls_save))
        }
        if (onSettings != null) {
          actions.addView(button(theme, R.string.flow_settings, OverlayAction.SETTINGS.key, Weight.SECONDARY, onSettings))
        }
        actions.addView(button(theme, R.string.flow_cancel, OverlayAction.CANCEL.key, Weight.PLAIN) {
          hidingForCapture = false
          onCancel()
        }.asTool(R.drawable.ic_close_24))
        addView(actions, rowParams(theme, top = if (expanded) 6 else 0))
      }
    }

    val accepted = hasImage && ui.acceptedFragments != lastAccepted
    if (lastAccepted > 0 && ui.acceptedFragments > lastAccepted) {
      animateFragment(thumbnail, countLabel)
    }
    val statusChanged = ui.message != null && ui.message != lastMessage
    lastAccepted = ui.acceptedFragments
    lastMessage = ui.message
    val liveLabel = when {
      statusChanged -> messageLabel
      accepted -> countLabel
      else -> null
    }
    liveLabel?.let { label ->
      if (accepted && statusChanged) {
        label.contentDescription = label.context.getString(R.string.flow_count_status, countText(label.context, ui), label.text)
      }
      // Enabling the live region on the attached label emits one content change.
      label.doOnPreDraw {
        label.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
      }
    }
  }

  fun showSaved(onOpen: () -> Unit) {
    stopTimeout()
    previewWindow.hide()
    placement = TrayPlacement()
    hidingForCapture = false
    lastAccepted = 0
    lastMessage = null
    display(R.string.flow_saved, ::dismissWithMotion) { theme ->
      OverlayActionRows(theme).apply {
        addView(label(theme, theme.getText(R.string.flow_saved), 16f))
        addView(button(theme, R.string.flow_open, R.string.flow_open, Weight.PRIMARY) {
          val open = controls[R.string.flow_open]
          try {
            // Android 15 requires a visible overlay for this background activity launch.
            onOpen()
          } finally {
            if (controls[R.string.flow_open] === open) hide()
          }
        })
        addView(iconButton(theme, R.string.flow_dismiss, R.drawable.ic_close_24, ::dismissWithMotion))
      }
    }
    val accessibility = windowContext.getSystemService(AccessibilityManager::class.java)
    val timeout = accessibility.getRecommendedTimeoutMillis(6000,
      AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_ICONS or
        AccessibilityManager.FLAG_CONTENT_CONTROLS)
    handler.postDelayed(dismissSaved, timeout.toLong())
  }

  private fun display(title: Int, onBack: (() -> Unit)?, build: (Context) -> View) {
    handler.removeCallbacks(dismissSaved)
    loading = null
    val surface = overlayView ?: OverlaySurface(windowContext)
    surface.onBack = onBack
    surface.refreshContent = {
      val keyboardFocus = controls.entries.firstOrNull { it.value.isFocused }?.key
      val readerFocus = controls.entries.firstOrNull { it.value.isAccessibilityFocused }?.key
      clearControls()
      val theme = themedWindow()
      val pad = theme.overlayDp(if (placement.movable) 7 else 12)
      surface.gripColor = if (placement.movable) {
        ColorUtils.setAlphaComponent(theme.color(MaterialAttr.colorOnSurface), 85)
      } else 0
      surface.setPadding(pad, theme.overlayDp(if (placement.movable) 12 else 10), pad, pad)
      surface.removeAllViews()
      surface.addView(build(theme))
      saveButton?.timeout = timeout
      surface.accessibilityPaneTitle = theme.getText(title)
      tray?.updatePanel()
      loading?.let(::showButtonLoading)
      keyboardFocus?.let { controls[it]?.requestFocus() }
      readerFocus?.let { key ->
        controls[key]?.let { replacement ->
          replacement.doOnPreDraw {
            replacement.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
          }
        }
      }
    }
    surface.refreshContent?.invoke()
    if (overlayView == null) {
      surface.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> reportPanelBounds(view) }
      val dialog = CaptureTray(windowContext, surface, placement) { moving ->
        movingTray = moving
        if (moving) {
          // Block the entire page until the new window coordinates are committed.
          onPanelBoundsChanged?.invoke(Rect())
        } else {
          surface.doOnPreDraw(::reportPanelBounds)
          surface.invalidate()
        }
      }
      dialog.updatePanel()
      dialog.show()
      overlayView = surface
      tray = dialog
      dialog.appear()
    } else {
      // A configuration refresh alone must leave an in-flight capture non-interactive.
      tray?.setCapturing(false)
    }
    surface.doOnPreDraw(::reportPanelBounds)
  }

  private fun reportPanelBounds(view: View) {
    val update = onPanelBoundsChanged
    if (view !== overlayView || dismissingForCapture || movingTray || loading != null) return
    // Subtract the animated decor transform to get the fixed input window's origin.
    val location = IntArray(2)
    val local = IntArray(2)
    view.getLocationOnScreen(location)
    view.getLocationInWindow(local)
    val left = location[0] - local[0]
    val top = location[1] - local[1]
    val panel = Rect(left, top, left + view.rootView.width, top + view.rootView.height)
    previewWindow.position(panel, placement.top)
    update?.invoke(panel)
  }

  private fun themedWindow(): Context {
    // Service and overlay contexts can both receive the display's system locales.
    return ContextThemeWrapper(windowContext, R.style.Theme_MiracleScroll).apply {
      applyOverrideConfiguration(Configuration().apply { setLocales(context.captureLocales()) })
    }
  }

  private fun MaterialButton.asTool(icon: Int) = apply {
    contentDescription = text
    tooltipText = text
    text = ""
    setPadding(0, 0, 0, 0)
    foreground = centered(context, icon, currentTextColor)
  }

  private fun centered(theme: Context, icon: Int, color: Int): Drawable =
    LayerDrawable(arrayOf(requireNotNull(theme.getDrawable(icon)).mutate().apply { setTint(color) })).apply {
      setLayerSize(0, theme.overlayDp(24), theme.overlayDp(24))
      setLayerGravity(0, Gravity.CENTER)
    }

  private fun animateFragment(thumbnail: View?, count: View?) {
    val target = count ?: return
    target.doOnPreDraw {
      if (!target.isAttachedToWindow) return@doOnPreDraw
      target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
      if (!ValueAnimator.areAnimatorsEnabled()) return@doOnPreDraw
      ObjectAnimator.ofPropertyValuesHolder(
        target, PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, target.context.overlayDp(5).toFloat(), 0f),
        PropertyValuesHolder.ofFloat(View.ALPHA, .35f, 1f)
      ).setDuration(190).start()
      thumbnail?.let { tile ->
        val scale = floatArrayOf(.94f, 1f)
        ObjectAnimator.ofPropertyValuesHolder(
          tile, PropertyValuesHolder.ofFloat(View.SCALE_X, *scale),
          PropertyValuesHolder.ofFloat(View.SCALE_Y, *scale)
        ).setDuration(300).start()
        // The preview is measured in a separate window. Never install a zero-sized clip.
        tile.doOnPreDraw {
          val image = (tile as FrameLayout).getChildAt(0)
          if (image.width > 0 && image.height > 0) {
            ObjectAnimator.ofObject(
              image, "clipBounds", android.animation.RectEvaluator(),
              Rect(0, 0, image.width, image.height * 2 / 3), Rect(0, 0, image.width, image.height)
            ).apply {
              duration = 210
              doOnEnd { image.clipBounds = null }
              start()
            }
          }
        }
      }
    }
  }

  private fun overview(theme: Context, thumbnail: Bitmap?, expanded: Boolean, inspect: (() -> Unit)?): View {
    val holder = FrameLayout(theme).apply {
      background = GradientDrawable().apply {
        setColor(ColorUtils.setAlphaComponent(theme.color(MaterialAttr.colorOnSurface), 18))
        cornerRadius = theme.overlayDp(15).toFloat()
      }
      clipToOutline = true
    }
    holder.addView(ImageView(theme).apply {
      contentDescription = theme.getText(R.string.flow_overview)
      scaleType = ImageView.ScaleType.FIT_CENTER
      setImageBitmap(thumbnail)
      if (inspect != null) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER).apply {
      val pad = theme.overlayDp(4)
      setMargins(pad, pad, pad, pad)
    })
    if (inspect != null) {
      controls[R.string.flow_inspect_join] = holder
      holder.contentDescription = theme.getText(if (expanded) R.string.flow_collapse_join else R.string.flow_inspect_join)
      holder.tooltipText = holder.contentDescription
      holder.foreground = ripple(theme.color(MaterialAttr.colorPrimary))
      holder.listen(inspect)
      holder.accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.className = Button::class.java.name
        }
      }
    }
    return holder
  }

  private fun joinDetail(theme: Context, bitmap: Bitmap?, focusX: Int?, close: (() -> Unit)?): View {
    if (bitmap == null) return label(theme, theme.getText(R.string.flow_join_unavailable), 14f)
    val available = (theme.resources.configuration.screenHeightDp / 4).coerceIn(48, 220)
    return FrameLayout(theme).apply {
      background = GradientDrawable().apply {
        setColor(theme.color(MaterialAttr.colorSurfaceContainerHighest))
        cornerRadius = theme.overlayDp(16).toFloat()
      }
      clipToOutline = true
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      if (close != null) setOnClickListener { close() }
      addView(JoinSampleView(theme).apply {
        sample = bitmap
        focusXInSample = focusX
      }, FrameLayout.LayoutParams(MATCH_PARENT, bitmap.height.coerceIn(theme.overlayDp(48), theme.overlayDp(available))))
    }
  }

  private fun countText(theme: Context, ui: CapturePreviewUi): String =
    if (ui.limit != null) theme.getString(R.string.flow_count_of, ui.acceptedFragments, ui.limit)
    else theme.resources.getQuantityString(R.plurals.flow_count, ui.acceptedFragments, ui.acceptedFragments)

  private fun dismissWithMotion() {
    val current = tray ?: return
    current.disappear { if (tray === current) hide() }
  }

  suspend fun hideForCapture() {
    val current = tray ?: return
    dismissingForCapture = true
    stopTimeout()
    // A detached window can miss the animator callback. Removal still has to
    // complete before the service checks focus and requests display pixels.
    withTimeoutOrNull(200L) {
      suspendCancellableCoroutine { done ->
        current.disappear { if (done.isActive) done.resume(Unit) }
      }
    }
    if (tray === current) hide()
  }

  private fun View.pressMotion() {
    fun scale(to: Float, duration: Long) = ObjectAnimator.ofPropertyValuesHolder(
      this, PropertyValuesHolder.ofFloat(View.SCALE_X, to), PropertyValuesHolder.ofFloat(View.SCALE_Y, to)
    ).apply { this.duration = duration }
    stateListAnimator = StateListAnimator().apply {
      addState(intArrayOf(android.R.attr.state_pressed), scale(.94f, 80))
      addState(intArrayOf(), scale(1f, 170))
    }
  }

  private fun button(theme: Context, label: Int, key: Int, weight: Weight, action: (() -> Unit)?): MaterialButton {
    val primary = weight == Weight.PRIMARY
    val foreground = theme.color(when (weight) {
      Weight.PRIMARY -> MaterialAttr.colorOnPrimary
      Weight.SECONDARY -> MaterialAttr.colorOnSurface
      Weight.PLAIN -> MaterialAttr.colorOnSurfaceVariant
    })
    val fill = when (weight) {
      Weight.PRIMARY -> theme.color(MaterialAttr.colorPrimary)
      Weight.SECONDARY -> {
        val dark = ColorUtils.calculateLuminance(theme.color(MaterialAttr.colorSurface)) < .4
        ColorUtils.setAlphaComponent(Color.WHITE, if (dark) 33 else 148)
      }
      Weight.PLAIN -> Color.TRANSPARENT
    }
    val disabled = theme.color(MaterialAttr.colorOnSurface)
    val button = if (key == OverlayAction.SAVE.key) {
      val progress = if (primary) ColorUtils.setAlphaComponent(foreground, 24)
        else ColorUtils.setAlphaComponent(theme.color(MaterialAttr.colorPrimary), 54)
      SaveProgressButton(theme, progress)
    } else MaterialButton(theme)
    return button.apply {
      controls[key] = this
      text = theme.getText(label)
      isAllCaps = false
      setSingleLine(false)
      maxLines = Int.MAX_VALUE
      ellipsize = null
      textSize = 14f
      letterSpacing = 0f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      minWidth = theme.overlayDp(48)
      minimumWidth = minWidth
      minHeight = theme.overlayDp(48)
      minimumHeight = minHeight
      insetTop = 0
      insetBottom = 0
      cornerRadius = theme.overlayDp(24)
      setPadding(theme.overlayDp(8), theme.overlayDp(6), theme.overlayDp(8), theme.overlayDp(6))
      stateListAnimator = null
      elevation = 0f
      backgroundTintList = enabledColors(fill, if (primary) ColorUtils.setAlphaComponent(disabled, 28) else fill)
      setTextColor(enabledColors(foreground, ColorUtils.setAlphaComponent(disabled, 130)))
      if (weight != Weight.PLAIN) {
        strokeWidth = theme.overlayDp(1)
        strokeColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(Color.WHITE, if (primary) 45 else 60))
      }
      rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(foreground, 36))
      listen(action)
    }
  }

  private fun iconButton(theme: Context, label: Int, image: Int, action: () -> Unit) = ImageButton(theme).apply {
    controls[label] = this
    contentDescription = theme.getText(label)
    tooltipText = contentDescription
    scaleType = ImageView.ScaleType.CENTER
    setImageResource(image)
    minimumWidth = theme.overlayDp(48)
    minimumHeight = theme.overlayDp(48)
    setPadding(0, 0, 0, 0)
    val color = theme.color(MaterialAttr.colorOnSurface)
    background = RippleDrawable(
      ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, 35)),
      GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ColorUtils.setAlphaComponent(theme.color(MaterialAttr.colorPrimary), 29))
      }, null
    )
    imageTintList = ColorStateList.valueOf(theme.color(MaterialAttr.colorPrimary))
    listen(action)
  }

  private fun View.listen(action: (() -> Unit)?) {
    isEnabled = action != null
    if (action != null) {
      isFocusable = true
      pressMotion()
      setOnClickListener {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        action()
      }
    }
  }

  fun showButtonLoading(action: OverlayAction) {
    if (action == OverlayAction.SCROLL) {
      hidingForCapture = false
      stopTimeout()
      tray?.setCapturing(true)
      if (scrollSpinner != null) return
    }
    val button = controls[action.key] as? MaterialButton ?: return
    val tint = button.currentTextColor
    val background = button.backgroundTintList?.defaultColor
    loading = action
    overlayView?.onBack = null
    controls.values.forEach { it.isEnabled = false }
    val drawable = ProgressBar(button.context, null, android.R.attr.progressBarStyleSmall).indeterminateDrawable.mutate()
    drawable.setTint(tint)
    if (action == OverlayAction.SCROLL || button.text.isEmpty()) {
      // Keep the original label for measurement and accessibility.
      scrollSpinner = drawable
      if (background != null) button.backgroundTintList = ColorStateList.valueOf(background)
      button.setTextColor(Color.TRANSPARENT)
      button.foreground = LayerDrawable(arrayOf(drawable)).apply {
        val size = button.context.overlayDp(20)
        setLayerSize(0, size, size)
        setLayerGravity(0, Gravity.CENTER)
      }
    } else {
      button.icon = drawable
      button.iconTint = null
      button.iconSize = button.context.overlayDp(20)
    }
    button.stateDescription = button.context.getText(R.string.flow_working)
    (drawable as? Animatable)?.start()
  }

  private fun clearControls() {
    saveButton?.timeout = null
    (scrollSpinner as? Animatable)?.stop()
    scrollSpinner = null
    controls.values.filterIsInstance<MaterialButton>().forEach { (it.icon as? Animatable)?.stop() }
    controls.clear()
  }

  fun startTimeout(seconds: Int, onTimeout: () -> Unit) {
    val surface = overlayView ?: return
    stopTimeout()
    val timer = CaptureTimeout(handler, (seconds * 1000L).coerceAtLeast(1L)) {
      stopTimeout()
      onTimeout()
    }
    timeout = timer
    surface.keepScreenOn = true
    surface.onInteraction = { touching ->
      timer.setInteracting(touching)
      saveButton?.invalidate()
    }
    timer.setInteracting(surface.touching)
    saveButton?.timeout = timer
  }

  fun stopTimeout() {
    overlayView?.onInteraction = null
    overlayView?.keepScreenOn = false
    timeout?.stop()
    timeout = null
    saveButton?.timeout = null
  }

  fun hide() {
    if (!dismissingForCapture) placement = TrayPlacement()
    movingTray = false
    previewWindow.hide()
    dismissingForCapture = false
    stopTimeout()
    handler.removeCallbacks(dismissSaved)
    if (!hidingForCapture) lastAccepted = 0
    hidingForCapture = false
    lastMessage = null
    loading = null
    clearControls()
    val surface = overlayView ?: return
    overlayView = null
    surface.refreshContent = null
    surface.onBack = null
    tray?.dismiss()
    tray = null
  }

  private fun column(theme: Context) = LinearLayout(theme).apply { orientation = LinearLayout.VERTICAL }
  private fun rowParams(theme: Context, top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
    topMargin = theme.overlayDp(top)
  }
  private fun label(theme: Context, value: CharSequence, size: Float) = TextView(theme).apply {
    text = value
    textSize = size
    setTextColor(theme.color(MaterialAttr.colorOnSurface))
  }
  private fun Context.color(attr: Int) = MaterialColors.getColor(this, attr, "OverlayManager")
  private fun enabledColors(enabled: Int, disabled: Int) = ColorStateList(
    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(disabled, enabled)
  )
  private fun ripple(color: Int) = RippleDrawable(
    ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, 36)), null,
    GradientDrawable().apply {
      setColor(color)
      cornerRadius = windowContext.overlayDp(12).toFloat()
    }
  )
}

private fun Bitmap?.displayCopy(): Bitmap? {
  if (this == null || isRecycled) return null
  return try {
    copy(Bitmap.Config.ARGB_8888, false)
  } catch (error: OutOfMemoryError) {
    Log.w("OverlayManager", "Could not allocate display pixels", error)
    null
  }
}

internal fun ImageView.setCaptureThumbnail(thumbnail: Bitmap?) {
  // The stitcher may release or update its cache while this view can still draw.
  setImageBitmap(thumbnail.displayCopy())
}
