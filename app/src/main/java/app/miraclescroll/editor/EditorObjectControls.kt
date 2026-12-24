package app.miraclescroll.editor

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import app.miraclescroll.R
import app.miraclescroll.ui.theme.notice
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class EditorObjectControls(
  private val activity: EditorActivity,
  private val crop: LongScreenshotCropView,
  private val session: CropEditorSession,
  private val availabilityChanged: () -> Unit,
  private val stepHistory: (Boolean) -> Boolean
) {
  private enum class ColorTarget(val label: String) {
    INK("Color"), FILL("Fill"), BACKGROUND("Background"), OUTLINE("Outline"), SHADOW("Shadow");
    fun of(style: EditorStyle) = when (this) {
      INK -> style.color
      FILL -> style.fill
      BACKGROUND -> style.background
      OUTLINE -> style.outline
      SHADOW -> style.shadow
    }
    fun set(style: EditorStyle, color: Int?) = when (this) {
      INK -> style.copy(color = color ?: style.color)
      FILL -> style.copy(fill = color)
      BACKGROUND -> style.copy(background = color)
      OUTLINE -> style.copy(outline = color)
      SHADOW -> style.copy(shadow = color)
    }
  }

  private val state = session.editor
  private val document = state.objects
  private val host = activity.findViewById<LinearLayout>(R.id.editorObjectTools)
  private val cropActions = activity.findViewById<View>(R.id.cropActions).parent as View
  private val hint = activity.findViewById<View>(R.id.cropHint)
  private val ink = MaterialColors.getColor(host, com.google.android.material.R.attr.colorOnSurface)
  private val accent = activity.getColor(R.color.editor_azure)
  private val density = activity.resources.displayMetrics.density
  private val groups = rail().apply { isFillViewport = true }
  private val choices = rail()
  private val actions = rail()
  private val fields = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
  private val scanControls = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
  private val scanModes = rail()
  private val scanOptions = rail()
  private val scanActions = rail()
  private val status = label().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
  private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
    max = 100
    contentDescription = "Miracle Privacy scan progress"
  }
  private var rasterStatus = EditorRasterPreview.Status.READY
  private var interaction: EditorInteraction? = null
  private var image: LongScreenshotCropView.Image? = null
  private var enabled = false
  private var showHint = false
  private var fitChoice: EditorGroup? = null
  private var panel: String? = null
  private var field: EditText? = null
  private var fieldObject: Long? = null
  private var acceptField: (() -> Boolean)? = null
  private var colorTarget: ColorTarget? = null
  private var sampleJob: Job? = null
  private var followedScan: EditorScanStatus.Review? = null

  init {
    host.addView(groups, match())
    buildGroups()
    host.addView(choices, match())
    host.addView(status, match())
    host.addView(actions, match())
    host.addView(scanControls, match())
    host.addView(fields, match())
    scanControls.addView(scanModes, match())
    scanControls.addView(scanOptions, match())
    scanControls.addView(progress, match())
    scanControls.addView(scanActions, match())
    crop.onRasterStatus = { next ->
      if (rasterStatus != next) {
        rasterStatus = next
        syncStatus()
        if (next == EditorRasterPreview.Status.FAILED || actions.row.findViewWithTag<View>("retry-mask") != null) {
          buildActions()
        }
      }
    }
    activity.lifecycleScope.launch {
      state.scan.collect { current ->
        if (current is EditorScanStatus.Review && followedScan !== current) {
          followedScan = current
          if (state.privacyOpen && enabled && current.firstId != null) {
            state.choose(EditorTool.SELECT)
            document.selectedId = current.firstId
            revealSelection()
          }
          crop.invalidate()
          refresh()
        }
        syncStatus()
        updateScan()
        availabilityChanged()
      }
    }
  }

  fun bind(source: LongScreenshotCropView.Image, cropHint: Boolean) {
    image = source
    showHint = cropHint
    interaction = EditorInteraction(document, density, source.width, source.height, state::style,
      changed = { committed ->
        crop.invalidate()
        val target = document.selected
        if (committed || interaction?.isEditing == false) {
          if (target == null && panel != null && field == null) closePanel()
          refresh()
        }
      },
      created = { objectItem ->
        if (objectItem.tool == EditorTool.TEXT || objectItem.tool == EditorTool.CALLOUT ||
          objectItem.tool == EditorTool.FRAME) editText(objectItem)
      }).also { crop.editorInteraction = it }
    crop.editorEdits = { if (session.textEditsAllowed()) session.document.edits else emptyList() }
    refresh()
    if (state.privacyOpen && state.scan.value is EditorScanStatus.Review) revealSelection()
  }

  fun setEnabled(value: Boolean, inline: Boolean) {
    val next = value && !inline && image != null
    if (enabled == next) return
    enabled = next
    if (!next) {
      interaction?.cancel()
      stopPicking()
    }
    refresh()
    if (next && field == null) {
      state.annotationDraft?.let { (id, draft) ->
        document.items.firstOrNull { it.id == id }?.let { editText(it, draft) }
      }
    }
  }

  fun historyChanged() { if (enabled) refresh() }

  fun finishEditing(): Boolean = acceptField?.invoke() ?: true

  fun back(): Boolean {
    if (!enabled) return false
    if (interaction?.pickColor != null) {
      stopPicking()
      colorTarget?.let(::colors)
      return true
    }
    if (panel != null) {
      closePanel()
      return true
    }
    if (state.group != EditorGroup.CROP) {
      changeGroup(EditorGroup.CROP)
      return true
    }
    return false
  }

  fun destroy() {
    sampleJob?.cancel()
    crop.editorInteraction = null
    crop.editorEdits = null
    crop.onRasterStatus = null
  }

  private fun changeGroup(group: EditorGroup) {
    if (!finishEditing()) return
    stopPicking()
    closePanel()
    state.group = group
    state.privacyOpen = false
    if (group != EditorGroup.SELECT) document.selectedId = null
    refresh()
  }

  private fun chooseTool(tool: EditorTool) {
    if (!finishEditing()) return
    stopPicking()
    closePanel()
    state.choose(tool)
    if (tool != EditorTool.SELECT && tool != EditorTool.PAN) document.selectedId = null
    refresh()
  }

  private fun refresh() {
    val active = enabled && state.group != EditorGroup.CROP
    val desired = state.tool.takeIf { active }
    if (interaction?.tool != desired) {
      interaction?.tool = desired
      crop.editorModeChanged()
    }
    host.isVisible = enabled
    cropActions.isVisible = !active
    hint.isVisible = !active && showHint
    if (!enabled) return
    if (fitChoice != state.group) {
      fitChoice = state.group
      updateGroupSelection()
      buildChoices()
    } else updateSelectedTools()
    buildActions()
    updateScan()
    syncStatus()
    groups.isVisible = field == null
    choices.isVisible = field == null && state.group != EditorGroup.CROP
    if (field != null) {
      actions.isVisible = false
      scanControls.isVisible = false
      status.isVisible = false
    }
    crop.invalidate()
  }

  private fun buildGroups() {
    val tabs = EditorGroup.entries.map { group ->
      TextView(activity).apply {
        text = group.label
        contentDescription = group.label
        textSize = 10.5f
        gravity = Gravity.CENTER
        setPadding(dp(4), dp(3), dp(4), dp(3))
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        minimumHeight = dp(48)
        minHeight = dp(48)
        compoundDrawablePadding = dp(1)
        isFocusable = true
        setOnClickListener { changeGroup(group) }
      }
    }
    val minimum = tabs.maxOf { ceil(it.paint.measureText(it.text.toString())).toInt() + it.paddingLeft + it.paddingRight }
      .coerceAtLeast(dp(48))
    for (tab in tabs) groups.row.addView(tab, LinearLayout.LayoutParams(minimum, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    updateGroupSelection()
  }

  private fun updateGroupSelection() {
    EditorGroup.entries.forEachIndexed { index, group ->
      val tab = groups.row.getChildAt(index) as TextView
      val selected = group == state.group
      val tint = if (selected) accent else ink
      tab.setTextColor(tint)
      tab.setCompoundDrawablesWithIntrinsicBounds(null, EditorToolIcon(EditorIcon.entries[index], tint, dp(20)), null, null)
      tab.isSelected = selected
      tab.background = if (selected) pill(accent and 0x00ffffff or 0x1c000000) else pill(Color.TRANSPARENT)
    }
  }

  private fun buildChoices() {
    val row = choices.row
    row.removeAllViews()
    choices.isVisible = state.group != EditorGroup.CROP
    for (tool in state.group.tools) {
      val choice = button(tool.label, selected = state.tool == tool) { chooseTool(tool) }
      choice.tag = tool
      row.addView(choice)
    }
    if (state.group == EditorGroup.REDACT) row.addView(button("Miracle Privacy", state.privacyOpen) { openPrivacy() }, 0)
    if (state.group == EditorGroup.SELECT && state.privacyOpen) {
      row.addView(button("Miracle Privacy", selected = true) { openPrivacy() }, 0)
    }
    choices.scrollTo(0, 0)
  }

  private fun updateSelectedTools() {
    for (i in 0 until choices.row.childCount) {
      val view = choices.row.getChildAt(i)
      if (view.tag is EditorTool) view.isSelected = view.tag == state.tool
    }
  }

  private fun buildActions() {
    val row = actions.row
    val scroll = actions.scrollX
    row.removeAllViews()
    val selected = document.selected
    val tool = selected?.tool ?: state.tool
    actions.isVisible = state.group != EditorGroup.CROP ||
      rasterStatus == EditorRasterPreview.Status.FAILED || session.history.canUndo || session.history.canRedo
    if (!actions.isVisible) return
    row.addView(iconButton("Undo", EditorIcon.UNDO, session.history.canUndo) {
      closePanel()
      val before = document.items
      if (stepHistory(true) && document.items !== before) revealSelection()
      refresh()
    })
    row.addView(iconButton("Redo", EditorIcon.REDO, session.history.canRedo) {
      closePanel()
      val before = document.items
      if (stepHistory(false) && document.items !== before) revealSelection()
      refresh()
    })
    if (rasterStatus == EditorRasterPreview.Status.FAILED) {
      row.addView(button("Retry effect preview") { crop.retryEditorRaster() }.apply { tag = "retry-mask" })
    }
    if (selected != null && state.group != EditorGroup.CROP && state.tool != EditorTool.PAN) {
      if (selected.tool.hasText) row.addView(button("Edit text") { editText(selected) })
      row.addView(button("Transform") { transform() })
      row.addView(button("Duplicate") {
        closePanel()
        document.duplicate(16f, 16f) { interaction?.onImage(it) ?: it }
        revealSelection()
        refresh()
      })
      row.addView(button("Move forward") { document.reorder(true); refresh() })
      row.addView(button("Move backward") { document.reorder(false); refresh() })
      row.addView(button("Delete") { closePanel(); document.delete(); refresh() })
    }
    if (state.group != EditorGroup.CROP && tool != null && tool != EditorTool.SELECT && tool != EditorTool.PAN) {
      row.addView(button("Style") { styleOptions() }, minOf(2, row.childCount))
    }
    if (state.group == EditorGroup.SELECT || state.group == EditorGroup.REDACT) {
      row.addView(button("Objects") { objectBrowser() })
    }
    actions.post { actions.scrollTo(scroll, 0) }
  }

  private fun syncStatus() {
    val current = state.scan.value
    val tool = state.tool
    val review = (current as? EditorScanStatus.Review)?.takeIf { state.privacyOpen }?.let(::reviewMessage)
    val text = when {
      interaction?.pickColor != null -> "Tap the image to sample a color"
      current is EditorScanStatus.Scanning -> "Scanning on device · ${(current.progress * 100).roundToInt()}%"
      rasterStatus == EditorRasterPreview.Status.FAILED ->
        listOfNotNull(review, "Effect preview unavailable. Retry or save using the source render.").joinToString(" ")
      rasterStatus == EditorRasterPreview.Status.ZOOM_IN ->
        listOfNotNull(review, "Zoom in to preview blur and pixelation.").joinToString(" ")
      state.privacyOpen && current is EditorScanStatus.Failed -> "Scan could not finish. Try again or add regions manually."
      review != null -> review
      state.privacyOpen -> "English text only. Automatic detection can miss details."
      state.group == EditorGroup.CROP -> ""
      tool == EditorTool.SELECT -> document.selected?.let { "${it.tool.label} selected · drag to move" }
        ?: "Tap an object to select it"
      tool == EditorTool.PAN -> "Drag to pan · pinch to zoom"
      tool == EditorTool.ERASER -> "Drag over pencil, marker or highlighter ink"
      tool?.isInk == true -> "Draw with ${tool.label.lowercase(Locale.ROOT)}"
      else -> "Drag to add ${tool?.label?.lowercase(Locale.ROOT).orEmpty()}"
    }
    status.isVisible = text.isNotEmpty()
    if (!status.text.contentEquals(text)) status.text = text
  }

  private fun reviewMessage(review: EditorScanStatus.Review): String {
    val count = document.items.count { it.tool.isRegion }
    val summary = when (count) {
      0 -> "No privacy regions in this edit."
      1 -> "1 privacy region in this edit."
      else -> "$count privacy regions in this edit."
    }
    val guidance = when {
      count == 0 -> "Scan again or add a region manually."
      review.objectRevision != document.revision -> "Review the current regions before saving."
      else -> review.message
    }
    return "$summary $guidance"
  }

  private fun openPrivacy() {
    if (!finishEditing()) return
    closePanel()
    state.privacyOpen = true
    buildChoices()
    updateScan(force = true)
    syncStatus()
  }

  private var shownOptions: EditorScanOptions? = null
  private var shownScanMode = -1

  private fun updateScan(force: Boolean = false) {
    val status = state.scan.value
    val running = status is EditorScanStatus.Scanning
    scanControls.isVisible = state.privacyOpen && state.group != EditorGroup.CROP || running
    if (!scanControls.isVisible) return
    progress.isVisible = running
    if (status is EditorScanStatus.Scanning) progress.progress = (status.progress * 100).roundToInt()
    val options = state.options
    val mode = if (running) 1 else if (status is EditorScanStatus.Review) 2 else 0
    if (!force && shownOptions == options && shownScanMode == mode) return
    shownOptions = options
    shownScanMode = mode
    scanModes.isVisible = !running
    scanModes.row.removeAllViews()
    scanModes.row.addView(button("Pixelate mode", selected = !options.opaque) {
      state.options = state.options.copy(opaque = false)
      updateScan()
    })
    scanModes.row.addView(button("Opaque mode", selected = options.opaque) {
      state.options = state.options.copy(opaque = true)
      updateScan()
    })
    scanOptions.isVisible = !running
    scanOptions.row.removeAllViews()
    val levelLabels = listOf("Secrets", "Personal Data", "All Text")
    levelLabels.forEachIndexed { index, name ->
      scanOptions.row.addView(button(name, options.level == index + 1) {
        state.options = state.options.copy(level = index + 1)
        updateScan()
      }.apply { contentDescription = "Privacy level ${index + 1}: $name" })
    }
    scanOptions.row.addView(button("Padding ${options.padding} px") {
      slider("Privacy padding", options.padding, 0, 32, " px") {
        state.options = state.options.copy(padding = it)
        updateScan()
      }
    })
    if (!options.opaque) scanOptions.row.addView(button("Pixel size ${options.pixelSize} px") {
      slider("Pixel size", options.pixelSize, 2, EDITOR_FILTER_HALO, " px") {
        state.options = state.options.copy(pixelSize = it)
        updateScan()
      }
    })
    scanActions.row.removeAllViews()
    if (running) {
      scanActions.row.addView(button("Cancel scan") { state.cancelScan() })
      return
    }
    scanActions.row.addView(button(if (mode == 2) "Scan again" else "Scan on device") {
      closePanel()
      image?.let { session.scan(it) }
    })
    scanActions.row.addView(button("Previous region") { stepObject(-1, regionsOnly = true) })
    scanActions.row.addView(button("Next region") { stepObject(1, regionsOnly = true) })
    scanActions.row.addView(button("Add missed region") {
      val desired = if (state.options.opaque) EditorTool.COVER else EditorTool.PIXELATE
      if (desired == EditorTool.PIXELATE) state.setStyle(desired, state.style(desired).copy(intensity = state.options.pixelSize))
      chooseTool(desired)
    })
    scanActions.row.addView(button("Close scan controls") {
      closePanel()
      state.privacyOpen = false
      buildChoices()
      refresh()
    })
  }

  private fun objectBrowser() {
    val pane = openPanel("Objects")
    pane.addView(button("Previous object") { stepObject(-1, regionsOnly = false) })
    pane.addView(button("Next object") { stepObject(1, regionsOnly = false) })
  }

  private fun stepObject(delta: Int, regionsOnly: Boolean) {
    val sorted = document.items.filter { !regionsOnly || it.tool.isRegion }
      .sortedWith(compareBy({ it.frame.top }, { it.frame.left }, { it.id }))
    if (sorted.isEmpty()) {
      feedback(if (regionsOnly) "No privacy regions yet" else "No objects yet")
      return
    }
    val index = sorted.indexOfFirst { it.id == document.selectedId }
    val next = if (index < 0 && delta < 0) sorted.lastIndex else ((index + delta) % sorted.size + sorted.size) % sorted.size
    document.selectedId = sorted[next].id
    state.choose(EditorTool.SELECT)
    if (regionsOnly) state.privacyOpen = true
    revealSelection()
    refresh()
    crop.announceForAccessibility("${sorted[next].tool.label}, ${next + 1} of ${sorted.size}")
  }

  private fun revealSelection() {
    if (state.group != EditorGroup.CROP) document.selected?.let { crop.centerOn(it.frame.center) }
  }

  private fun styleOptions() {
    val item = document.selected
    val tool = item?.tool ?: state.tool ?: return
    val style = item?.style ?: state.style(tool)
    val pane = openPanel("Style")
    if (tool != EditorTool.ERASER && tool != EditorTool.BLUR && tool != EditorTool.PIXELATE) {
      pane.addView(button("Color") { colors(ColorTarget.INK) })
    }
    if (!tool.isRegion && tool != EditorTool.ERASER) {
      pane.addView(button("Opacity") {
        slider("Opacity", (style.opacity * 100).roundToInt(), 1, 100, "%") { changeStyle { s -> s.copy(opacity = it / 100f) } }
      })
    }
    if (!tool.isRegion && (!tool.hasText || tool == EditorTool.FRAME)) {
      pane.addView(button(if (tool == EditorTool.ERASER) "Eraser width" else "Stroke width") {
        slider("Stroke width", style.stroke.roundToInt(), 1, 96, " px") { changeStyle { s -> s.copy(stroke = it.toFloat()) } }
      })
    }
    if (tool in EditorTool.RECTANGLE..EditorTool.ELLIPSE || tool == EditorTool.POLYGON || tool == EditorTool.FRAME) {
      pane.addView(button("Fill") { colors(ColorTarget.FILL) })
    }
    if (tool == EditorTool.POLYGON) pane.addView(button("Sides") {
      slider("Polygon sides", style.sides, 3, 12, "") { changeStyle { s -> s.copy(sides = it) } }
    })
    if (tool == EditorTool.BLUR || tool == EditorTool.PIXELATE) {
      val blur = tool == EditorTool.BLUR
      val name = if (blur) "Blur intensity" else "Pixel size"
      pane.addView(button(name) {
        slider(name, style.intensity, if (blur) 1 else 2, if (blur) 12 else EDITOR_FILTER_HALO, " px") {
          changeStyle { s -> s.copy(intensity = it) }
        }
      })
    }
    if (item?.tool?.isRegion == true) {
      for (mode in EditorGroup.REDACT.tools) {
        if (mode != item.tool) pane.addView(button(mode.label) {
          val intensity = state.style(mode).intensity
          document.replace(item.copy(tool = mode, style = item.style.copy(intensity = intensity)))
          refresh()
          styleOptions()
        })
      }
      if (item.detection != null) pane.addView(button("Region padding") {
        slider("Region padding", item.padding, 0, 32, " px") { padding ->
          val source = image ?: return@slider
          val selected = document.selected ?: return@slider
          val detection = selected.detection ?: return@slider
          val frame = EditorFrame.padded(detection, padding, source.width, source.height)
          document.replace(selected.copy(frame = frame, padding = padding))
          refresh()
        }
      })
    }
    if (tool.hasText) {
      pane.addView(button("Font") { fontOptions(style.font) })
      pane.addView(button("Font size") {
        slider("Font size", style.fontSize.roundToInt(), 8, 180, " px") { changeStyle { s -> s.copy(fontSize = it.toFloat()) } }
      })
      pane.addView(button("Bold", style.bold) { changeStyle { it.copy(bold = !it.bold) }; styleOptions() })
      pane.addView(button("Italic", style.italic) { changeStyle { it.copy(italic = !it.italic) }; styleOptions() })
      pane.addView(button("Underline", style.underline) { changeStyle { it.copy(underline = !it.underline) }; styleOptions() })
      pane.addView(button("Strikethrough", style.strike) { changeStyle { it.copy(strike = !it.strike) }; styleOptions() })
      pane.addView(button("Alignment") { alignmentOptions(style.alignment) })
      pane.addView(button("Line spacing") {
        slider("Line spacing", (style.lineSpacing * 100).roundToInt(), 70, 220, "%") {
          changeStyle { s -> s.copy(lineSpacing = it / 100f) }
        }
      })
      pane.addView(button("Background") { colors(ColorTarget.BACKGROUND) })
      pane.addView(button("Outline") { colors(ColorTarget.OUTLINE) })
      pane.addView(button("Shadow") { colors(ColorTarget.SHADOW) })
    }
  }

  private fun fontOptions(selected: EditorFont) {
    val pane = openPanel("Font")
    for (font in EditorFont.entries) pane.addView(button(font.label, font == selected) {
      changeStyle { it.copy(font = font) }
      fontOptions(font)
    })
  }

  private fun alignmentOptions(selected: EditorAlignment) {
    val pane = openPanel("Alignment")
    for (alignment in EditorAlignment.entries) pane.addView(button(alignment.label, alignment == selected) {
      changeStyle { it.copy(alignment = alignment) }
      alignmentOptions(alignment)
    })
  }

  private fun changeStyle(change: (EditorStyle) -> EditorStyle) {
    val selected = document.selected
    val tool = selected?.tool ?: state.tool ?: return
    val style = change(selected?.style ?: state.style(tool))
    state.setStyle(tool, style)
    if (selected != null) document.replace(selected.copy(style = style))
    refresh()
  }

  private fun transform() {
    val item = document.selected ?: return
    val source = image ?: return
    val pane = openPanel("Transform")
    fun sizeChange(width: Float, height: Float) {
      val selected = document.selected ?: return
      val frame = interaction?.onImage(selected.frame.copy(width = width, height = height)) ?: return
      document.replace(selected.copy(frame = frame, detection = null))
      refresh()
    }
    pane.addView(button("Rotate") {
      slider("Rotation", item.rotation.roundToInt().coerceIn(-360, 360), -360, 360, "°") { angle ->
        document.selected?.let { document.replace(it.copy(rotation = angle.toFloat(), detection = null)); refresh() }
      }
    })
    pane.addView(button("Move X") {
      slider("Source X", item.frame.left.roundToInt(), 0, source.width - 1, " px") { x ->
        val selected = document.selected ?: return@slider
        val frame = interaction?.onImage(selected.frame.copy(left = x.toFloat())) ?: return@slider
        document.replace(selected.copy(frame = frame, detection = null))
        revealSelection()
        refresh()
      }
    })
    pane.addView(button("Move Y") {
      slider("Source Y", item.frame.top.roundToInt(), 0, source.height - 1, " px") { y ->
        val selected = document.selected ?: return@slider
        val frame = interaction?.onImage(selected.frame.copy(top = y.toFloat())) ?: return@slider
        document.replace(selected.copy(frame = frame, detection = null))
        revealSelection()
        refresh()
      }
    })
    val square = item.tool == EditorTool.CIRCLE || item.tool == EditorTool.BADGE
    pane.addView(button(if (square) "Size" else "Width") {
      slider("Object width", item.frame.width.roundToInt(), 1, if (square) minOf(source.width, source.height) else source.width,
        " px") { sizeChange(it.toFloat(), if (square) it.toFloat() else document.selected?.frame?.height ?: item.frame.height) }
    })
    if (!square) pane.addView(button("Height") {
      slider("Object height", item.frame.height.roundToInt(), 1, source.height, " px") {
        sizeChange(document.selected?.frame?.width ?: item.frame.width, it.toFloat())
      }
    })
  }

  private fun editText(item: EditorObject, draft: String? = null) {
    val initial = draft ?: if (item.tool == EditorTool.BADGE) item.text.ifBlank { item.number.toString() } else item.text
    val name = if (item.tool == EditorTool.BADGE) "Badge number" else "Annotation text"
    editField(name, initial, 2048, multiline = item.tool != EditorTool.BADGE, objectId = item.id) { text ->
      if (item.tool == EditorTool.BADGE && text.trim().toIntOrNull()?.let { it >= 0 } != true) {
        feedback("Enter a nonnegative number")
        return@editField false
      }
      val selected = document.items.firstOrNull { it.id == item.id } ?: return@editField true
      val next = if (item.tool == EditorTool.BADGE) selected.copy(text = "", number = text.trim().toInt()) else selected.copy(text = text)
      document.replace(next)
      true
    }
  }

  private fun colors(target: ColorTarget) {
    colorTarget = target
    val style = document.selected?.style ?: state.tool?.let(state::style) ?: return
    val initial = target.of(style)
    val pane = openPanel(target.label)
    if (target != ColorTarget.INK) pane.addView(button("None", initial == null) {
      changeStyle { target.set(it, null) }
      colors(target)
    })
    pane.addView(button("HEX") {
      val hex = hex(initial ?: Color.BLACK)
      editField("HEX color", hex, 9, multiline = false) { input ->
        val value = input.trim().removePrefix("#")
        val color = value.toLongOrNull(16)?.takeIf { value.length == 6 || value.length == 8 }
        if (color == null) {
          feedback("Enter RRGGBB or AARRGGBB")
          false
        } else {
          applyColor(target, if (value.length == 6) color.toInt() or Color.BLACK else color.toInt())
          true
        }
      }
    })
    pane.addView(iconButton("Eyedropper", EditorIcon.PICK, true) {
      closePanel()
      colorTarget = target
      interaction?.pickColor = { point -> sample(point, target) }
      crop.editorModeChanged()
      syncStatus()
    })
    val values = listOf(Color.BLACK, Color.WHITE, 0xff1688f0.toInt(), 0xfff24b57.toInt(), 0xffff941f.toInt(),
      0xffffdf21.toInt(), 0xff31bb78.toInt(), 0xff875af2.toInt())
    for (color in (state.recentColors + values).distinct()) {
      val suffix = if (color in state.recentColors) "Recent color" else "Color"
      pane.addView(swatch(color, "$suffix ${hex(color)}", color == initial) {
        applyColor(target, color)
        colors(target)
      })
    }
  }

  private fun sample(point: EditorPoint, target: ColorTarget) {
    val source = image ?: return
    val objects = document.items
    val edits = if (session.textEditsAllowed()) session.document.edits else emptyList()
    stopPicking()
    syncStatus()
    sampleJob = activity.lifecycleScope.launch {
      try {
        val color = withContext(Dispatchers.IO) {
          val plan = EditorRenderPlan(source.width, source.height, edits, objects)
          val x = point.x.toInt()
          val y = point.y.toInt()
          EditorPixelSource(source).use { reader ->
            val pixel = plan.render(reader, Rect(x, y, x + 1, y + 1)) { ensureActive() }
            try { pixel.getPixel(0, 0) } finally { pixel.recycle() }
          }
        }
        ensureActive()
        applyColor(target, color)
        colors(target)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        feedback("Could not sample that pixel")
      } catch (_: OutOfMemoryError) {
        feedback("Could not sample that pixel")
      }
    }
  }

  private fun applyColor(target: ColorTarget, color: Int) {
    val actual = if (document.selected?.tool == EditorTool.COVER || state.tool == EditorTool.COVER) color or Color.BLACK else color
    state.remember(actual)
    changeStyle { target.set(it, actual) }
  }

  private fun stopPicking() {
    sampleJob?.cancel()
    sampleJob = null
    if (interaction?.pickColor != null) {
      interaction?.pickColor = null
      crop.editorModeChanged()
    }
  }

  private fun hex(color: Int) = if (Color.alpha(color) == 255) String.format(Locale.ROOT, "#%06X", color and 0xffffff)
    else String.format(Locale.ROOT, "#%08X", color)

  private fun openPanel(name: String): LinearLayout {
    closePanel()
    panel = name
    fields.isVisible = true
    val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    header.addView(label().apply { text = name }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    header.addView(button("Close") { closePanel() })
    fields.addView(header, match())
    val pane = rail()
    fields.addView(pane, match())
    return pane.row
  }

  private fun editField(
    name: String, initial: String, limit: Int, multiline: Boolean, objectId: Long? = null, apply: (String) -> Boolean
  ) {
    val pane = openPanel(name)
    (pane.parent as? View)?.isVisible = false
    val line = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    val input = EditText(activity).apply {
      setTextColor(ink)
      textSize = 16f
      inputType = if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE else
        if (name == "Badge number") InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
      minLines = 1
      maxLines = if (multiline) 3 else 1
      filters = arrayOf(InputFilter.LengthFilter(limit))
      isSaveEnabled = false
      importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
      if (android.os.Build.VERSION.SDK_INT >= 30) imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
      setText(initial)
      selectAll()
      contentDescription = name
    }
    field = input
    fieldObject = objectId
    if (objectId != null) {
      state.annotationDraft = objectId to initial
      input.doAfterTextChanged { text -> state.annotationDraft = objectId to text.toString() }
    }
    acceptField = {
      val accepted = apply(input.text.toString())
      if (accepted) {
        closePanel()
        refresh()
      }
      accepted
    }
    line.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    line.addView(button("Apply") { finishEditing() })
    fields.addView(line, match())
    refresh()
    input.requestFocus()
    input.post { keyboard().showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
  }

  private fun slider(name: String, value: Int, min: Int, max: Int, unit: String, apply: (Int) -> Unit) {
    val pane = openPanel(name)
    (pane.parent as? View)?.isVisible = false
    val line = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    val input = SeekBar(activity).apply {
      this.max = (max - min).coerceAtLeast(0)
      progress = value.coerceIn(min, max) - min
      minimumHeight = dp(48)
      contentDescription = name
      progressTintList = ColorStateList.valueOf(accent)
      thumbTintList = ColorStateList.valueOf(accent)
    }
    val readout = label()
    fun valueLabel(progress: Int) { readout.text = "${min + progress}$unit" }
    valueLabel(input.progress)
    input.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) { valueLabel(progress) }
      override fun onStartTrackingTouch(bar: SeekBar) = Unit
      override fun onStopTrackingTouch(bar: SeekBar) = Unit
    })
    line.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    line.addView(readout)
    line.addView(button("Apply") { apply(input.progress + min); closePanel() })
    fields.addView(line, match())
  }

  private fun closePanel() {
    val wasEditing = field != null
    field?.let { keyboard().hideSoftInputFromWindow(it.windowToken, 0) }
    if (fieldObject != null) state.annotationDraft = null
    fieldObject = null
    field = null
    acceptField = null
    panel = null
    fields.removeAllViews()
    fields.isVisible = false
    if (wasEditing) refresh()
  }

  private fun keyboard() = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

  private fun feedback(message: String) { host.notice(message).show() }

  private fun rail() = Rail(activity)

  private fun button(label: String, selected: Boolean = false, click: () -> Unit): MaterialButton =
    MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = label
      textSize = 13f
      isAllCaps = false
      minimumHeight = dp(48)
      minHeight = dp(48)
      minWidth = dp(48)
      setPaddingRelative(dp(11), 0, dp(11), 0)
      insetTop = dp(3)
      insetBottom = dp(3)
      cornerRadius = dp(18)
      strokeWidth = dp(1)
      setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(accent, ink)))
      strokeColor = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(accent, ink and 0x00ffffff or 0x36000000))
      backgroundTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(accent and 0x00ffffff or 0x16000000, Color.TRANSPARENT))
      isSelected = selected
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { marginEnd = dp(4) }
      setOnClickListener { click() }
    }

  private fun iconButton(name: String, icon: EditorIcon, available: Boolean, click: () -> Unit): MaterialButton =
    button("", click = click).apply {
      iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
      iconPadding = 0
      this.icon = EditorToolIcon(icon, ink, dp(20))
      iconTint = ColorStateList.valueOf(ink)
      contentDescription = name
      tooltipText = name
      isEnabled = available
      alpha = if (available) 1f else .4f
    }

  private fun swatch(color: Int, name: String, selected: Boolean, click: () -> Unit) = View(activity).apply {
    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) }
    val circle = pill(Color.rgb(Color.red(color), Color.green(color), Color.blue(color))).apply {
      setStroke(dp(if (selected) 4 else 1), if (selected) accent else ink)
    }
    background = android.graphics.drawable.InsetDrawable(circle, dp(6))
    contentDescription = name
    isFocusable = true
    isSelected = selected
    setOnClickListener { click() }
  }

  private fun pill(color: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(16).toFloat()
  }

  private fun label() = TextView(activity).apply {
    textSize = 12f
    setTextColor(ink)
    setPadding(dp(7), dp(2), dp(7), dp(2))
  }

  private fun match() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
  private fun dp(value: Int) = (density * value).roundToInt()

  private class Rail(context: Context) : HorizontalScrollView(context) {
    val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    init {
      isHorizontalScrollBarEnabled = false
      addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
  }
}
