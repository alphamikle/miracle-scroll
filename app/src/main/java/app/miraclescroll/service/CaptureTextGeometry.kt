package app.miraclescroll.service

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.SystemClock
import app.miraclescroll.editor.text.CaptureTextVerifier
import app.miraclescroll.editor.text.MAX_REGION_CHARS
import app.miraclescroll.editor.text.MAX_REGION_LINES
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.editor.text.validIn
import app.miraclescroll.util.FrameMotion
import kotlin.math.ceil
import kotlin.math.floor

/** The character boxes are transient evidence. Only the per-line guides go into the editor index. */
internal class CaptureTextCandidate(
  val region: TextRegion, val characters: List<Rect>, val fractionalEnd: Boolean = false
)

/** Character locations from Android already include the window origin and display magnification. */
internal fun captureTextCandidate(
  text: String, positions: List<RectF?>, visible: Region, frame: Rect, size: Float, limit: Int,
  intactTextView: Boolean = false
): CaptureTextCandidate? {
  if (text.length !in 1..MAX_REGION_CHARS || positions.size != text.length || frame.isEmpty) return null
  val glyphs = ArrayList<Rect>()
  val lines = ArrayList<Rect>()
  var lineBreak = false
  var fractionalEnd = false
  for ((index, char) in text.withIndex()) {
    if (char == '\n' || char == '\r') {
      lineBreak = true
      continue
    }
    if (char.isISOControl() || char == '\uFFFC' || char.category == CharCategory.FORMAT) return null
    // A supplementary code point can have a single box for both UTF-16 code units.
    if (char.isLowSurrogate() && index > 0 && text[index - 1].isHighSurrogate() &&
      (positions[index] == null || positions[index] == positions[index - 1])) continue
    val position = positions[index] ?: return null
    if (!position.left.isFinite() || !position.top.isFinite() || !position.right.isFinite() ||
      !position.bottom.isFinite() || position.isEmpty) return null
    val box = Rect(floor(position.left).toInt(), floor(position.top).toInt(),
      ceil(position.right).toInt(), ceil(position.bottom).toInt())
    if (!frame.contains(box)) return null
    if (!visible.covers(box)) {
      if (!intactTextView || index != text.lastIndex || char.isWhitespace() ||
        !fractionalEndAdvance(positions, visible.bounds)) return null
      box.right = visible.bounds.right
      if (box.width() < 2 || !visible.covers(box)) return null
      fractionalEnd = true
    }
    if (char.isWhitespace()) continue
    if (box == glyphs.lastOrNull()) return null
    glyphs.add(box)
    val line = lines.lastOrNull()
    if (line == null || box.top >= line.bottom - 1) {
      if (lines.size >= MAX_REGION_LINES) return null
      lines.add(Rect(box))
    } else {
      val overlap = minOf(line.bottom, box.bottom) - maxOf(line.top, box.top)
      if (lineBreak || overlap * 2 < minOf(line.height(), box.height())) return null
      line.union(box)
    }
    lineBreak = false
  }
  if (glyphs.isEmpty() || lines.any { !visible.covers(it) }) return null

  // Retain padding, gravity and available width on a fully visible label. If a sibling
  // cuts a hole into the visible area, keep only a contiguous rectangle around the ink.
  val bounds = visible.bounds
  if (!bounds.intersect(frame)) return null
  if (!visible.covers(bounds)) {
    bounds.set(lines.first())
    lines.forEach { bounds.union(it) }
    if (!visible.covers(bounds)) return null
  }
  val region = TextRegion(text, bounds, size, limit, lines = lines, captured = true)
    .translated(-frame.left, -frame.top)
  if (!region.validIn(frame.width(), frame.height())) return null
  glyphs.forEach { it.offset(-frame.left, -frame.top) }
  return CaptureTextCandidate(region, glyphs, fractionalEnd)
}

// Layout.getLineStartPos truncates the line width to an integer for ALIGN_OPPOSITE.
// The character positions retain floating-point advances. For a single contiguous LTR
// run this can leave less than one pixel of the final advance beyond the view.
private fun fractionalEndAdvance(positions: List<RectF?>, bounds: Rect): Boolean {
  val start = positions.first() ?: return false
  if (start.left <= bounds.left || start.left != floor(start.left)) return false
  var x = start.left
  for (box in positions) {
    if (box == null || box.left != x || box.top != start.top || box.bottom != start.bottom) return false
    x = box.right
  }
  return x > bounds.right && x < bounds.right + 1f
}

private fun Region.covers(box: Rect): Boolean =
  quickContains(box) || !Region(box).op(this, Region.Op.DIFFERENCE)

/** Reject moving, occluded or mismatched labels before the stitcher can retain them. */
internal fun verifiedCaptureText(
  bitmap: Bitmap, motion: FrameMotion?, candidates: List<CaptureTextCandidate>
): List<TextRegion> {
  val proof = CaptureTextVerifier(SystemClock.uptimeMillis() + 160L)
  val verified = ArrayList<TextRegion>()
  for (candidate in candidates) {
    if (proof.exhausted) break
    val region = candidate.region
    if (!region.validIn(bitmap.width, bitmap.height) || candidate.characters.isEmpty()) continue
    if (motion != null && region.lines.any { line ->
        (line.top until line.bottom).any { motion.crosses(it) }
      }) continue
    if (candidate.fractionalEnd) {
      // A complete background column must separate the last glyph's ink from the clip.
      val box = candidate.characters.last()
      if (box.isEmpty || !region.bounds.contains(box) || box.height() > 512) continue
      val paper = bitmap.getPixel(box.left, box.top)
      val edge = IntArray(box.height())
      bitmap.getPixels(edge, 0, 1, box.right - 1, box.top, 1, box.height())
      if (paper ushr 24 != 255 || edge.any { it != paper }) continue
    }
    if (proof.matches(bitmap, region, candidate.characters)) verified.add(region)
  }
  return verified
}
