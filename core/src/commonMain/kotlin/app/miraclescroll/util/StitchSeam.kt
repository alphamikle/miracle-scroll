package app.miraclescroll.util

import kotlin.math.abs
import kotlin.math.roundToInt

/** Chooses which input supplies the overlap after motion and the body bounds are known. */
internal class StitchSeam(
  private val old: StitchRows,
  private val next: StitchRows,
  private val previousBody: StitchBody,
  private val currentBody: StitchBody,
  private val checkActive: () -> Unit
) {
  private val width = old.right - old.left
  private val samples by lazy(LazyThreadSafetyMode.NONE) { IntArray(5 * width) }
  private enum class Source { PREVIOUS, CURRENT }

  fun sourceCut(previous: PixelBuffer, current: PixelBuffer, firstPending: Int, shift: Int): Int? {
    // All coordinates in the search are in the previous frame. Its row y and the
    // incoming row y - shift represent the same output row.
    val top = maxOf(previousBody.top, currentBody.top + shift)
    val bottom = minOf(previousBody.bottom, currentBody.bottom + shift)
    var start = top
    var end = bottom
    var y = top
    while (y < bottom) {
      if (y % 64 == 0) checkActive()
      if (old.whole[y] == next.whole[y - shift]) {
        y++
        continue
      }
      val first = y
      do {
        y++
        if (y % 64 == 0) checkActive()
      } while (y < bottom && old.whole[y] != next.whole[y - shift])
      if (first == top && y == bottom) return null
      when (cleanSource(previous, current, first until y, shift)) {
        Source.PREVIOUS -> start = y
        Source.CURRENT -> end = minOf(end, first)
        null -> return null
      }
      if (start >= end) return null
    }

    // A flat gap alone does not witness alignment. Require a continuous run of
    // exact displaced rows containing at least two matching row transitions.
    if (!hasDetail(start, end)) return null
    val earliest = maxOf(firstPending, start + 1)
    if (earliest >= end) return null
    val cut = maxOf(earliest, start + (end - start) / 2)

    // Outside the matched pane the old frame owns rows up to its body bottom.
    // A full-width cut must preserve those pixels even where an inset edge
    // requires the incoming frame inside the pane.
    val aligned = StitchBody(start, end)
    val leftCut = gutterCut(previous, current, 0, old.left, cut, aligned, shift) ?: return null
    val rightCut = gutterCut(previous, current, old.right, previous.width - old.right, cut, aligned, shift)
      ?: return null
    return maxOf(leftCut, rightCut)
  }

  private fun hasDetail(start: Int, end: Int): Boolean {
    var transitions = 0
    for (y in start + 1 until end) {
      if (old.whole[y] != old.whole[y - 1] && ++transitions == 2) return true
    }
    return false
  }

  /** Find a native cut inside independently displaced patches on both sides of the join. */
  fun rasterCut(
    previous: PixelBuffer, current: PixelBuffer, firstPending: Int, match: StitchRasterOverlap.Match,
    preferredCut: Int? = null, fixedRules: BooleanArray = fixedRuleRows(previous, current, match.shift)
  ): Int? {
    val shift = match.shift
    val top = maxOf(firstPending, previousBody.top, currentBody.top + shift, match.interior.top)
    val bottom = minOf(previousBody.bottom, currentBody.bottom + shift, match.interior.bottom)
    if (shift <= 0 || bottom - top < 6 || old.left != 0 || old.right != previous.width ||
        previous.width != current.width || previous.height != current.height) return null
    // An inset divider constrains which source is copied here. Its moving
    // margins still take part in the engine's earlier full-overlap check.
    val ownership = fixedRules.copyOf()
    markRuleBands(previous, current, shift, ownership, allowInsets = true)
    val target = preferredCut?.coerceIn(top, bottom) ?: (top + (bottom - top) / 2)
    val a = IntArray(width * 8)
    val b = IntArray(a.size)
    var run = 0
    var best: Int? = null
    var rule = top - shift
    for (start in top until bottom step 8) {
      checkActive()
      val count = minOf(8, bottom - start)
      previous.getPixels(a, 0, width, 0, start, width, count)
      current.getPixels(b, 0, width, 0, start - shift, width, count)
      for (row in 0 until count) {
        val y = start + row
        val offset = row * width
        val clean = old.whole[y] == next.whole[y - shift] || (offset until offset + width).all {
          StitchRasterOverlap.colorsAgree(a[it], b[it], 3)
        }
        run = if (clean) run + 1 else 0
        // Three verified rows on either side, across every column, keep the cut
        // out of split glyphs, changing panels and incompatible horizontal dividers.
        if (run >= 6) {
          val cut = y - 2
          // Old rows end just before cut. New rows start at cut - shift.
          // A fixed row in [cut - shift, cut) would be copied twice.
          rule = maxOf(rule, cut - shift)
          while (rule < cut && !ownership[rule]) rule++
          if (rule == cut && (best == null || abs(cut - target) < abs(best - target))) best = cut
        }
      }
    }
    return best
  }

  /** Full-width opaque rows that can also be excluded from document motion evidence. */
  fun fixedRuleRows(previous: PixelBuffer, current: PixelBuffer, shift: Int): BooleanArray {
    val height = minOf(previous.height, current.height)
    val rules = BooleanArray(height)
    if (shift <= 0 || old.left != 0 || old.right != previous.width || current.width != width) return rules
    markRuleBands(previous, current, shift, rules, allowInsets = false)
    return rules
  }

  private fun markRuleBands(
    previous: PixelBuffer, current: PixelBuffer, shift: Int, rules: BooleanArray, allowInsets: Boolean
  ) {
    val band = old.bands.size / 2
    val a = if (allowInsets) old.bands[band] else old.whole
    val b = if (allowInsets) next.bands[band] else next.whole
    val before = IntArray(3 * width)
    val after = IntArray(before.size)
    val limit = minOf(rules.size - 1, previousBody.bottom)
    var end = maxOf(1, currentBody.top)
    while (end < limit) {
      checkActive()
      val start = end++
      val key = a[start]
      if (key != b[start]) continue
      // Group level ink before testing contrast at its two outer edges.
      while (end < limit && a[end] == key && b[end] == key) {
        if (end % 32 == 0) checkActive()
        end++
      }
      if (a[start - 1] == key || b[start - 1] == key || a[end] == key || b[end] == key) continue
      for (y in start until end) {
        if (rules[y]) continue
        checkActive()
        readRule(previous, before, y, start, end)
        readRule(current, after, y, start, end)
        var left = 0
        var right = width
        if (allowInsets) {
          // Only a contiguous native stroke can explain the line. Pixels
          // outside its ends belong to the scrolling document.
          fun sameOpaquePixel(x: Int): Boolean {
            val pixel = before[width + x]
            return pixel ushr 24 == 255 && pixel == after[width + x]
          }
          left = width / 2
          right = left
          while (left > 0 && sameOpaquePixel(left - 1)) left--
          while (right < width && sameOpaquePixel(right)) right++
        }
        if (!pairedRule(before, after, left, right, 0)) continue
        // Two printed rules can coincide on screen. Keep document ownership
        // when the same stroke and both edges are witnessed under the shift.
        fun documentRule(bitmap: PixelBuffer, body: StitchBody, offset: Int): Boolean {
          val top = start + offset
          val bottom = end + offset
          if (top < body.top || bottom > body.bottom || top < 1 || bottom >= bitmap.height) return false
          readRule(bitmap, after, y + offset, top, bottom)
          return pairedRule(before, after, left, right, 3)
        }
        if (!documentRule(current, currentBody, -shift) && !documentRule(previous, previousBody, shift)) rules[y] = true
      }
    }
  }

  private fun readRule(bitmap: PixelBuffer, rows: IntArray, y: Int, top: Int, bottom: Int) {
    if (bottom == top + 1) {
      bitmap.getPixels(rows, 0, width, 0, y - 1, width, 3)
    } else {
      bitmap.getPixels(rows, 0, width, 0, top - 1, width, 1)
      bitmap.getPixels(rows, width, width, 0, y, width, 1)
      bitmap.getPixels(rows, 2 * width, width, 0, bottom, width, 1)
    }
  }

  private fun pairedRule(a: IntArray, b: IntArray, left: Int, right: Int, tolerance: Int): Boolean {
    // Most pixels in every quarter must stand apart from both flanking rows
    // in both observations. A narrow rail or a flat margin cannot qualify.
    for (quarter in 0 until 4) {
      val start = quarter * width / 4
      val end = (quarter + 1) * width / 4
      var contrast = 0
      for (x in maxOf(start, left) until minOf(end, right)) {
        val p = a[width + x]
        val q = b[width + x]
        if (p ushr 24 != 255 || !StitchRasterOverlap.colorsAgree(p, q, tolerance)) return false
        if (p != a[x] && p != a[2 * width + x] && q != b[x] && q != b[2 * width + x]) contrast++
      }
      if (2 * contrast <= end - start) return false
    }
    return true
  }

  private fun cleanSource(previous: PixelBuffer, current: PixelBuffer, band: IntRange, shift: Int): Source? {
    if (band.all { incomingOverlay(it, it - shift) }) return Source.PREVIOUS
    val incoming = (band.first - shift)..(band.last - shift)
    val fromHeader = incoming.first - currentBody.top
    val fromFooter = previousBody.bottom - 1 - band.last
    // On a short overlap an inset bottom edge can be near the incoming header.
    // Check for the effect at both viewport positions before assigning the band.
    if (fromHeader < currentBody.height / 2 && fromFooter < previousBody.height / 2) {
      val oldEdge = repeatedEffect(
        previous, current, band, -shift, currentBody.bottom - previousBody.bottom, currentBody
      )
      val newEdge = repeatedEffect(
        current, previous, incoming, shift, previousBody.top - currentBody.top, previousBody
      )
      if (oldEdge && newEdge) return null
      if (oldEdge) return Source.CURRENT
      if (newEdge) return Source.PREVIOUS
      if (fromHeader > 0 && fromFooter > 0) return null
    }
    return when {
      fromFooter < fromHeader -> Source.CURRENT
      fromHeader < fromFooter -> Source.PREVIOUS
      else -> null
    }
  }

  // Test the disputed pixels against a second observation of the same viewport
  // position. An opaque line may repeat exactly. For a tint, the change from
  // aligned document color should recur against the neighboring background.
  private fun repeatedEffect(
    candidate: PixelBuffer, other: PixelBuffer, band: IntRange, displacement: Int, edgeOffset: Int, body: StitchBody
  ): Boolean {
    if (edgeOffset == displacement) return false
    val start = band.first + edgeOffset
    val end = band.last + edgeOffset + 1
    if (start < body.top || end > body.bottom || end - start == body.height) return false
    val above = if (start > body.top) start - 1 else end
    val below = if (end < body.bottom) end else above
    val rows = samples
    other.getPixels(rows, 3 * width, width, old.left, above, width, 1)
    other.getPixels(rows, 4 * width, width, old.left, below, width, 1)
    var disputed = 0
    var repeated = 0
    var tintFits = 0
    var tintRepeats = 0
    for (y in band) {
      if (y % 16 == 0) checkActive()
      candidate.getPixels(rows, 0, width, old.left, y, width, 1)
      other.getPixels(rows, width, width, old.left, y + displacement, width, 1)
      other.getPixels(rows, 2 * width, width, old.left, y + edgeOffset, width, 1)
      val tint = fitTint(rows)
      for (x in 0 until width) {
        val pixel = rows[x]
        val aligned = rows[width + x]
        if (pixel == aligned) continue
        disputed++
        val fixed = rows[2 * width + x]
        val a = rows[3 * width + x]
        val b = rows[4 * width + x]
        if ((pixel == fixed && fixed != a && fixed != b) || repeatsTint(pixel, aligned, fixed, a, b)) repeated++
        if (tint != null && tint.predicts(pixel, aligned)) {
          tintFits++
          if (tint.predicts(fixed, a, b)) tintRepeats++
        }
      }
    }
    return repeated > disputed / 2 || (tintFits == disputed && tintRepeats > disputed / 2)
  }

  // A constant translucent paint scales all background channels by the same
  // transmission and adds a channel-specific offset. Fit only the displaced
  // pair. The independent viewport observation must then exhibit the same paint.
  private fun fitTint(rows: IntArray): Tint? {
    val backgroundSums = DoubleArray(3)
    val paintedSums = DoubleArray(3)
    var variance = 0.0
    var covariance = 0.0
    var count = 0
    for (x in 0 until width) {
      val painted = rows[x]
      val background = rows[width + x]
      if (painted == background) continue
      count++
      for (channel in 0..2) {
        val bit = 8 * channel
        val base = background ushr bit and 255
        val value = painted ushr bit and 255
        backgroundSums[channel] += base.toDouble()
        paintedSums[channel] += value.toDouble()
        variance += base * base
        covariance += base * value
      }
    }
    if (count < 2) return null
    for (channel in 0..2) {
      variance -= backgroundSums[channel] * backgroundSums[channel] / count
      covariance -= backgroundSums[channel] * paintedSums[channel] / count
    }
    if (variance <= 0.0 || covariance < 0.0 || covariance >= variance) return null
    val transmission = covariance / variance
    val maxOffset = 255 * (1 - transmission)
    val offsets = DoubleArray(3)
    for (channel in 0..2) {
      val offset = (paintedSums[channel] - transmission * backgroundSums[channel]) / count
      if (offset < -1 || offset > maxOffset + 1) return null
      offsets[channel] = offset.coerceIn(0.0, maxOffset)
    }
    return Tint(transmission, offsets)
  }

  private class Tint(private val transmission: Double, private val offsets: DoubleArray) {
    fun predicts(painted: Int, above: Int, below: Int = above): Boolean {
      var paintedError = 0
      var backgroundError = 0
      for (channel in 0..2) {
        val bit = 8 * channel
        val base = ((above ushr bit and 255) + (below ushr bit and 255) + 1) / 2
        val value = painted ushr bit and 255
        val difference = abs(value - (transmission * base + offsets[channel]).roundToInt())
        if (difference > 1) return false
        paintedError += difference
        backgroundError += abs(value - base)
      }
      // A background that already predicts the sample supplies no tint evidence.
      return paintedError < backgroundError
    }
  }

  private fun repeatsTint(pixel: Int, aligned: Int, fixed: Int, above: Int, below: Int): Boolean {
    var change = 0
    var contrast = 0
    var difference = 0
    for (bit in 0..16 step 8) {
      val delta = 2 * ((pixel ushr bit and 255) - (aligned ushr bit and 255))
      val local = 2 * (fixed ushr bit and 255) - (above ushr bit and 255) - (below ushr bit and 255)
      change += abs(delta)
      contrast += abs(local)
      difference += abs(delta - local)
    }
    // Both signed RGB changes explain one another better than zero change.
    return difference < minOf(change, contrast)
  }

  // In a periodic region a moving mark may agree in one band while a snapshot
  // indicator appears in another. Keep the old row when only the incoming
  // sample breaks that band's agreement at both screen positions.
  private fun incomingOverlay(y: Int, newY: Int): Boolean {
    if (y !in currentBody.top until currentBody.bottom ||
        newY !in previousBody.top until previousBody.bottom) return false
    var movingDetail = false
    for (band in old.bands.indices) {
      val before = old.bands[band]
      val after = next.bands[band]
      val value = before[y]
      if (value == after[newY]) {
        if (value != before[newY] && value != after[y]) movingDetail = true
      } else if (value != before[newY] || value != after[y]) {
        return false
      }
    }
    return movingDetail
  }

  private fun gutterCut(
    previous: PixelBuffer, current: PixelBuffer, x: Int, width: Int, cut: Int, aligned: StitchBody, shift: Int
  ): Int? {
    val required = afterGutterChanges(previous, current, x, width, cut, previousBody.bottom, shift)
    if (required <= aligned.bottom) return required

    // A full-display footer can extend across the reported horizontal bounds.
    // Establish that the gutter agrees on the whole clean overlap before
    // allowing any of its differing pixels to switch to the incoming frame.
    if (required - shift > currentBody.bottom ||
        afterGutterChanges(previous, current, x, width, aligned.top, aligned.bottom, shift) != aligned.top) {
      return null
    }
    val before = IntArray(width)
    val displaced = IntArray(width)
    val fixed = IntArray(width)
    for (y in aligned.bottom until required) {
      if (y % 16 == 0) checkActive()
      previous.getPixels(before, 0, width, x, y, width, 1)
      current.getPixels(displaced, 0, width, x, y - shift, width, 1)
      if (before.contentEquals(displaced)) continue

      // The same footer row must recur in the matched pane and at every
      // disputed exterior pixel. A moving document rule agrees under shift.
      val peer = currentBody.bottom - (previousBody.bottom - y)
      if (peer !in currentBody.top until currentBody.bottom ||
          old.whole[y] == next.whole[y - shift] || old.whole[y] != next.whole[peer]) return null
      current.getPixels(fixed, 0, width, x, peer, width, 1)
      for (i in before.indices) if (before[i] != displaced[i] && before[i] != fixed[i]) return null
    }
    return cut
  }

  private fun afterGutterChanges(
    previous: PixelBuffer, current: PixelBuffer, x: Int, width: Int, start: Int, end: Int, shift: Int
  ): Int {
    if (width == 0 || start == end) return start
    val chunk = minOf(16, end - start)
    val before = IntArray(width * chunk)
    val after = IntArray(before.size)
    var bottom = end
    while (bottom > start) {
      checkActive()
      val rows = minOf(chunk, bottom - start)
      val y = bottom - rows
      previous.getPixels(before, 0, width, x, y, width, rows)
      current.getPixels(after, 0, width, x, y - shift, width, rows)
      for (i in width * rows - 1 downTo 0) if (before[i] != after[i]) return y + i / width + 1
      bottom = y
    }
    return start
  }
}
