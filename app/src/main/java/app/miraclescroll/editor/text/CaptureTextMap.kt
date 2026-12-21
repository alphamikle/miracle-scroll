package app.miraclescroll.editor.text

import android.graphics.Rect

internal const val MAX_CAPTURE_REGIONS = 1024
internal const val MAX_REGION_LINES = 128
internal const val MAX_REGION_CHARS = 4096

internal fun TextRegion.validIn(width: Int, height: Int): Boolean =
  text.length in 1..MAX_REGION_CHARS && text.isNotBlank() &&
    (maxLength == -1 || maxLength >= text.length) && textSizePx in 0f..4096f && confidence in 0f..1f &&
    (maxLines == -1 || maxLines in 1..MAX_REGION_LINES) &&
    !bounds.isEmpty && bounds.left >= 0 && bounds.top >= 0 && bounds.right <= width && bounds.bottom <= height &&
    lines.size <= MAX_REGION_LINES && lines.all { !it.isEmpty && bounds.contains(it) }

/** Limit whole regions only. Truncating a string would leave the rest of its pixels unaccounted for. */
internal fun List<TextRegion>.boundedRegions(width: Int, height: Int): List<TextRegion> {
  var remainingChars = 64 * 1024
  var remainingLines = 4096
  val regions = LinkedHashMap<List<Rect>, TextRegion?>()
  for (region in this) {
    if (regions.size >= MAX_CAPTURE_REGIONS) break
    if (!region.validIn(width, height)) continue
    val ink = region.lines.ifEmpty { listOf(region.bounds) }
    if (ink in regions) {
      // Conflicting descriptions of the exact same pixels cannot be trusted.
      if (regions[ink] != region) regions[ink] = null
      continue
    }
    if (region.text.length > remainingChars || region.lines.size > remainingLines) continue
    remainingChars -= region.text.length
    remainingLines -= region.lines.size
    regions[ink] = region
  }
  return regions.values.filterNotNull()
}

/** Mirrors the stitcher's committed strips and replaceable last viewport, in output coordinates. */
internal class CaptureTextMap {
  private var regions: List<TextRegion> = emptyList()

  fun accept(
    frame: List<TextRegion>, width: Int, height: Int, firstRow: Int, outputTop: Int, blendedRows: Int
  ) {
    if (regions.isEmpty() && frame.isEmpty()) return
    try {
      val previous = regions
      val offset = outputTop - firstRow
      val unblendedEnd = outputTop - blendedRows
      val next = previous.filterTo(ArrayList()) { it.bounds.bottom <= unblendedEnd }
      for (region in frame.boundedRegions(width, height)) {
        val mapped = region.translated(0, offset)
        if (mapped.bounds.bottom <= unblendedEnd) continue
        // A seam through text (including the entire blend band) needs the same complete
        // block at exactly the same pixels in both frames. Never join partial strings.
        if (mapped.bounds.top >= outputTop || mapped in previous) next.add(mapped)
      }
      regions = next.boundedRegions(width, outputTop + (height - firstRow))
    } catch (_: RuntimeException) {
      clear()
    } catch (_: OutOfMemoryError) {
      clear()
    }
  }

  fun snapshot(above: Int): List<TextRegion> = try {
    regions.map { it.translated(0, above) }
  } catch (_: OutOfMemoryError) {
    emptyList()
  }

  fun clear() {
    regions = emptyList()
  }
}
