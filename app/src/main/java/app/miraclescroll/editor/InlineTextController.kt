package app.miraclescroll.editor

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import app.miraclescroll.R
import app.miraclescroll.editor.text.TextDocument
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.editor.text.TextRenderer
import app.miraclescroll.editor.text.TextTemplate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.floor

/** Only keep the draft in memory. In particular, never put screenshot text or bitmaps in a Bundle. */
internal class InlineTextState {
  class Draft(val template: TextTemplate, var text: String, var start: Int, var end: Int)
  class Target(val x: Double, val y: Double)

  var source: String? = null
  var active = false
  var draft: Draft? = null
  var target: Target? = null
  var requiresReview = false
  val previewLock = Mutex()

  fun hasDraftChanges(document: TextDocument) =
    draft?.let { it.text != document.currentText(it.template) } == true
}

internal class InlineTextController(
  private val activity: EditorActivity,
  private val crop: LongScreenshotCropView,
  private val session: CropEditorSession,
  private val notice: EditorPremiumNotice
) {
  private val document = session.document
  private val state = session.textState
  private val premium = session.premium

  private val editor = activity.findViewById<InlineTextEditor>(R.id.inlineTextEditor)
  private val layer = TextToolLayer(editor, document) { premium.value }
  private val tool = activity.findViewById<Button>(R.id.textTool)
  private val cropTools = activity.findViewById<View>(R.id.cropTools)
  private val actions = activity.findViewById<View>(R.id.textToolActions)
  private val cancel = activity.findViewById<View>(R.id.textToolCancel)
  private val done = activity.findViewById<View>(R.id.textToolDone)
  private val undo = activity.findViewById<View>(R.id.textToolUndo)
  private val redo = activity.findViewById<View>(R.id.textToolRedo)
  private val progress = activity.findViewById<View>(R.id.textToolProgress)
  private val status = activity.findViewById<TextView>(R.id.textToolStatus)
  private val statusColor = status.currentTextColor
  private val errorColor = activity.findViewById<TextView>(R.id.cropEmptyMessage).currentTextColor
  private val insets = WindowCompat.getInsetsController(activity.window, editor)
  private var image: LongScreenshotCropView.Image? = null
  private var enabled = false
  private var lookup: Job? = null
  private var revealPending = false
  private var previewJob: Job? = null
  private var previewError: Int? = null
  private val available get() = enabled && image != null
  private val ready get() = available && premium.value
  private var shownGrant: Boolean? = null

  private val resize = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
    if (r - l != oldR - oldL || b - t != oldB - oldT) {
      adjustToolbar()
      revealSelection()
    }
  }

  init {
    crop.textLayer = layer
    crop.addOnLayoutChangeListener(resize)
    tool.setOnClickListener {
      if (!available || !notice.canUse(tool)) return@setOnClickListener
      if (!premium.value) {
        notice.explain(tool, R.string.text_premium_message)
        return@setOnClickListener
      }
      notice.dismiss()
      state.active = true
      syncMode()
      actions.revealGlass()
    }
    cancel.setOnClickListener {
      when {
        state.draft != null -> closeDraft()
        state.target != null -> cancelLookup()
        else -> leaveTool()
      }
    }
    done.setOnClickListener { finishEditing() }
    undo.setOnClickListener { changeHistory(undoing = true) }
    redo.setOnClickListener { changeHistory(undoing = false) }
    for (button in listOf(undo, redo, done)) button.tooltipText = button.contentDescription

    editor.crop = crop
    editor.onSelection = { start, end ->
      state.draft?.let {
        it.start = start
        it.end = end
      }
      revealSelection()
    }
    editor.onRejected = { feedback(it, error = true) }
    editor.doAfterTextChanged { editable ->
      val draft = state.draft ?: return@doAfterTextChanged
      if (!ready || editor.template !== draft.template || draft.text.contentEquals(editable)) return@doAfterTextChanged
      draft.text = editable.toString()
      preview(draft)
      revealSelection()
    }
    editor.setOnEditorActionListener { _, action, event ->
      val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && editor.template?.maxLines == 1
      if (action != EditorInfo.IME_ACTION_DONE && !enter) false else {
        if (event == null || event.action == KeyEvent.ACTION_DOWN) finishEditing()
        true
      }
    }
  }

  fun bind(image: LongScreenshotCropView.Image) {
    if (state.source != image.path) {
      cancelLookup()
      closeDraft()
      state.active = false
      state.source = image.path
    }
    this.image = image
    syncMode()
  }

  fun setEnabled(enabled: Boolean) {
    val changed = enabled != this.enabled || shownGrant != premium.value
    this.enabled = enabled
    if (changed || actions.isVisible != (ready && state.active)) syncMode()
  }

  fun back(): Boolean {
    if (!state.active || !ready) return false
    when {
      state.draft != null -> finishEditing()
      state.target != null -> cancelLookup()
      else -> leaveTool()
    }
    return true
  }

  fun finishEditing(): Boolean {
    cancelLookup()
    val draft = state.draft ?: return true
    if (!ready) return false
    if (previewError == R.string.text_tool_overflow) {
      feedback(R.string.text_tool_overflow, error = true)
      return false
    }
    if (previewError != null) {
      preview(draft)
      if (previewError != null) return false
    }
    val applied = try {
      document.commit(draft.template, draft.text)
    } catch (_: RuntimeException) {
      false
    } catch (_: OutOfMemoryError) {
      false
    }
    if (applied) closeDraft() else feedback(R.string.text_tool_save_failed, error = true)
    return applied
  }

  fun destroy() {
    // A new activity can resume the same target or draft with the retained TextDocument.
    lookup?.cancel()
    cancelPreview()
    crop.removeOnLayoutChangeListener(resize)
    crop.onTextTap = null
    crop.textLayer = null
    editor.onSelection = null
    editor.onRejected = null
    editor.crop = null
    if (editor.template != null) editor.close()
    layer.clear()
    image = null
  }

  private fun syncMode() {
    val active = ready && state.active
    tool.isEnabled = available
    if (shownGrant != premium.value) {
      val granted = premium.value
      shownGrant = granted
      val label = activity.getString(R.string.text_tool)
      tool.contentDescription = label
      tool.stateDescription = if (granted) null else activity.getString(R.string.crop_cutout_premium)
      tool.text = if (granted) label else tool.withPremiumLock(label)
    }
    actions.isVisible = active
    cropTools.isVisible = !active
    crop.onTextTap = if (active) ::tap else null
    layer.highlightEdits = active
    editor.isEnabled = active
    if (!active) {
      lookup?.cancel()
      cancelPreview()
      if (editor.template != null) {
        insets.hide(WindowInsetsCompat.Type.ime())
        editor.close()
        adjustToolbar()
      }
      layer.clear()
    } else if (editor.template == null) {
      refreshActions()
      state.draft?.let { open(it) } ?: state.target?.let { select(it) }
    }
    crop.invalidate()
  }

  private fun leaveTool() {
    state.active = false
    syncMode()
    cropTools.revealGlass()
  }

  private fun changeHistory(undoing: Boolean) {
    if (!ready || state.draft != null) return
    cancelLookup()
    if (undoing) document.undo() else document.redo()
    crop.invalidate()
    refreshActions()
  }

  private fun tap(x: Double, y: Double) {
    val source = image ?: return
    if (!ready || !state.active) return
    val col = floor(x).toInt()
    val row = floor(y).toInt()
    val draft = state.draft
    if (draft != null && draft.template.bounds.contains(col, row)) {
      editor.requestFocus()
      editor.setSelection(draft.template.offsetAt(draft.text, x, y))
      insets.show(WindowInsetsCompat.Type.ime())
      return
    }
    if (!finishEditing()) return
    if (col !in 0 until source.width || row !in 0 until source.height) return
    // An outside tap applies the change. A direct tap on another highlighted patch switches fields.
    if (draft != null && document.edits.none { it.template.bounds.contains(col, row) }) return
    if (crop.selection?.keptRows.orEmpty().none { row in it.top until it.bottom }) {
      feedback(R.string.text_tool_removed)
      return
    }
    select(InlineTextState.Target(x, y))
  }

  private fun select(target: InlineTextState.Target) {
    val source = image ?: return
    lookup?.cancel()
    state.target = target
    refreshActions()
    val hasAccess = session.premiumAccess()
    lookup = activity.lifecycleScope.launch {
      val draft = try {
        val template = document.select(activity, source, target.x.toInt(), target.y.toInt(), hasAccess)
        ensureActive()
        if (!hasAccess()) return@launch
        if (template == null) null else {
          val text = document.currentText(template)
          val offset = template.offsetAt(text, target.x, target.y)
          InlineTextState.Draft(template, text, offset, offset)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        return@launch selectionFailed(target, R.string.text_tool_failed)
      } catch (_: OutOfMemoryError) {
        return@launch selectionFailed(target, R.string.text_tool_failed)
      }
      if (draft == null) return@launch selectionFailed(target, R.string.text_tool_miss)
      if (state.target !== target || !ready) return@launch
      state.target = null
      state.draft = draft
      open(draft)
    }
  }

  private fun selectionFailed(target: InlineTextState.Target, message: Int) {
    if (state.target !== target || !ready) return
    state.target = null
    refreshActions()
    feedback(message, error = true)
  }

  private fun cancelLookup() {
    lookup?.cancel()
    lookup = null
    if (state.target != null) {
      state.target = null
      refreshActions()
    }
  }

  private fun open(draft: InlineTextState.Draft) {
    editor.open(draft.template, draft.text, draft.start, draft.end)
    crop.positionTextEditor()
    refreshActions()
    preview(draft)
    adjustToolbar()
    revealSelection()
    editor.doOnPreDraw {
      if (editor.hasFocus() && state.draft === draft) insets.show(WindowInsetsCompat.Type.ime())
    }
  }

  private fun preview(draft: InlineTextState.Draft) {
    cancelPreview()
    val template = draft.template
    val text = draft.text
    try {
      when {
        text == document.currentText(template) -> layer.clear()
        text == template.region.text -> layer.replace(template, null)
        template.largePatch -> previewJob = renderLarge(template, text)
        else -> layer.replace(template, template.liveEdit(text))
      }
    } catch (_: RuntimeException) {
      return previewFailure(R.string.text_tool_save_failed)
    } catch (_: OutOfMemoryError) {
      return previewFailure(R.string.text_tool_save_failed)
    }
    crop.invalidate()
    val warning = template.fidelity < .9f
    val label = activity.getString(if (warning) R.string.text_tool_approximate else R.string.text_tool_editing)
    val limit = template.region.maxLength
    val message = if (limit < 0) label else {
      val count = activity.getString(R.string.text_tool_length, text.length, limit)
      activity.getString(R.string.text_tool_count, label, count)
    }
    feedback(message, warning)
  }

  private fun renderLarge(template: TextTemplate, text: String) = activity.lifecycleScope.launch {
    var unpublished: TextEdit? = null
    try {
      val fits = withContext(Dispatchers.Default) {
        // A bitmap call already in progress must finish. Only the newest waiting job
        // can take the lock, even if the activity was recreated during the render.
        state.previewLock.withLock {
          ensureActive()
          val valid = TextRenderer.fits(template, text)
          ensureActive()
          unpublished = template.liveEdit(text)
          valid
        }
      }
      ensureActive()
      if (!ready || editor.template !== template || state.draft?.text != text) return@launch
      layer.replace(template, unpublished)
      unpublished = null
      crop.invalidate()
      // Leave a clipped overhang visible for correction, but never allow it through export.
      if (!fits) previewFailure(R.string.text_tool_overflow)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: RuntimeException) {
      ensureActive()
      previewFailure(R.string.text_tool_save_failed)
    } catch (_: OutOfMemoryError) {
      ensureActive()
      previewFailure(R.string.text_tool_save_failed)
    } finally {
      // A published bitmap can still be referenced by RenderThread.
      unpublished?.bitmap?.takeUnless { it === template.background }?.recycle()
    }
  }

  private fun previewFailure(message: Int) {
    previewError = message
    feedback(message, error = true)
  }

  private fun cancelPreview() {
    previewJob?.cancel()
    previewJob = null
    previewError = null
  }

  private fun closeDraft() {
    cancelPreview()
    state.draft = null
    if (editor.template != null) {
      insets.hide(WindowInsetsCompat.Type.ime())
      editor.close()
    }
    layer.clear()
    crop.invalidate()
    adjustToolbar()
    refreshActions()
  }

  private fun revealSelection() {
    if (editor.template == null || revealPending) return
    revealPending = true
    crop.doOnPreDraw {
      revealPending = false
      editor.revealSelection()
    }
    crop.invalidate()
  }

  private fun adjustToolbar() {
    // A landscape IME can otherwise consume the last few rows of the canvas.
    val root = activity.findViewById<View>(R.id.cropRoot)
    val bar = activity.findViewById<View>(R.id.editorBar)
    val available = root.height - root.paddingTop - root.paddingBottom
    val minimum = bar.measuredHeight + actions.measuredHeight + 100 * root.resources.displayMetrics.density
    bar.isVisible = editor.template == null || available >= minimum
  }

  private fun refreshActions() {
    val editing = state.draft != null
    val loading = state.target != null
    progress.isVisible = loading
    undo.isVisible = !editing
    redo.isVisible = !editing
    undo.isEnabled = document.canUndo && !loading
    redo.isEnabled = document.canRedo && !loading
    undo.alpha = if (undo.isEnabled) 1f else .38f
    redo.alpha = if (redo.isEnabled) 1f else .38f
    done.isVisible = editing
    cancel.contentDescription = activity.getString(if (editing || loading) R.string.text_tool_cancel else R.string.text_tool_exit)
    cancel.tooltipText = cancel.contentDescription
    if (!editing) feedback(if (loading) R.string.text_tool_searching else R.string.text_tool_pick)
  }

  private fun feedback(message: Int, error: Boolean = false) = feedback(activity.getString(message), error)

  private fun feedback(message: String, error: Boolean) {
    if (status.text != message) status.text = message
    status.setTextColor(if (error) errorColor else statusColor)
  }
}
