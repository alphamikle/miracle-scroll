package app.miraclescroll.util

import android.graphics.Bitmap
import kotlin.math.abs

/** Proves which side owns the overlap when stationary paint transmits the scrolling pixels. */
internal object StitchPaintedEdges {
  private enum class Edge { CLEAR, FIXED, TRANSLUCENT }

  fun verify(
    previous: Bitmap, current: Bitmap, old: StitchRows, next: StitchRows, oldBody: StitchBody,
    newBody: StitchBody, motion: StitchRasterOverlap.Match, previousSample: StatusBarSample? = null,
    currentSample: StatusBarSample? = null, checkActive: () -> Unit
  ): StitchRasterOverlap.Match? {
    val shift = motion.shift
    val top = maxOf(oldBody.top, newBody.top + shift)
    val bottom = minOf(oldBody.bottom, newBody.bottom + shift)
    val minimum = maxOf(24, minOf(oldBody.height, newBody.height) / 18)
    // A continuous, full-width native run must enclose the join and intersect the
    // independent moving landmarks. Only the incoming head and outgoing tail may differ.
    var run = top
    var best = StitchBody(top, top)
    var interior = StitchBody(top, top)
    for (y in top..bottom) {
      if (y % 64 == 0) checkActive()
      if (y < bottom && old.whole[y] == next.whole[y - shift]) continue
      val bracket = StitchBody(maxOf(run, motion.interior.top), minOf(y, motion.interior.bottom))
      if (bracket.height >= minimum && bracket.height > interior.height) {
        best = StitchBody(run, y)
        interior = bracket
      }
      run = y + 1
    }
    if (interior.height < minimum) return null
    val middle = interior.top + interior.height / 2
    if (!movingDetail(old, next, best.top, middle, shift, checkActive) ||
        !movingDetail(old, next, middle, best.bottom, shift, checkActive)) return null
    // An authenticated client pair is authoritative for the status strip, including
    // when steady opaque system ink makes the two display edges appear consistent.
    // Motion, the clean corridor, cut ownership and output still use display pixels.
    val paired = previousSample != null && currentSample != null && previousSample.height == currentSample.height &&
      previousSample.fits(previous) && currentSample.fits(current)
    val before = if (paired) previousSample else null
    val after = if (paired) currentSample else null
    val head = edge(current, previous, top - shift, best.top - shift, shift, after, before, checkActive) ?: return null
    val tail = edge(previous, current, best.bottom, bottom, -shift, before, after, checkActive) ?: return null
    if (head != Edge.TRANSLUCENT && tail != Edge.TRANSLUCENT) return null
    return motion.copy(interior = interior, needsPaintProof = false)
  }

  private fun movingDetail(
    old: StitchRows, next: StitchRows, start: Int, end: Int, shift: Int, checkActive: () -> Unit
  ): Boolean {
    var bands = 0
    for (band in old.bands.indices) {
      val a = old.bands[band]
      val b = next.bands[band]
      var transitions = 0
      for (y in start + 1 until end) {
        if (y % 64 == 0) checkActive()
        if (a[y] != a[y - 1] && (a[y] != b[y] || b[y - shift] != a[y - shift])) {
          if (++transitions == 2) break
        }
      }
      if (transitions >= 2 && ++bands >= 2) return true
    }
    return false
  }

