package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import app.miraclescroll.R
import app.miraclescroll.editor.text.TextDocument
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.editor.text.TextTemplate
import app.miraclescroll.editor.text.renderedEdit

internal val TextTemplate.largePatch: Boolean
  get() = bounds.width().toLong() * bounds.height() > 200_000L

/** Only read the immutable template and text here. Large patches can render off the UI thread. */
internal fun TextTemplate.liveEdit(text: String): TextEdit {
  // The hardware path creates a surface and reads it back. Reserve it for commit.
  val live = if (hardwareText) copy(hardwareText = false) else this
  return TextEdit(this, text, renderedEdit(live, text))
}

/** Draw after native tiles, before the crop masks. Nothing here modifies a source or history bitmap. */
internal class TextToolLayer(
  private val editor: InlineTextEditor,
  private val document: TextDocument,
  private val hasAccess: () -> Boolean
) {
  private val density = editor.resources.displayMetrics.density
  private val accent = editor.context.getColor(R.color.editor_azure)
  private val patch = Paint(0)
  private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
  private val dest = RectF()
  private var replaced: TextTemplate? = null
  private var preview: TextEdit? = null
  var highlightEdits = false

  /** A null patch hides the previous edit to reveal the original screenshot ink. */
  fun replace(template: TextTemplate, edit: TextEdit?) {
    preview = edit
    replaced = template
  }

  fun clear() {
    replaced = null
    preview = null
  }

  fun position(left: Double, top: Double, scale: Double) {
    val t = editor.template ?: return
    editor.scaleX = scale.toFloat()
    editor.scaleY = scale.toFloat()
    editor.translationX = (left + (t.bounds.left + t.insetLeft) * scale).toFloat()
    editor.translationY = (top + (t.bounds.top + t.insetTop) * scale).toFloat()
  }

  fun draw(canvas: Canvas, left: Double, top: Double, scale: Double) {
    if (!hasAccess()) return
    val edits = document.edits
    if (edits.isEmpty() && editor.template == null) return
    fun project(r: Rect) {
      // Calculate in double precision before converting to screen coordinates on very tall images.
      dest.set((left + r.left * scale).toFloat(), (top + r.top * scale).toFloat(),
        (left + r.right * scale).toFloat(), (top + r.bottom * scale).toFloat())
    }
    fun drawPatch(edit: TextEdit, background: Boolean) {
      project(edit.template.bounds)
      if (canvas.quickReject(dest)) return
      val bitmap = if (background) edit.template.background else edit.bitmap
      canvas.drawBitmap(bitmap, null, dest, patch)
    }
    fun drawPass(background: Boolean) {
      for (edit in edits) if (edit.template !== replaced) drawPatch(edit, background)
      preview?.let { drawPatch(it, background) }
    }
    patch.isFilterBitmap = scale < 1.0
    // Filtering a sparse mask over the sampled screenshot lets old glyphs bleed through.
    // Lay down all clean backgrounds first so overlapping margins can't cover another edit.
    if (scale != 1.0) drawPass(background = true)
    drawPass(background = false)

    fun outline(bounds: Rect, focused: Boolean) {
      project(bounds)
      dest.inset(-2 * density, -2 * density)
      if (canvas.quickReject(dest)) return
      val radius = 5 * density
      stroke.color = Color.WHITE
      stroke.alpha = if (focused) 255 else 140
      stroke.strokeWidth = (if (focused) 3f else 2f) * density
      canvas.drawRoundRect(dest, radius, radius, stroke)
      stroke.color = accent
      stroke.alpha = if (focused) 255 else 172
      stroke.strokeWidth = (if (focused) 1.5f else 1f) * density
      canvas.drawRoundRect(dest, radius, radius, stroke)
    }
    if (highlightEdits) for (edit in edits) {
      if (edit.template !== editor.template) outline(edit.template.bounds, false)
    }
    editor.template?.let { outline(it.bounds, true) }
  }
}
