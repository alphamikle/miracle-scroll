package app.miraclescroll.util

import kotlin.math.abs

/** Secondary motion evidence for content repainted between captures. Coordinates are native rows. */
internal object StitchRasterOverlap {
  data class Match(val shift: Int, val interior: StitchBody, val needsPaintProof: Boolean = false)
  private data class Anchor(val row: Int, val lane: Int, val shift: Int)

  private const val LANES = 4
  private const val CELLS = 8
  private const val COLUMNS = LANES * CELLS
  private const val TAPS = 6
  private const val PATCH_ROWS = 5

  fun find(
    previous: PixelBuffer, current: PixelBuffer, oldBody: StitchBody, newBody: StitchBody, checkActive: () -> Unit
  ): Match? {
    val height = minOf(oldBody.height, newBody.height)
    if (height < 64 || previous.width < COLUMNS) return null
    val step = (height / 260).coerceIn(2, 5)
    val patchHeight = (PATCH_ROWS - 1) * step + 1
    val before = profile(previous, oldBody, checkActive)
    val after = profile(current, newBody, checkActive)
    val slots = (newBody.height / 28).coerceIn(16, 36)
    val available = newBody.height - patchHeight + 1
    val costs = IntArray(oldBody.height - patchHeight + 1)
    val anchors = mutableListOf<Anchor>()
    for (lane in 0 until LANES) {
      val x = lane * CELLS
      for (slot in 0 until slots) {
        checkActive()
        val rows = (slot * available / slots) until ((slot + 1) * available / slots)
        val y = rows.maxByOrNull { texture(after, it, x, step) } ?: continue
        val strength = texture(after, y, x, step)
        // Five rows of eight cells must carry both horizontal and vertical detail.
        if (strength < 4 * CELLS * (PATCH_ROWS - 1)) continue
        val limit = strength * 9 / 20
        var best = 0
        for (at in costs.indices) {
          if (at % 256 == 0) checkActive()
          costs[at] = distance(before, at, after, y, x, step, limit * 2 + CELLS * PATCH_ROWS)
          if (costs[at] < costs[best]) best = at
        }
        if (costs[best] > limit) continue
        // Adjacent rows sample the same glyph edge. Any other comparable placement makes
        // this patch unusable, including a repeat on the opposite side of the prediction.
        val rivalLimit = costs[best] * 5 / 3 + CELLS * (PATCH_ROWS - 1)
        if (costs.indices.any { abs(it - best) > 2 && costs[it] <= rivalLimit }) continue
        anchors.add(Anchor(newBody.top + y, lane, oldBody.top + best - newBody.top - y))
      }
    }

    val shift = anchors.filter { it.shift > 0 }.groupingBy { it.shift }.eachCount()
      .maxByOrNull { it.value }?.key ?: return null
    val agreeing = anchors.filter { abs(it.shift - shift) <= 1 }
    val span = maxOf(2 * patchHeight, height / 18)
    val lanes = agreeing.groupBy { it.lane }.values.filter { it.size >= 3 }.map { group ->
      StitchBody(group.minOf { it.row } + patchHeight, group.maxOf { it.row })
    }
    // Bracket the cut above and below independently in at least two columns.
    var bracket: StitchBody? = null
    for (i in lanes.indices) for (j in 0 until i) {
      val range = StitchBody(maxOf(lanes[i].top, lanes[j].top), minOf(lanes[i].bottom, lanes[j].bottom))
      if (range.height >= span && range.height > (bracket?.height ?: 0)) bracket = range
    }
    val interior = bracket ?: return null

    // A differently scrolling or stationary sibling invalidates a full-width cut.
    // Fixed chrome outside the moving landmarks can legitimately stay in place.
    val rivals = anchors.filter { abs(it.shift - shift) > 2 && (it.shift > 0 || it.row in interior.top..interior.bottom) }
    for (anchor in rivals) {
      val peers = rivals.filter { abs(it.shift - anchor.shift) <= 1 }
      if (peers.size < 3) continue
      val extent = peers.maxOf { it.row } - peers.minOf { it.row }
      if (extent >= span || (extent >= patchHeight && 2 * peers.size >= agreeing.size)) return null
    }
    val offset = shift + newBody.top - oldBody.top
    val covered = agreesAcrossOverlap(before, after, offset, step, checkActive)
    if (stationaryDetail(previous, current, oldBody, interior, shift, checkActive)) return null
    val adjacent = agreeing.filter { it.shift != shift }.groupingBy { it.shift }.eachCount()
    val neighbor = adjacent.maxByOrNull { it.value }
    val nearest = if (neighbor != null && 4 * neighbor.value >= agreeing.size) {
      if (adjacent.size > 1 && 4 * adjacent.values.min() >= agreeing.size) return null
      nearestRow(previous, current, interior, minOf(shift, neighbor.key), checkActive) ?: return null
    } else shift
    // A stationary result ends the capture before a seam can verify any edge paint.
    if (nearest == 0 && !covered) return null
    return Match(nearest, StitchBody(nearest + interior.top, nearest + interior.bottom), needsPaintProof = !covered)
  }