  // The source kept at the join shows the unpainted document. At the same screen
  // position the two captures show this viewport paint over two different backgrounds.
  // Check every native pixel of the discarded band against both observations.
  private fun edge(
    source: Bitmap, other: Bitmap, top: Int, bottom: Int, offset: Int,
    sourceSample: StatusBarSample?, otherSample: StatusBarSample?, checkActive: () -> Unit
  ): Edge? {
    if (top >= bottom) return Edge.CLEAR
    val width = source.width
    val painted = IntArray(width * 9)
    val aligned = IntArray(painted.size)
    val fixed = IntArray(painted.size)
    // On a short scroll, both aligned pixels can still be inside the same edge.
    val otherFixed = if (abs(offset) < bottom - top) IntArray(painted.size) else null
    val transmissions = DoubleArray(width / 8)
    val needsModel = BooleanArray(transmissions.size)
    val tintedRows = IntArray(4)
    val wholeRow = 1 shl tintedRows.size
    var fixedRows = 0
    var active = 0
    var witnessed = 0
    // Follow paint from the exposed document toward the viewport edge.
    for (distance in 0 until bottom - top step 8) {
      checkActive()
      val count = minOf(8, bottom - top - distance)
      val start = if (offset > 0) bottom - distance - count else top + distance
      val above = if (start > 0) 1 else 0
      source.getPixels(painted, 0, width, 0, start - above, width, count + above)
      other.getPixels(fixed, 0, width, 0, start - above, width, count + above)
      other.getPixels(aligned, above * width, width, 0, start + offset, width, count)
      sourceSample?.copyClientRows(painted, 0, start - above, count + above)
      otherSample?.copyClientRows(fixed, 0, start - above, count + above)
      otherSample?.copyClientRows(aligned, above * width, start + offset, count)
      if (otherFixed != null) {
        source.getPixels(otherFixed, above * width, width, 0, start + offset, width, count)
        sourceSample?.copyClientRows(otherFixed, above * width, start + offset, count)
      }
      for (index in 0 until count) {
        val row = if (offset > 0) count - 1 - index else index
        val from = (row + above) * width
        val bothAtEdge = start + row + offset in top until bottom
        var changed = 0
        var evidence = 0
        var tinted = 0
        var exposedLanes = 0
        var unexplainedPatch = false
        var stationaryInk = false
        for (x in 0 until width) {
          val i = from + x
          val p = painted[i]
          val a = aligned[i]
          val f = fixed[i]
          val lane = 1 shl (4 * x / width)
          if (!possiblePaint(p, a, f)) {
            if (!bothAtEdge || otherFixed == null || !possiblePaint(a, p, otherFixed[i])) return null
          }
          if (!StitchRasterOverlap.colorsAgree(p, a, 3)) {
            changed = changed or lane or wholeRow
            if (!StitchRasterOverlap.colorsAgree(p, f, 3)) {
              evidence = evidence or lane
            } else if (i >= width && !StitchRasterOverlap.colorsAgree(p, painted[i - width], 16) &&
                StitchRasterOverlap.colorsAgree(painted[i - width], fixed[i - width], 3)) {
              stationaryInk = true
              evidence = evidence or lane
            }
          }
          if (x + 8 > width || x % 8 != 0) continue
          if (!StitchRasterOverlap.colorsAgree(p, painted[i + 7], 24) &&
              (i until i + 8).all { painted[it] == aligned[it] } &&
              (i until i + 8).any { !StitchRasterOverlap.colorsAgree(painted[it], fixed[it], 6) }) {
            exposedLanes = exposedLanes or lane
          }
          val gain = strokeTransmission(painted, aligned, fixed, i)
          transmissions[x / 8] = gain
          if (gain > 0) evidence = evidence or lane or wholeRow
          if (gain in 0.0625..0.9375) tinted = tinted or lane
          needsModel[x / 8] = gain == 0.0 && (i until i + 8).all { j ->
            !StitchRasterOverlap.colorsAgree(painted[j], aligned[j], 3) &&
              !StitchRasterOverlap.colorsAgree(painted[j], fixed[j], 6) &&
              !(bothAtEdge && otherFixed != null && StitchRasterOverlap.colorsAgree(aligned[j], otherFixed[j], 3))
          }
          if (needsModel[x / 8]) unexplainedPatch = true
          if (StitchRasterOverlap.colorsAgree(p, f, 3) &&
              StitchRasterOverlap.colorsAgree(painted[i + 7], fixed[i + 7], 3) &&
              !StitchRasterOverlap.colorsAgree(p, painted[i + 7], 16) &&
              (!StitchRasterOverlap.colorsAgree(p, a, 12) ||
                !StitchRasterOverlap.colorsAgree(painted[i + 7], aligned[i + 7], 12))) {
            stationaryInk = true
            evidence = evidence or lane
          }
        }
        // Native strokes exposed without attenuation in separate columns rule out
        // a common wash. A contradictory patch beside them needs its own evidence.
        if (exposedLanes.countOneBits() >= 2 && unexplainedPatch &&
            !coherentShapes(painted, aligned, fixed, from, width, transmissions, needsModel)) return null
        // Establish the inner edge independently in each affected quarter. A fixed
        // panel farther out cannot explain an isolated caption on clean paper. Once
        // reached, the panel can also cover flat rows all the way to the viewport edge.
        if ((active and changed.inv() and witnessed.inv()) != 0) return null
        if (stationaryInk || tinted != 0) evidence = evidence or wholeRow
        witnessed = witnessed or (evidence and changed)
        active = changed
        for (lane in tintedRows.indices) if (tinted and (1 shl lane) != 0) tintedRows[lane]++
        if (stationaryInk) fixedRows++
      }
    }
    if ((active and witnessed.inv()) != 0) return null
    return when {
      tintedRows.count { it >= 4 } >= 2 -> Edge.TRANSLUCENT
      fixedRows >= 4 -> Edge.FIXED
      else -> null
    }
  }

