package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs

/** Compare distance to the actual line, not just the often full-width accessibility node. */
internal fun closestRegion(regions: List<TextRegion>, x: Int, y: Int): TextRegion? {
  var best: TextRegion? = null
  var cost = Float.POSITIVE_INFINITY
  var direct = false
  for (region in regions) {
    val lines = region.lines.ifEmpty { listOf(region.bounds) }
    for (box in lines) {
      val inside = box.contains(x, y)
      if (direct && !inside) continue
      val dx = maxOf(box.left - x, x - box.right + 1, 0)
      val dy = maxOf(box.top - y, y - box.bottom + 1, 0)
      val reach = (box.height() / 2).coerceIn(8, 36)
      if (dx > reach || dy > reach) continue
      val distance = dx + 2f * dy + abs(y - box.exactCenterY()) * .08f + box.width() * .0001f
      if (inside && !direct || distance < cost) {
        direct = inside
        best = region
        cost = distance
      }
    }
  }
  return best
}

/** Combine contiguous wrapped lines, but keep labels, nearby columns, and separate list rows apart. */
internal fun ocrBlock(bitmap: Bitmap, regions: List<TextRegion>, x: Int, y: Int): TextRegion? {
  val hit = closestRegion(regions, x, y) ?: return null
  val lines = mutableListOf(hit)
  val candidates = regions.filter { it !== hit }.sortedBy { it.bounds.top }
  fun centered(line: Rect) = abs(line.centerX() - bitmap.width / 2) < line.height() / 3
  fun continues(a: Rect, b: Rect): Boolean {
    val h = maxOf(a.height(), b.height())
    val gap = b.top - a.bottom
    if (minOf(a.height(), b.height()) * 4 < h * 3 || gap < -h / 6) return false
    if (centered(a) && centered(b)) {
      if (gap > h * .8f) return false
    } else {
      if (gap > h / 2 || abs(a.left - b.left) > h / 2 || a.width() < bitmap.width * .42) return false
      if (a.width() + h * 2 < b.width()) return false
    }
    // Do not join a short heading with another control on its right.
    return regions.none { other ->
      val box = other.bounds
      box.left >= a.right && box.centerY() in a.top until a.bottom
    }
  }
  for (other in candidates.asReversed()) {
    if (continues(other.bounds, lines.first().bounds)) lines.add(0, other)
  }
  for (other in candidates) {
    if (continues(lines.last().bounds, other.bounds)) lines.add(other)
  }
  val guides = lines.map { it.bounds }
  val ink = Rect(guides.first())
  for (box in guides) ink.union(box)
  val height = guides.map { it.height() }.sorted()[guides.size / 2]
  val legal = Rect(ink)
  // Look beyond the detected ink for padding. A nearby icon, bubble edge, separator,
  // second column, or a background change is a hard stop.
  val gap = (height / 3).coerceIn(3, 24)
  var left = 0
  var right = bitmap.width
  for (other in regions) {
    val box = other.bounds
    if (box.bottom <= ink.top || box.top >= ink.bottom) continue
    if (box.right <= ink.left) left = maxOf(left, box.right + gap)
    if (box.left >= ink.right) right = minOf(right, box.left - gap)
  }
  for (line in guides) {
    val top = line.top.coerceAtLeast(0)
    val bottom = line.bottom.coerceAtMost(bitmap.height)
    if (bottom <= top) continue
    val samples = IntArray(9 * bitmap.width)
    for (i in 0..8) {
      val py = top + (bottom - top - 1) * i / 8
      bitmap.getPixels(samples, i * bitmap.width, bitmap.width, 0, py, bitmap.width, 1)
    }
    // On a gradual ramp the ink can be the most frequent exact RGB value.
    // Use the median luminance sample from the margins of the line instead.
    val edge = (line.left.coerceAtLeast(0) until minOf(line.right, bitmap.width) step 3)
      .flatMap { col -> listOf(samples[col], samples[8 * bitmap.width + col]) }
      .sortedBy { pixel -> (pixel shr 16 and 255) + 2 * (pixel shr 8 and 255) + (pixel and 255) }
    val paper = edge.getOrNull(edge.size / 2) ?: continue
    fun obstacle(col: Int): Boolean {
      var changed = 0
      for (i in 0..8) {
        if (inkDistance(paper, samples[i * bitmap.width + col]) > 65 && ++changed >= 2) return true
      }
      return false
    }
    for (col in ink.left - 1 downTo left) {
      if (obstacle(col)) { left = col + gap; break }
    }
    for (col in ink.right until right) {
      if (obstacle(col)) { right = col - gap; break }
    }
  }
  val leftSpace = maxOf(0, ink.left - left)
  val rightSpace = maxOf(0, right - ink.right)
  val inset = minOf(leftSpace, rightSpace, height * 2)
  val isCentered = guides.all(::centered)
  when {
    isCentered -> {
      // An icon can move one edge of the available space. Keep the shared
      // center of the measured lines when choosing a safe width.
      val center = bitmap.width / 2
      val radius = minOf(center - left, right - center) - gap
      legal.left = minOf(ink.left, center - radius)
      legal.right = maxOf(ink.right, center + radius)
    }
    guides.size == 1 && abs(leftSpace - rightSpace) < height -> {
      legal.left = minOf(ink.left, left + gap)
      legal.right = maxOf(ink.right, right - gap)
    }
    guides.size == 1 && leftSpace > rightSpace -> {
      legal.left = minOf(ink.left, left + inset)
      legal.right = minOf(ink.right + gap / 2, bitmap.width)
    }
    else -> {
      legal.left = maxOf(ink.left - gap / 2, 0)
      legal.right = maxOf(ink.right, right - inset)
    }
  }
  if (!legal.intersect(0, 0, bitmap.width, bitmap.height)) return null
  val separator = if (isCentered && guides.all { it.width() < legal.width() * .6 }) "\n" else " "
  return hit.copy(text = lines.joinToString(separator) { it.text }, bounds = legal, lines = guides,
    confidence = lines.minOf { it.confidence })
}

/** Bound both the available width and the restoration margins by nearby labels.
 * Use the nearest line on a tap. A larger paragraph can be selected explicitly.
 */
internal fun labelArea(
  hit: TextRegion, regions: List<TextRegion>, image: Rect, useFullArea: Boolean = false
): Rect? {
  val ink = Rect(hit.lines.firstOrNull() ?: hit.bounds)
  hit.lines.forEach { ink.union(it) }
  val pad = ((hit.lines.firstOrNull() ?: ink).height() / 2).coerceIn(6, 64)
  val box = if (useFullArea) Rect(image) else Rect(ink).apply { inset(-pad, -pad) }
  if (!box.intersect(image)) return null
  for (other in regions) {
    if (other === hit || (useFullArea && other.bounds in hit.lines)) continue
    for (line in other.lines.ifEmpty { listOf(other.bounds) }) {
      if (!Rect.intersects(box, line)) continue
      when {
        line.bottom <= ink.top -> box.top = line.bottom
        line.top >= ink.bottom -> box.bottom = line.top
        line.right <= ink.left -> box.left = line.right
        line.left >= ink.right -> box.right = line.left
        else -> return null
      }
    }
  }
  return box.takeIf { it.contains(ink) }
}