  // One shared photo or card can contain many unique patches on otherwise unrelated pages.
  // Sample the rest of the proposed overlap too, counting detail in either observation.
  private fun agreesAcrossOverlap(
    before: IntArray, after: IntArray, offset: Int, step: Int, checkActive: () -> Unit
  ): Boolean {
    val top = maxOf(0, -offset)
    val bottom = minOf(after.size / COLUMNS, before.size / COLUMNS - offset)
    val inset = (bottom - top) / 12
    val last = bottom - inset - 1 - (PATCH_ROWS - 1) * step
    var total = 0
    var agreements = 0
    var firstDetail = bottom
    var lastDetail = top
    for (lane in 0 until LANES) {
      checkActive()
      val x = lane * CELLS
      var detail = 0
      var matches = 0
      for (y in top + inset..last step (3 * step)) {
        val strength = maxOf(texture(after, y, x, step), texture(before, y + offset, x, step))
        if (strength < 4 * CELLS * (PATCH_ROWS - 1)) continue
        detail++
        val limit = strength * 2 / 3
        if (distance(before, y + offset, after, y, x, step, limit) <= limit) {
          matches++
          firstDetail = minOf(firstDetail, y)
          lastDetail = maxOf(lastDetail, y + (PATCH_ROWS - 1) * step + 1)
        }
      }
      if (detail >= 6 && 3 * matches < detail) return false
      total += detail
      agreements += matches
    }
    // Blank paper outside a single moving island supplies no further motion evidence.
    return total >= 6 && 3 * agreements >= 2 * total && 2 * (lastDetail - firstDetail) >= bottom - top
  }

  // Resolve a split vote between consecutive scanlines using native color on the moving
  // document. The sign of the squared-error difference chooses the nearer integer.
  private fun nearestRow(
    previous: PixelBuffer, current: PixelBuffer, interior: StitchBody, lower: Int, checkActive: () -> Unit
  ): Int? {
    val width = previous.width
    val old = IntArray(9 * width)
    val next = IntArray(8 * width)
    var preference = 0L
    val bottom = minOf(interior.bottom, previous.height - lower - 1)
    for (y in maxOf(interior.top, -lower) until bottom step 8) {
      checkActive()
      val count = minOf(8, bottom - y)
      previous.getPixels(old, 0, width, 0, y + lower, width, count + 1)
      current.getPixels(next, 0, width, 0, y, width, count)
      for (i in 0 until count * width) {
        val a = old[i]
        val b = old[i + width]
        if (colorsAgree(a, b, 11)) continue
        var advantage = 0
        for (bit in 0..16 step 8) {
          val lo = a ushr bit and 255
          val hi = b ushr bit and 255
          val sample = next[i] ushr bit and 255
          if (sample < minOf(lo, hi) - 3 || sample > maxOf(lo, hi) + 3) {
            advantage = 0
            break
          }
          advantage += (hi - lo) * (2 * sample - lo - hi)
        }
        preference += advantage
      }
    }
    return when {
      preference > 0 -> lower + 1
      preference < 0 -> lower
      else -> null
    }
  }