  // A rounded translucent control may expose moving document on both sides. Clear
  // native blocks separate its horizontal span from other disputed content. A flat
  // patch in that span must follow the same RGB transfer as its best resolved stroke.
  private fun coherentShapes(
    painted: IntArray, aligned: IntArray, fixed: IntArray, row: Int, width: Int,
    transmissions: DoubleArray, needsModel: BooleanArray
  ): Boolean {
    val offsets = DoubleArray(3)
    var first = 0
    var witness = -1
    var contrast = 0
    var disputed = false
    for (block in 0..transmissions.size) {
      val x = row + block * 8
      if (block < transmissions.size && !(x until x + 8).all { painted[it] == aligned[it] }) {
        if (needsModel[block]) disputed = true
        if (transmissions[block] > 0) {
          val strength = (0..16 step 8).maxOf { bit ->
            abs((aligned[x] ushr bit and 255) - (aligned[x + 7] ushr bit and 255))
          }
          if (strength > contrast) {
            contrast = strength
            witness = block
          }
        }
        continue
      }
      if (disputed) {
        val end = if (block == transmissions.size) row + width else x
        var sample = row + witness * 8
        var gain = transmissions.getOrNull(witness) ?: 0.0
        // Sparse text can straddle every eight-pixel block boundary on a
        // scanline. Use the same transmission test at the intervening offsets
        // within this shape; never borrow evidence from another control.
        if (witness < 0) {
          val start = row + first * 8
          for (at in start..end - 8) {
            if ((at - start) % 8 == 0) continue
            val candidate = strokeTransmission(painted, aligned, fixed, at)
            if (candidate <= 0.0) continue
            val strength = (0..16 step 8).maxOf { bit ->
              abs((aligned[at] ushr bit and 255) - (aligned[at + 7] ushr bit and 255))
            }
            if (strength > contrast) {
              sample = at
              gain = candidate
              contrast = strength
            }
          }
          if (gain <= 0.0) return false
        }
        val opacity = 1 - gain
        for (channel in offsets.indices) {
          val bit = channel * 8
          val offset = (painted[sample] ushr bit and 255) - gain * (aligned[sample] ushr bit and 255)
          if (offset < -3 || offset > 255 * opacity + 3) return false
          offsets[channel] = offset.coerceIn(0.0, 255 * opacity)
        }
        if (!fitsPaint(painted, aligned, fixed, row + first * 8, sample + 8, 1, opacity, offsets) ||
            !fitsPaint(painted, aligned, fixed, end - 1, sample - 1, -1, opacity, offsets)) return false
      }
      first = block + 1
      witness = -1
      contrast = 0
      disputed = false
    }
    return true
  }

