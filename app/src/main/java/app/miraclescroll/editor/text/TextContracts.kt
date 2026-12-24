package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Rect
import android.text.Layout
import android.text.TextPaint

/** Source-pixel bounds for one UTF-16 substring of [TextRegion.text]. */
internal data class TextGlyph(val start: Int, val end: Int, val bounds: Rect)

/** All coordinates are native source pixels. Rectangles are immutable once published. */
internal data class TextRegion(
  val text: String,
  val bounds: Rect,
  val textSizePx: Float = 0f,
  val maxLength: Int = -1,
  val confidence: Float = 1f,
  val lines: List<Rect> = emptyList(),
  val color: Int? = null,
  val captured: Boolean = false,
  val maxLines: Int = -1,
  val glyphs: List<TextGlyph> = emptyList()
) {
  fun translated(dx: Int, dy: Int): TextRegion {
    fun Rect.shifted() = Rect(this).apply { offset(dx, dy) }
    return copy(bounds = bounds.shifted(), lines = lines.map { it.shifted() },
      glyphs = glyphs.map { it.copy(bounds = it.bounds.shifted()) })
  }
}

/** The background contains just the original patch with its ink removed.
 * The layout origin is relative to the patch. Line spacing is additive, in pixels.
 */
internal data class TextTemplate(
  val region: TextRegion,
  val bounds: Rect,
  val background: Bitmap,
  val paint: TextPaint,
  val alignment: Layout.Alignment,
  val insetLeft: Int,
  val insetTop: Int,
  val layoutWidth: Int,
  val maxLines: Int,
  val lineSpacing: Float,
  val fidelity: Float,
  val hardwareText: Boolean = false,
  val clearedPixels: java.util.BitSet? = null
)

internal data class TextEdit(val template: TextTemplate, val text: String, val bitmap: Bitmap)