  // A sidebar may occupy less than one sampling cell. Look for a native column whose
  // detailed transitions stayed at the same screen position but contradict the shift.
  private fun stationaryDetail(
    previous: PixelBuffer, current: PixelBuffer, body: StitchBody, interior: StitchBody, shift: Int, checkActive: () -> Unit
  ): Boolean {
    val top = maxOf(body.top, interior.top, 1 - shift)
    val bottom = minOf(body.bottom, interior.bottom, previous.height - shift - 1)
    val width = previous.width
    val pixels = IntArray(5 * width)
    val last = IntArray(width)
    val transitions = IntArray(width) { -1 }
    val firstConflict = IntArray(width) { bottom }
    val conflicts = IntArray(width)
    for (y in top until bottom step maxOf(1, (bottom - top) / 96)) {
      checkActive()
      previous.getPixels(pixels, 0, width, 0, y, width, 1)
      current.getPixels(pixels, width, width, 0, y, width, 1)
      previous.getPixels(pixels, 2 * width, width, 0, y + shift - 1, width, 3)
      for (x in 0 until width) {
        val fixed = pixels[x]
        if (!colorsAgree(fixed, pixels[width + x], 3)) {
          transitions[x] = -1
          firstConflict[x] = bottom
          conflicts[x] = 0
          continue
        }
        if (transitions[x] < 0) transitions[x] = 0
        else if (!colorsAgree(fixed, last[x], 11)) transitions[x]++
        last[x] = fixed
        if (!colorsAgree(fixed, pixels[3 * width + x], 24) &&
            !colorsAgree(fixed, pixels[2 * width + x], 24) && !colorsAgree(fixed, pixels[4 * width + x], 24)) {
          if (conflicts[x]++ == 0) firstConflict[x] = y
          if (conflicts[x] >= 3 && transitions[x] >= 4 && y - firstConflict[x] >= interior.height / 3) return true
        }
      }
    }
    return false
  }

  fun colorsAgree(a: Int, b: Int, tolerance: Int): Boolean = a == b || (a ushr 24 == b ushr 24 &&
    abs((a ushr 16 and 255) - (b ushr 16 and 255)) <= tolerance &&
    abs((a ushr 8 and 255) - (b ushr 8 and 255)) <= tolerance &&
    abs((a and 255) - (b and 255)) <= tolerance)