  // Coverage can increase from either antialiased outline toward the measured fill.
  // Each native channel constrains the same coverage. The other capture must also
  // be producible by this paint at that screen position for some legal background.
  private fun fitsPaint(
    painted: IntArray, aligned: IntArray, fixed: IntArray, start: Int, end: Int, step: Int,
    opacity: Double, offsets: DoubleArray
  ): Boolean {
    var minimum = 0.0
    var i = start
    while (i != end) {
      if (!StitchRasterOverlap.colorsAgree(painted[i], fixed[i], 3)) {
        val priorMinimum = minimum
        var maximum = 1.0
        for (channel in offsets.indices) {
          val bit = channel * 8
          val base = aligned[i] ushr bit and 255
          val observed = (painted[i] ushr bit and 255) - base
          val peer = fixed[i] ushr bit and 255
          val ink = offsets[channel]
          val delta = ink - opacity * base
          if (abs(delta) < 1e-8) {
            if (abs(observed) > 3) return false
          } else {
            val low = (observed - 3) / delta
            val high = (observed + 3) / delta
            minimum = maxOf(minimum, minOf(low, high))
            maximum = minOf(maximum, maxOf(low, high))
          }
          if (ink > 0) maximum = minOf(maximum, (peer + 3) / ink)
          val room = 255 * opacity - ink
          if (room > 0) maximum = minOf(maximum, (255 - peer + 3) / room)
        }
        if (minimum > maximum + 1e-9) {
          // Inside an established fill, antialiased light/dark labels add another layer.
          // Require one common coverage for RGB and a legal background in both frames.
          if (priorMinimum < 0.9 || !labelOverFill(painted[i], aligned[i], fixed[i], opacity, offsets)) return false
          minimum = 1.0
        }
      }
      i += step
    }
    return true
  }

  private fun labelOverFill(pixel: Int, base: Int, peer: Int, opacity: Double, offsets: DoubleArray): Boolean {
    for (ink in intArrayOf(0, 255)) {
      var low = 0.0
      var high = 1.0
      for (channel in offsets.indices) {
        val bit = channel * 8
        val gain = 1 - opacity
        val fill = offsets[channel] + gain * (base ushr bit and 255)
        val contrast = abs(fill - ink)
        if (contrast < 8) return false
        val observed = abs((pixel ushr bit and 255) - ink)
        val other = abs((peer ushr bit and 255) - ink)
        val strongest = maxOf(abs(offsets[channel] - ink), abs(offsets[channel] + gain * 255 - ink))
        val weakest = strongest - gain * 255
        low = maxOf(low, (observed - 3) / contrast, (other - 3) / strongest)
        high = minOf(high, (observed + 3) / contrast)
        if (weakest > 0) high = minOf(high, (other + 3) / weakest)
      }
      if (low <= high) return true
    }
    return false
  }

