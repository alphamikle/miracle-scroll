package app.miraclescroll.importflow

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Keep full vertical resolution. A single pixel of drift per reference frame would
// otherwise add up to entire missing lines in a long document.
const val RECORDING_COLUMNS = 64

/**
 * A display-oriented viewport at [timeUs] microseconds. [width] and [height] are
 * original pixel dimensions. Provide 64 unsigned luma bytes per row, top down,
 * sampled at x = floor((2 * column + 1) * width / 128). Keep the bytes unchanged.
 */
class RecordingSample @Throws(ImportFailure::class) constructor(
  val timeUs: Long,
  val width: Int,
  val height: Int,
  val luma: ByteArray
) {
  init {
    if (width <= 0 || height <= 0 || luma.size.toLong() != height * RECORDING_COLUMNS.toLong())
      throw ImportFailure()
  }

  private val up = LongArray(height)
  private val down = LongArray(height)
  private val rows: IntArray

  init {
    val step = max(2, height / 112)
    val peaks = IntArray((height + step - 1) / step) { -1 }
    val weights = IntArray(peaks.size)
    for (y in 0 until height - 2) {
      var positive = 0L
      var negative = 0L
      for (x in 0 until RECORDING_COLUMNS) {
        val i = y * RECORDING_COLUMNS + x
        val d = value(i + RECORDING_COLUMNS * 2) - value(i)
        // Strong gradients survive quantization. Weak gradients on otherwise
        // flat rows tend to be block boundaries or ringing around letters.
        if (d > 38) positive = positive or (1L shl x)
        if (d < -38) negative = negative or (1L shl x)
      }
      // A separator or border repeats on every list item, sometimes with
      // stronger contrast than all of the actual text in the row.
      if (max(positive.countOneBits(), negative.countOneBits()) >= RECORDING_COLUMNS * 3 / 4) continue
      up[y] = positive
      down[y] = negative
      val count = (positive or negative).countOneBits()
      // Flat horizontal rules alone do not identify a location.
      val weight = min(count, RECORDING_COLUMNS + 1 - count)
      if (weight > weights[y / step]) {
        peaks[y / step] = y
        weights[y / step] = weight
      }
    }
    rows = peaks.filter { it >= 0 }.toIntArray()
  }

  fun value(i: Int) = luma[i].toInt() and 255

  internal fun stableBody(other: RecordingSample): Boolean {
    val inset = luma.size / 8
    var changed = 0
    for (i in inset until luma.size - inset) {
      if (abs(value(i) - other.value(i)) > 8 && ++changed > luma.size / 2500) return false
    }
    return true
  }

  // A textured but unmatched page at either end may be a jump beyond
  // the available overlap. A flat screen with recorder controls is not.
  val hasContent: Boolean get() = rows.size >= max(5, min(112, height / 2) / 6)

  // Shortlist historical views with a sparse vote on central edges. Ignore
  // the outer rows so common toolbars cannot trigger a full search by themselves.
  private fun plausibleRevisit(next: RecordingSample, limit: Int): Boolean {
    val votes = IntArray(2 * limit + 1)
    val middle = height / 6 until height * 5 / 6
    for (i in rows.indices step max(1, rows.size / 24)) {
      val a = rows[i]
      if (a !in middle) continue
      val p = up[a]
      val n = down[a]
      for (b in next.rows) {
        if (b !in middle || abs(a - b) > limit) continue
        val shared = ((p and next.up[b]) or (n and next.down[b])).countOneBits()
        if (shared < 3) continue
        val total = (p or n or next.up[b] or next.down[b]).countOneBits()
        if (shared * 2 >= total && ++votes[a - b + limit] >= 3) return true
      }
    }
    return false
  }

  internal fun displacementVotes(next: RecordingSample, limit: Int): IntArray {
    val votes = IntArray(limit * 2 + 1)
    // A row needs two shared edges to vote. Index only eligible rows in
    // sparse text and UI content; keep the linear scan for dense imagery.
    val eligible = IntArray(height)
    var count = 0
    for (y in 0 until height - 2) {
      if ((next.up[y] or next.down[y]).countOneBits() >= 2) eligible[count++] = y
    }
    val sparse = count * 3 < height * 2
    var first = 0
    var end = 0
    for (a in rows) {
      val p = up[a]
      val n = down[a]
      val combined = p or n
      if (combined.countOneBits() < 2) continue
      val lo = max(0, a - limit)
      val hi = min(height - 3, a + limit)
      if (sparse) {
        while (first < count && eligible[first] < lo) first++
        while (end < count && eligible[end] <= hi) end++
      } else {
        first = lo
        end = hi + 1
      }
      for (index in first until end) {
        val b = if (sparse) eligible[index] else index
        val u = next.up[b]
        val d = next.down[b]
        val shared = ((p and u) or (n and d)).countOneBits()
        if (shared < 2) continue
        val total = (combined or u or d).countOneBits()
        if (shared * 5 >= total * 3) votes[a - b + limit] += min(12, shared) * shared / total + 1
      }
    }
    return votes
  }

  /** Positive means that content moved up. Null is different from a measured hold. */
  @Throws(ImportFailure::class)
  fun offset(next: RecordingSample, revisit: Boolean = false): Int? =
    match(next, revisit, video = false)

  internal fun videoOffset(next: RecordingSample): Int? = match(next, revisit = false, video = true)

  // The short-overlap check uses the same exact histogram as the ordinary
  // check. Keep it intact until the first check has ruled out a match.
  internal fun screenshotOffset(next: RecordingSample, votes: IntArray): Int? =
    match(next, revisit = false, video = false, histogram = votes)

  private fun match(next: RecordingSample, revisit: Boolean, video: Boolean, histogram: IntArray? = null): Int? {
    if (width != next.width || height != next.height) throw ImportFailure()
    if (!revisit && identical(next)) return 0
    if (rows.size < 5) return null
    val limit = if (revisit) height / 3 else height * 2 / 3
    if (revisit && !plausibleRevisit(next, limit)) return null
    val votes = histogram?.copyOf() ?: displacementVotes(next, limit)
    // Re-score peaks in image space. Raw votes are biased toward zero (fixed
    // chrome) and aliases at the line spacing of text and repeated list items.
    val fits = ArrayList<Fit>()
    val candidates = ArrayList<Int>()
    for (candidate in 0 until 7) {
      var peak = 0
      for (i in votes.indices) if (votes[i] > votes[peak]) peak = i
      if (votes[peak] < 9) break
      val shift = peak - limit
      votes[peak] = 0
      candidates += shift
      verify(next, shift, revisit)?.let { fits += it }
    }
    // Only use contrast when ordinary pixel agreement supplied no fit.
    // A tie in the primary search must remain ambiguous.
    if (!revisit && fits.isEmpty()) {
      val edges = candidates.mapNotNull { contrastFit(next, it) }
      val best = edges.maxByOrNull { it.score }
        ?: return if (video) fastOffset(next) else null
      if (edges.any { abs(it.dy - best.dy) > 2 && it.score >= best.score * .80 }) return null
      return alignEdges(next, best.dy)
    }
    val best = fits.maxByOrNull { it.score } ?: return null
    for (other in fits) {
      if (abs(other.dy - best.dy) <= 1) continue
      if (other.score >= best.score * .88) return null
      if (abs(other.dy - best.dy) > 2 && other.precision >= best.precision - .018 &&
        other.support > best.support * .48 && other.precision > .88) return null
    }
    return if (fits.any { abs(it.dy - best.dy) == 1 }) alignEdges(next, best.dy) else best.dy
  }

  // A fast swipe may leave just a narrow slice between the old footer and
  // the new header. Compare signed strokes inside that slice in both directions.
  // Do not use this fallback to resolve a tie or to relocate a distant revisit.
  internal val maxTravel get() = height * 7 / 8

  private fun fastOffset(next: RecordingSample): Int? {
    val votes = displacementVotes(next, maxTravel)
    val fits = mutableListOf<Fit>()
    for (candidate in 0 until 16) {
      var peak = 0
      for (i in votes.indices) if (votes[i] > votes[peak]) peak = i
      if (votes[peak] < 9) break
      val dy = peak - maxTravel
      votes[peak] = 0
      if (abs(dy) < height / 12) continue
      stripFit(next, dy)?.let { fits += it }
    }
    val best = fits.maxByOrNull { it.score } ?: return null
    if (fits.any { abs(it.dy - best.dy) > 2 && it.score >= best.score * .75 }) return null
    return best.dy
  }

  private fun stripFit(next: RecordingSample, dy: Int): Fit? {
    val band = max(8, height / 96)
    val start = max(0, dy) + band
    val end = min(height, height + dy) - band - 2
    var columns = 0L
    var support = 0
    var rows = 0
    var matched = 0
    var quality = 0.0
    for (top in start until end step band) {
      var left = 0L
      var right = 0L
      var dot = 0L
      var mask = 0L
      var hits = 0
      var lines = 0
      for (y in top until min(top + band, end)) {
        val z = y - dy
        var bits = up[y] or down[y] or next.up[z] or next.down[z]
        var count = 0
        while (bits != 0L) {
          val x = bits.countTrailingZeroBits()
          bits = bits and (bits - 1)
          val i = y * RECORDING_COLUMNS + x
          val j = z * RECORDING_COLUMNS + x
          val a = (value(i + 2 * RECORDING_COLUMNS) - value(i)).coerceIn(-72, 72)
          val b = (next.value(j + 2 * RECORDING_COLUMNS) - next.value(j)).coerceIn(-72, 72)
          left += a * a
          right += b * b
          dot += a * b
          if (a * b >= 800 && abs(value(i) - next.value(j)) <= 32 &&
              abs(value(i) - next.value(i)) + abs(value(j) - next.value(j)) >= 24) {
            mask = mask or (1L shl x)
            count++
          }
        }
        if (count >= 2) lines++
        hits += min(count, 12)
      }
      if (lines < 2 || hits < 8 || dot <= 0) continue
      val correlation = dot / kotlin.math.sqrt(left.toDouble() * right)
      if (correlation < .78) continue
      quality += hits * correlation
      columns = columns or mask
      support += hits
      rows += lines
      matched++
    }
    if (matched < 2 || rows < max(10, height / 120) || support < max(56, height / 22) ||
        columns.countOneBits() < 14 || columns.countLeadingZeroBits() + columns.countTrailingZeroBits() > 36) return null
    val precision = quality / support
    if (precision < .85) return null
    // A single matching card in otherwise unrelated pages is insufficient.
    // Check the surrounding pixels as well, away from fixed screen edges.
    val inset = min(height / 8, (height - abs(dy)) / 3)
    val from = max(0, dy) + inset
    val bottom = min(height, height + dy) - inset
    var agreement = 0
    for (y in from until bottom) {
      val i = y * RECORDING_COLUMNS
      val j = (y - dy) * RECORDING_COLUMNS
      for (x in 0 until RECORDING_COLUMNS) {
        if (abs(value(i + x) - next.value(j + x)) <= 28) agreement++
      }
    }
    if (agreement * 2 < (bottom - from) * RECORDING_COLUMNS) return null
    return Fit(dy, support, precision)
  }

  // A stroke can span two sample rows. Resolve neighboring peaks with the
  // coincidence of their signed edges, independent of the background color.
  private fun alignEdges(next: RecordingSample, dy: Int): Int {
    fun count(d: Int): Int {
      var score = 0
      val inset = max(2, height / 8)
      for (y in inset + max(0, d) until height - inset + min(0, d)) {
        score += ((up[y] and next.up[y - d]) or (down[y] and next.down[y - d])).countOneBits()
      }
      return score
    }
    val base = count(dy)
    val above = count(dy - 1)
    val below = count(dy + 1)
    return when {
      above > base && above > below -> dy - 1
      below > base && below > above -> dy + 1
      else -> dy
    }
  }

  // A resized recording can move by a fraction of a coded row. Estimate
  // that residual on mutually visible vertical gradients. This affects
  // registration only, never the source pixels or scale.
  internal fun refinedOffset(next: RecordingSample, dy: Int): Double {
    val stride = RECORDING_COLUMNS
    var cross = 0L
    var energy = 0L
    for (row in max(0, dy) until min(height, height + dy) - 2) {
      val other = row - dy
      var bits = (up[row] and next.up[other]) or (down[row] and next.down[other])
      while (bits != 0L) {
        val i = (row + 1) * stride + bits.countTrailingZeroBits()
        val j = i - dy * stride
        val slope = value(i + stride) - value(i - stride) +
          next.value(j + stride) - next.value(j - stride)
        val error = next.value(j) - value(i)
        if (abs(error) * 4 <= abs(slope)) {
          cross += error * slope
          energy += slope * slope
        }
        bits = bits and (bits - 1)
      }
    }
    if (energy == 0L) return dy.toDouble()
    val fraction = (4.0 * cross / energy).coerceIn(-.6, .6)
    return dy + if (abs(fraction) < .06) 0.0 else fraction
  }

  // Registration over translucent or independently scrolling backgrounds.
  // Compare signed vertical contrast rather than the absolute color of text.
  // Require displaced strokes across several rows AND columns, away from chrome.
  private fun contrastFit(next: RecordingSample, dy: Int): Fit? {
    if (dy == 0) return null
    val edge = max(4, height / 7)
    val start = max(edge, edge + dy)
    val end = min(height - edge, height - edge + dy) - 4
    if (end - start < height / 3) return null
    var hits = 0
    var columns = 0L
    var bands = 0
    var oldEnergy = 0.0
    var newEnergy = 0.0
    var product = 0.0
    for (y in start until end) {
      val z = y - dy
      var bits = up[y] or down[y] or next.up[z] or next.down[z]
      while (bits != 0L) {
        val x = bits.countTrailingZeroBits()
        val i = y * RECORDING_COLUMNS + x
        val j = z * RECORDING_COLUMNS + x
        val a = (value(i + 3 * RECORDING_COLUMNS) - value(i - RECORDING_COLUMNS)).coerceIn(-72, 72)
        val b = (next.value(j + 3 * RECORDING_COLUMNS) - next.value(j - RECORDING_COLUMNS)).coerceIn(-72, 72)
        product += a * b
        oldEnergy += a * a
        newEnergy += b * b
        if (a * b >= 1024 && abs(value(i) - next.value(i)) + abs(value(j) - next.value(j)) >= 24) {
          hits++
          columns = columns or (1L shl x)
          bands = bands or (1 shl ((y - start) * 8 / (end - start)))
        }
        bits = bits and (bits - 1)
      }
    }
    if (hits < max(40, (end - start) / 5) || columns.countOneBits() < RECORDING_COLUMNS / 4 ||
        bands.countOneBits() < 6 || oldEnergy == 0.0 || newEnergy == 0.0) return null
    val correlation = product / kotlin.math.sqrt(oldEnergy * newEnergy)
    if (correlation < .76) return null
    return Fit(dy, hits, correlation)
  }

  // Android can stretch the list around its lower edge instead of translating
  // it. Look for the same signed strokes in independently aligned horizontal
  // bands. Their displacement must taper toward the bottom of the screen.
  internal fun stretchedAbove(held: RecordingSample, distance: Int, check: () -> Unit): Boolean {
    if (width != held.width || height != held.height || distance !in 2..height / 10) return false
    val limit = min(height / 9, max(12, distance * 3))
    val scores = IntArray(limit + 1)
    val shifts = IntArray(8) { -1 }
    for (band in shifts.indices) {
      check()
      val start = height * (band + 2) / 12
      val end = height * (band + 3) / 12
      scores.fill(0)
      var edges = 0
      for (row in start until end) {
        val positive = up[row]
        val negative = down[row]
        if (positive == 0L && negative == 0L) continue
        edges += (positive or negative).countOneBits()
        for (dy in scores.indices) {
          scores[dy] += ((positive and held.up[row + dy]) or (negative and held.down[row + dy])).countOneBits()
        }
      }
      val best = scores.indices.maxByOrNull { scores[it] } ?: continue
      if (scores[best] < max(12, edges / 3)) continue
      if (scores.indices.any { abs(it - best) > 3 && scores[it] * 4 >= scores[best] * 3 }) continue
      shifts[band] = best
    }

    val valid = shifts.indices.filter { shifts[it] >= 0 }
    if (valid.size < 5 || valid.last() - valid.first() < 5) return false
    val first = shifts[valid.first()]
    val last = shifts[valid.last()]
    val drop = first - last
    if (drop < max(4, first / 3) || distance !in last - 2..first + 2) return false
    // An ordinary scroll has constant displacement. A single moving control
    // or a transition between unrelated panels cannot establish this slope.
    val span = valid.last() - valid.first()
    return valid.all { band ->
      val expected = first - drop * (band - valid.first()).toDouble() / span
      abs(shifts[band] - expected) <= max(2, drop / 5)
    }
  }

  private fun identical(next: RecordingSample): Boolean {
    var changed = 0
    var detail = 0
    for (i in luma.indices step 5) {
      if (abs(value(i) - next.value(i)) > 14 && ++changed > luma.size / 1500) return false
      if (i >= RECORDING_COLUMNS && abs(value(i) - value(i - RECORDING_COLUMNS)) > 14) detail++
    }
    return detail > height / 6
  }

  private data class Fit(val dy: Int, val support: Int, val precision: Double) {
    val score = support * precision * precision
  }

  private fun verify(next: RecordingSample, dy: Int, revisit: Boolean): Fit? {
    val first = max(0, dy)
    val last = min(height, height + dy) - 2
    val band = max(4, height / 48)
    var support = 0
    var tested = 0
    var hits = 0
    var goodBands = 0
    var interior = 0
    var start = last
    var end = first
    var columns = 0L
    var potential = 0
    for (top in first until last step band) {
      var agree = 0
      var texture = 0
      var mismatch = 0
      var mask = 0L
      val bottom = min(last, top + band)
      for (y in top until bottom) {
        val other = y - dy
        var bits = up[y] or down[y] or next.up[other] or next.down[other]
        val common = (up[y] and next.up[other]) or (down[y] and next.down[other])
        texture += bits.countOneBits()
        while (bits != 0L) {
          val x = bits.countTrailingZeroBits()
          val i = y * RECORDING_COLUMNS + x
          val j = other * RECORDING_COLUMNS + x
          val d = abs(value(i) - next.value(j))
          val e = abs(value(i + 2 * RECORDING_COLUMNS) - next.value(j + 2 * RECORDING_COLUMNS))
          if (max(d, e) <= 31 && (common and (1L shl x) != 0L || d + e <= 26)) {
            agree++
            mask = mask or (1L shl x)
          } else if (max(d, e) >= 40) mismatch++
          bits = bits and (bits - 1)
        }
      }
      val cap = band * 5
      potential += min(texture, cap)
      if (texture < 4 || agree * 2 < texture || mismatch * 3 > texture) continue
      hits += agree
      tested += texture
      support += min(agree, cap)
      columns = columns or mask
      if (top - first >= (last - first) / 5 && last - bottom >= (last - first) / 5) interior++
      goodBands++
      start = min(start, top)
      end = bottom
    }
    if (interior < 2 || goodBands < 4 || end - start < height / 5 || columns.countOneBits() < 7 ||
      support < max(32, height / 6) || support * 100 < potential * 33) return null
    // A remote match must explain a broad part of the moving body. A
    // repeated tile or an isolated region of shared chrome is insufficient.
    if (revisit && (interior < 5 || end - start < height / 3 ||
        support * 2 < potential || hits * 10 < tested * 6)) return null
    return Fit(dy, support, hits.toDouble() / tested)
  }
}