  /** Verify the entire proposed overlap before either kind of seam may use raster motion. */
  fun supportsCut(
    previous: PixelBuffer, current: PixelBuffer, oldRows: StitchRows, newRows: StitchRows,
    oldBody: StitchBody, newBody: StitchBody, match: Match,
    fixedRules: BooleanArray, checkActive: () -> Unit
  ): Boolean {
    val dy = match.shift
    val top = maxOf(newBody.top, oldBody.top - dy)
    val bottom = minOf(newBody.bottom, oldBody.bottom - dy)
    if (bottom <= top) return false
    val length = bottom - top
    val width = previous.width
    val xs = IntArray(Long.SIZE_BITS) { (it.toLong() * (width - 1) / (Long.SIZE_BITS - 1)).toInt() }
    val disputed = LongArray(length)
    val movingDetail = IntArray(length)
    val header = IntArray(length)
    val footer = IntArray(length)
    val tint = IntArray(length)
    val aligned = IntArray(width * 10)
    val incoming = IntArray(width * 10)
    val headerPeer = IntArray(width * 8)
    val footerPeer = IntArray(headerPeer.size)
    for (start in 0 until length step 8) {
      checkActive()
      val n = minOf(8, length - start)
      val y = top + start
      val oldY = y + dy
      val first = maxOf(0, oldY - 1)
      val end = minOf(previous.height, oldY + n + 1)
      val newFirst = maxOf(0, y - 1)
      val newEnd = minOf(current.height, y + n + 1)
      previous.getPixels(aligned, 0, width, 0, first, width, end - first)
      current.getPixels(incoming, 0, width, 0, newFirst, width, newEnd - newFirst)
      previous.getPixels(headerPeer, 0, width, 0, y, width, n)
      current.getPixels(footerPeer, 0, width, 0, oldY, width, n)
      for (row in 0 until n) {
        if (fixedRules[y + row] || fixedRules[oldY + row]) continue
        val here = oldY + row - first
        val above = maxOf(0, here - 1) * width
        val below = minOf(end - first - 1, here + 1) * width
        val ny = y + row - newFirst
        val newAbove = maxOf(0, ny - 1) * width
        val newBelow = minOf(newEnd - newFirst - 1, ny + 1) * width
        for (i in xs.indices) {
          val x = xs[i]
          val pixel = incoming[ny * width + x]
          val oldPixel = aligned[here * width + x]
          if (pixel == oldPixel || withinRowColors(pixel, aligned[above + x], oldPixel, aligned[below + x]) ||
              withinRowColors(oldPixel, incoming[newAbove + x], pixel, incoming[newBelow + x], halfRow = true)) {
            if (!colorsAgree(aligned[above + x], aligned[below + x], 11) &&
                !colorsAgree(pixel, incoming[ny * width + minOf(x + 2, width - 1)], 11) &&
                (!colorsAgree(pixel, headerPeer[row * width + x], 11) || !colorsAgree(oldPixel, footerPeer[row * width + x], 11))) {
              movingDetail[start + row]++
            }
            continue
          }
          disputed[start + row] = disputed[start + row] or (1L shl i)
          tint[start + row] = tint[start + row] or weakTint(pixel, oldPixel)
          if (colorsAgree(pixel, headerPeer[row * width + x], 6)) header[start + row]++
          if (colorsAgree(oldPixel, footerPeer[row * width + x], 6)) footer[start + row]++
        }
      }
    }

    val head = edgeLength(disputed, header, tint, current, top, 1, xs, checkActive)
    val foot = edgeLength(disputed, footer, tint, previous, bottom + dy - 1, -1, xs, checkActive)
    if (head + foot >= length) return false
    var firstChange = length
    var lastChange = -1
    var changedColumns = 0L
    // The color envelope samples a neighboring native row at each verified panel edge.
    // A reported viewport can include a scanline from an adjacent system panel.
    // Exclude it only when the same fixed surface continues outside both frames' viewports.
    val firstBody = when {
      head > 0 -> head + 1
      top == newBody.top && fixedBoundary(oldRows, newRows, top, -1) -> 1
      else -> 0
    }
    val endBody = when {
      foot > 0 -> length - foot - 1
      bottom + dy == oldBody.bottom && fixedBoundary(oldRows, newRows, bottom + dy - 1, 1) -> length - 1
      else -> length
    }
    if (endBody <= firstBody) return false
    // The exposed document must corroborate motion at both ends. A single
    // moving rectangle surrounded by silent paper does not identify the page.
    val edgeBand = (endBody - firstBody) / 5
    val leading = firstBody until firstBody + edgeBand
    val trailing = endBody - edgeBand until endBody
    val weakLeading = leading.count { movingDetail[it] >= 2 } < 3
    val weakTrailing = trailing.count { movingDetail[it] >= 2 } < 3
    if (weakLeading || weakTrailing) {
      // A smooth image can move intact without any sharp diagonal strokes at the
      // sampled columns. Require distinct full rows and verify the entire exposed
      // overlap at native resolution, including any caption beside the image.
      fun witnessed(band: IntRange): Boolean = movingRows(oldRows, newRows, top, band, dy) ||
        (!(weakLeading && weakTrailing) &&
          movingDivider(oldRows, newRows, current, top, band, dy, checkActive))
      if (weakLeading && !witnessed(leading)) return false
      if (weakTrailing && !witnessed(trailing)) return false
      // Short disputed strips have no multi-row panel proof in edgeLength.
      // A changed strip must not disappear merely because it touches the viewport edge.
      if (head in 1..7 && (top until top + head).any { oldRows.whole[it] != newRows.whole[it] }) return false
      if (foot in 1..7 && (bottom + dy - foot until bottom + dy).any { oldRows.whole[it] != newRows.whole[it] }) return false
      val exposed = StitchBody(top + firstBody, top + endBody + dy)
      return PanelOverlap.displacement(oldRows.whole, newRows.whole, exposed, checkActive) == dy &&
        PanelOverlap.cut(previous, current, oldRows.whole, newRows.whole, exposed, dy, checkActive) != null
    }
    for (i in firstBody until endBody) {
      // Isolated color samples at a rerasterized glyph edge do not by themselves
      // establish a second region. Retain horizontal rules and vertical strokes.
      val row = disputed[i]
      val adjacent = (row shl 1) or (row ushr 1) or disputed.getOrElse(i - 1) { 0L } or disputed.getOrElse(i + 1) { 0L }
      val bits = row and adjacent
      if (bits.countOneBits() < 2) continue
      firstChange = minOf(firstChange, i)
      lastChange = i
      changedColumns = changedColumns or bits
    }
    if (lastChange < 0) return true
    // A dynamic region needs moving document witnesses above and below. Blank margins
    // and a clean cut in the middle of a reused card cannot excuse different articles.
    return top + dy + firstChange >= match.interior.top && top + dy + lastChange < match.interior.bottom &&
      4 * (lastChange - firstChange + 1) <= length - head - foot &&
      Long.SIZE_BITS - changedColumns.countLeadingZeroBits() - changedColumns.countTrailingZeroBits() <= xs.size / 2
  }