  /** Check the screen interval which the proposed cut would copy from both captures. */
  fun duplicatesControl(
    previous: Bitmap, current: Bitmap, oldBody: StitchBody, newBody: StitchBody, shift: Int, cut: Int,
    checkActive: () -> Unit
  ): Boolean {
    val width = previous.width
    val size = 12
    val top = maxOf(cut - shift, oldBody.top, newBody.top)
    val end = minOf(cut, oldBody.bottom, newBody.bottom)
    val old = IntArray(size * width)
    val next = IntArray(old.size)
    val olderDocument = IntArray(old.size)
    val newerDocument = IntArray(old.size)
    for (y in top..end - size step size / 2) {
      checkActive()
      val olderVisible = y + shift >= oldBody.top && y + shift + size <= oldBody.bottom
      val newerVisible = y - shift >= newBody.top && y - shift + size <= newBody.bottom
      previous.getPixels(old, 0, width, 0, y, width, size)
      current.getPixels(next, 0, width, 0, y, width, size)
      if (olderVisible) previous.getPixels(olderDocument, 0, width, 0, y + shift, width, size)
      if (newerVisible) current.getPixels(newerDocument, 0, width, 0, y - shift, width, size)
      for (x in 0..width - size step size / 2) {
        if (old[x] != next[x]) continue
        var horizontal = 0
        var vertical = 0
        var olderDisputes = 0
        var newerDisputes = 0
        var fixed = true
        patch@ for (row in 0 until size) for (column in 0 until size) {
          val i = row * width + x + column
          val pixel = old[i]
          if (pixel != next[i]) {
            fixed = false
            break@patch
          }
          if (column > 0 && !StitchRasterOverlap.colorsAgree(pixel, old[i - 1], 16)) horizontal++
          if (row > 0 && !StitchRasterOverlap.colorsAgree(pixel, old[i - width], 16)) vertical++
          if (olderVisible && !StitchRasterOverlap.colorsAgree(pixel, olderDocument[i], 8)) olderDisputes++
          if (newerVisible && !StitchRasterOverlap.colorsAgree(pixel, newerDocument[i], 8)) newerDisputes++
        }
        // Flat paper and one-dimensional rules do not identify a control. A repeated
        // document glyph can be corroborated at a displaced placement. When neither
        // placement is visible, copying the same textured patch twice is ambiguous.
        if (fixed && horizontal >= 4 && vertical >= 4 &&
            (!olderVisible || olderDisputes >= size) && (!newerVisible || newerDisputes >= size)) return true
      }
    }
    return false
  }

  // For a shared stationary paint, P = t*A + K and F = t*U + K in every channel.
  // A is the aligned native document, U is the other background under this paint.
  // Intersect the possible transmissions for all channels with 0..255 bounds on U
  // and 0..255*(1-t) bounds on the premultiplied paint K. Allow compositor rounding.
  private fun possiblePaint(painted: Int, aligned: Int, fixed: Int): Boolean {
    if (painted == aligned || painted == fixed) return true
    if (painted ushr 24 != 255 || aligned ushr 24 != 255 || fixed ushr 24 != 255) return false
    var lower = 0.0
    var upper = 1.0
    for (bit in 0..16 step 8) {
      val p = painted ushr bit and 255
      val a = aligned ushr bit and 255
      val f = fixed ushr bit and 255
      if (a > 0) {
        lower = maxOf(lower, (p - f - 2).toDouble() / a)
        upper = minOf(upper, (p + 2).toDouble() / a)
      } else if (p > f + 2) return false
      if (a < 255) {
        lower = maxOf(lower, (f - p - 2).toDouble() / (255 - a))
        upper = minOf(upper, (255 - p + 2).toDouble() / (255 - a))
      } else if (f > p + 2) return false
    }
    return lower <= upper
  }

  // The same non-opaque paint must preserve a textured native stroke across eight
  // consecutive pixels. A flat fill, an opaque button or a stationary mark cannot vote.
  private fun strokeTransmission(painted: IntArray, aligned: IntArray, fixed: IntArray, i: Int): Double {
    val end = i + 7
    val a = aligned[i]
    val p = painted[i]
    var channel = 0
    var contrast = 0
    for (bit in 0..16 step 8) {
      val delta = (aligned[end] ushr bit and 255) - (a ushr bit and 255)
      if (abs(delta) > abs(contrast)) {
        contrast = delta
        channel = bit
      }
    }
    if (abs(contrast) < 32) return 0.0
    val observed = (painted[end] ushr channel and 255) - (p ushr channel and 255)
    val gain = observed.toDouble() / contrast
    if (gain <= 0.0 || abs(observed) < 2 || abs(contrast) - abs(observed) < 2) return 0.0
    var changed = 0
    for (j in i..end) {
      if (!StitchRasterOverlap.colorsAgree(painted[j], fixed[j], 6)) changed++
      for (bit in 0..16 step 8) {
        val expected = gain * ((aligned[j] ushr bit and 255) - (a ushr bit and 255))
        val actual = (painted[j] ushr bit and 255) - (p ushr bit and 255)
        if (abs(actual - expected) > 3) return 0.0
      }
    }
    return if (changed >= 2) gain else 0.0
  }
}