  private fun fixedBoundary(old: StitchRows, next: StitchRows, row: Int, outward: Int): Boolean {
    val outside = row + outward
    if (outside !in old.whole.indices || outside !in next.whole.indices) return false
    val signature = old.whole[row]
    return next.whole[row] == signature && old.whole[outside] == signature && next.whole[outside] == signature &&
      old.whole[row - outward] != signature && next.whole[row - outward] != signature
  }

  // A section can end in empty padding and a divider instead of textured rows.
  // Require a unique displaced transition between two different flat surfaces.
  // The opposite edge must carry detail and PanelOverlap still verifies every pixel.
  private fun movingDivider(
    old: StitchRows, next: StitchRows, frame: PixelBuffer, top: Int, band: IntRange,
    shift: Int, checkActive: () -> Unit
  ): Boolean {
    val rows = next.whole
    val pixels = IntArray(frame.width)
    fun solid(y: Int): Boolean {
      frame.getPixels(pixels, 0, frame.width, 0, y, frame.width, 1)
      return pixels[0] ushr 24 == 255 && pixels.all { it == pixels[0] }
    }
    fun unique(a: LongArray, at: Int): Boolean {
      for (i in 1 until a.size) {
        if (i != at && a[i] == a[at] && a[i - 1] == a[at - 1]) return false
      }
      return true
    }
    val last = top + band.last
    for (start in top + band.first + 3..last - 3) {
      if (start % 64 == 0) checkActive()
      val before = rows[start - 1]
      if (rows[start] == before || rows[start - 2] != before || rows[start - 3] != before) continue
      if (old.whole[start] == rows[start] || rows[start + shift] == rows[start]) continue
      if (!solid(start - 1) || !solid(start)) continue
      for (end in start + 1..minOf(last - 2, start + 8)) {
        val after = rows[end]
        if (after == before) break
        if (!solid(end)) break
        if (after == rows[start] || rows[end + 1] != after || rows[end + 2] != after) continue
        if ((start - 3..end + 2).all { old.whole[it + shift] == rows[it] } &&
            unique(rows, start) && unique(old.whole, start + shift)) return true
        break
      }
    }
    return false
  }

  private fun movingRows(old: StitchRows, next: StitchRows, top: Int, band: IntRange, shift: Int): Boolean {
    val signatures = HashSet<Long>()
    for (i in band.first + 1..band.last) {
      val y = top + i
      val row = next.whole[y]
      if (row != old.whole[y + shift] || row == old.whole[y] || row == next.whole[y + shift]) continue
      // A cursor or one animated column can make a whole scanline unique.
      // Require the displaced transitions to span separated parts of the image.
      var first = -1
      var last = -1
      for (lane in next.bands.indices) {
        val a = old.bands[lane]
        val b = next.bands[lane]
        if (b[y] == b[y - 1] || b[y] == a[y] || b[y] == b[y + shift]) continue
        if (first < 0) first = lane
        last = lane
      }
      if (first < 0 || last - first < next.bands.size / 2 || next.bands[first][y] == next.bands[last][y]) continue
      signatures.add(row)
      if (signatures.size >= 12) return true
    }
    return false
  }

  private fun withinRowColors(pixel: Int, above: Int, center: Int, below: Int, halfRow: Boolean = false): Boolean {
    val tolerance = if (halfRow) 10 else 5
    for (bit in 0..16 step 8) {
      val p = pixel ushr bit and 255
      val a = above ushr bit and 255
      val b = center ushr bit and 255
      val c = below ushr bit and 255
      // Either frame can be the sharper observation. For reverse reconstruction
      // require a blend within half a row of the measured native center.
      val sample = if (halfRow) 2 * p - b else p
      if (sample < minOf(a, b, c) - tolerance || sample > maxOf(a, b, c) + tolerance) return false
    }
    return true
  }

  private fun weakTint(a: Int, b: Int): Int {
    var sign = 0
    for (bit in 0..16 step 8) {
      val difference = (a ushr bit and 255) - (b ushr bit and 255)
      if (abs(difference) > 12) return 3
      if (difference > 1) sign = sign or 1
      if (difference < -1) sign = sign or 2
    }
    return sign
  }

  // An opaque edge panel obscures document detail across the display. Require independent
  // evidence at the same screen position or a broad visible boundary in the proposed source.
  private fun edgeLength(
    rows: LongArray, peers: IntArray, tint: IntArray, source: PixelBuffer, edge: Int, direction: Int,
    xs: IntArray, checkActive: () -> Unit
  ): Int {
    fun index(offset: Int) = if (direction > 0) offset else rows.lastIndex - offset
    var count = 0
    var repeated = 0
    var total = 0
    while (count < rows.size) {
      val block = minOf(8, rows.size - count)
      var columns = 0L
      var changed = 0
      var fixed = 0
      for (j in count until count + block) {
        val at = index(j)
        columns = columns or rows[at]
        changed += rows[at].countOneBits()
        fixed += peers[at]
      }
      if (changed * 2 < block * xs.size || columns and 255L == 0L || columns ushr 56 == 0L) break
      total += changed
      repeated += fixed
      count += block
    }
    while (count < rows.size && rows[index(count)].countOneBits() * 3 >= xs.size) count++
    if (count < 8) return count
    val radius = maxOf(4, count / 8).coerceAtMost(24)
    // A compositor shadow can cross a matching scanline as its opacity rounds.
    // Extend only a proved panel, through weak changes of one sign. Stop at a
    // strong disagreement or three clear native rows.
    fun withShadow(): Int {
      var last = count
      var sign = 0
      for (i in count until minOf(rows.size, count + radius)) {
        if (i - last >= 3) break
        val at = index(i)
        if (rows[at] == 0L) continue
        sign = sign or tint[at]
        if (sign == 3) break
        last = i + 1
      }
      return last
    }
    if (repeated * 2 >= total && total > 0) return withShadow()
    val width = source.width
    val pair = IntArray(2 * width)
    val at = edge + direction * count
    for (y in maxOf(1, at - radius)..minOf(source.height - 1, at + radius)) {
      checkActive()
      source.getPixels(pair, 0, width, 0, y - 1, width, 2)
      if (!colorsAgree(pair[0], pair[width], 23) && !colorsAgree(pair[width - 1], pair.last(), 23) &&
          xs.count { !colorsAgree(pair[it], pair[width + it], 23) } * 4 >= xs.size * 3) return withShadow()
    }
    return 0
  }

  private fun profile(bitmap: PixelBuffer, body: StitchBody, checkActive: () -> Unit): IntArray {
    val width = bitmap.width
    val rows = IntArray(body.height * COLUMNS)
    val columns = IntArray(COLUMNS * TAPS) { ((2L * it + 1) * width / (2 * COLUMNS * TAPS)).toInt() }
    val pixels = IntArray(width * 8)
    for (top in 0 until body.height step 8) {
      checkActive()
      val count = minOf(8, body.height - top)
      bitmap.getPixels(pixels, 0, width, 0, body.top + top, width, count)
      for (y in 0 until count) for (x in 0 until COLUMNS) {
        var sum = 0
        for (tap in 0 until TAPS) {
          val pixel = pixels[y * width + columns[x * TAPS + tap]]
          sum += (77 * (pixel ushr 16 and 255) + 150 * (pixel ushr 8 and 255) + 29 * (pixel and 255) + 128) ushr 8
        }
        rows[(top + y) * COLUMNS + x] = (sum + TAPS / 2) / TAPS
      }
    }
    // Filter only the descriptors. The output always uses untouched bitmap rows.
    for (x in 0 until COLUMNS) {
      var above = rows[x]
      for (y in 1 until body.height - 1) {
        val i = y * COLUMNS + x
        val value = rows[i]
        rows[i] = (above + 2 * value + rows[i + COLUMNS] + 2) / 4
        above = value
      }
    }
    return rows
  }

  private fun texture(profile: IntArray, y: Int, x: Int, step: Int): Int {
    var vertical = 0
    var horizontal = 0
    for (row in 0 until PATCH_ROWS) {
      val start = (y + row * step) * COLUMNS + x
      for (cell in 0 until CELLS) {
        val i = start + cell
        if (row > 0) vertical += abs(profile[i] - profile[i - step * COLUMNS])
        if (cell > 0) horizontal += abs(profile[i] - profile[i - 1])
      }
    }
    return minOf(vertical, horizontal)
  }

  private fun distance(a: IntArray, ay: Int, b: IntArray, by: Int, x: Int, step: Int, limit: Int): Int {
    var cost = 0
    for (row in 0 until PATCH_ROWS) {
      val ai = (ay + row * step) * COLUMNS + x
      val bi = (by + row * step) * COLUMNS + x
      for (cell in 0 until CELLS) cost += abs(a[ai + cell] - b[bi + cell])
      if (cost > limit) break
    }
    return cost
  }
}
