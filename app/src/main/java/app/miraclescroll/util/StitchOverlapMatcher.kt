package app.miraclescroll.util

import android.graphics.Bitmap

internal data class StitchBody(val top: Int, val bottom: Int) {
  val height: Int get() = bottom - top
}

/** Exact row signatures across the full match width and across smaller horizontal bands. */
internal class StitchRows private constructor(
  val left: Int,
  val right: Int,
  val whole: LongArray,
  val bands: Array<LongArray>
) {
  companion object {
    private const val HASH_SEED = -3750763034362895579L
    private const val HASH_FACTOR = 1099511628211L
    private const val ROWS_PER_READ = 16

    fun read(
      bitmap: Bitmap,
      left: Int,
      right: Int,
      bandCount: Int,
      checkActive: () -> Unit
    ): StitchRows {
      val width = right - left
      val height = bitmap.height
      val whole = LongArray(height)
      val bands = Array(bandCount) { LongArray(height) }
      val ends = IntArray(bandCount) { width * (it + 1) / bandCount }
      val rowsPerRead = minOf(height, ROWS_PER_READ)
      val pixels = IntArray(width * rowsPerRead)
      for (top in 0 until height step rowsPerRead) {
        checkActive()
        val rows = minOf(rowsPerRead, height - top)
        bitmap.getPixels(pixels, 0, width, left, top, width, rows)
        for (row in 0 until rows) {
          val start = row * width
          var index = start
          var hash = HASH_SEED
          for (band in bands.indices) {
            var bandHash = HASH_SEED
            while (index < start + ends[band]) {
              bandHash = (bandHash xor pixels[index].toLong()) * HASH_FACTOR
              index++
            }
            bands[band][top + row] = bandHash
            hash = (hash xor bandHash) * HASH_FACTOR
          }
          whole[top + row] = hash
        }
      }
      return StitchRows(left, right, whole, bands)
    }
  }
}

internal class StitchOverlapMatcher(
  private val previous: StitchRows,
  private val current: StitchRows,
  private val previousBody: StitchBody,
  private val currentBody: StitchBody,
  private val panels: StitchFixedPanels,
  private val checkActive: () -> Unit
) {
  private val minimumOverlap = (minOf(previousBody.height, currentBody.height) / 4).coerceIn(3, 24)
  private val sharedTop = maxOf(previousBody.top, currentBody.top)
  private val sharedBottom = minOf(previousBody.bottom, currentBody.bottom)

  /** Null means that the content did not establish a unique displacement. */
  fun findShift(expectedShift: Int, whenUnmatched: () -> Int? = { null }): Int? {
    val unchanged = stationary()
    val requirePairedChanges = unchanged == Stationary.LOCAL_CHANGE
    val full = search(expectedShift, allowStationary = unchanged == Stationary.EXACT) { shift ->
      measure(previous.whole, current.whole, shift, requirePairedChanges)
    }
    if (full.best != null) {
      return confirmedShift(full.unique, requirePairedChanges)
    }
    if (unchanged == Stationary.EXACT) return 0

    // Independently matching bands can recover the shift when part of the viewport animates.
    if (previous.bands.size >= 2) {
      val bands = search(expectedShift, allowStationary = false) { shift ->
        measureBands(shift, requirePairedChanges)
      }
      if (bands.best != null) return confirmedShift(bands.unique, requirePairedChanges)
    }
    // A tied positive match or a stationary contradiction returns above. Only an
    // absence of exact motion evidence may trigger a search in the repainted pixels.
    return if (unchanged != null) 0 else whenUnmatched()
  }

  private fun confirmedShift(match: Match?, requirePairedChanges: Boolean): Int? {
    if (match == null || match.moved < MIN_TRANSITIONS) return null
    // A moving detail in one strip cannot establish page movement when a
    // textured, stationary part of the viewport contradicts the proposed shift.
    if (requirePairedChanges && previous.bands.indices.any { band ->
        val old = previous.bands[band]
        val next = current.bands[band]
        isInformativeAndStationary(old, next) && measure(old, next, match.shift) == null
      }) return null
    return match.shift
  }

  private fun isInformativeAndStationary(old: LongArray, next: LongArray): Boolean {
    var transitions = 0
    for (row in sharedTop until sharedBottom) {
      if (old[row] != next[row]) return false
      if (row > sharedTop && old[row] != old[row - 1]) transitions++
    }
    return transitions >= MIN_TRANSITIONS
  }

  /** Recheck an exact moving block when informative, unexplained content contradicts both ends. */
  fun bracketedExact(shift: Int, oldBody: StitchBody, newBody: StitchBody): StitchRasterOverlap.Match? {
    val top = maxOf(oldBody.top, newBody.top + shift)
    val bottom = minOf(oldBody.bottom, newBody.bottom + shift)
    val old = previous.whole
    val next = current.whole
    fun fixedTransition(y: Int) = y > sharedTop && y < sharedBottom && old[y] != old[y - 1] &&
      old[y] == next[y] && old[y - 1] == next[y - 1]
    var first = -1
    var last = -1
    var runFirst = -1
    var before = 0
    var after = 0
    for (y in top + 1 until bottom) {
      if (y % 128 == 0) checkActive()
      val n = y - shift
      val priorEqual = old[y - 1] == next[n - 1]
      if (old[y] != next[n]) {
        runFirst = -1
        // The body bounds already exclude established panels. A uniform paper
        // margin may also look fixed, but cannot explain a conflicting title.
        if (!priorEqual && (old[y] != old[y - 1] || next[n] != next[n - 1]) &&
            !fixedTransition(y) && !fixedTransition(n)) {
          if (first < 0) before++ else after++
        }
      } else if (priorEqual && old[y] != old[y - 1] &&
          (transitionChangedInPlace(old, next, y) || transitionChangedInPlace(old, next, n))) {
        if (runFirst < 0) runFirst = y
        else {
          // A clean leading edge already disproves the two-sided contradiction.
          if (before < 2 * MIN_TRANSITIONS) return null
          if (first < 0) first = runFirst
          last = y
          after = 0
        }
      }
    }
    return if (first >= 0 && after >= 2 * MIN_TRANSITIONS) {
      StitchRasterOverlap.Match(shift, StitchBody(first, last + 1))
    } else null
  }

  private fun search(
    expectedShift: Int,
    allowStationary: Boolean,
    measureShift: (Int) -> Match?
  ): Matches {
    val maxShift = previousBody.bottom - currentBody.top - minimumOverlap
    val matches = Matches()
    if (maxShift < 1) return matches
    val start = expectedShift.coerceIn(1, maxShift)
    // Visit the prediction first, then verify it against the entire feasible range.
    for (index in 0 until maxShift) {
      if (index % 16 == 0) checkActive()
      val shift = (start - 1 + index) % maxShift + 1
      val match = measureShift(shift) ?: continue
      if (match.moved >= MIN_TRANSITIONS || (allowStationary && match.quality == 1.0)) {
        matches.add(match)
        if (matches.hasTwoExact) break
      }
    }
    return matches
  }

  private fun measureBands(shift: Int, requirePairedChanges: Boolean): Match? {
    var agreeingBands = 0
    var transitions = 0
    var moved = 0
    var quality = 0.0
    for (band in previous.bands.indices) {
      val match = measure(previous.bands[band], current.bands[band], shift, requirePairedChanges) ?: continue
      agreeingBands++
      transitions += match.transitions
      moved += match.moved
      quality += match.quality
    }
    val minimumBands = if (previous.bands.size <= 4) 2 else 3
    if (agreeingBands < minimumBands || moved < MIN_TRANSITIONS) return null
    return Match(shift, transitions, moved, quality / agreeingBands)
  }

  private fun measure(
    old: LongArray,
    next: LongArray,
    shift: Int,
    requirePairedChanges: Boolean = false
  ): Match? {
    val top = maxOf(previousBody.top, currentBody.top + shift)
    val bottom = minOf(previousBody.bottom, currentBody.bottom + shift)
    if (bottom - top < minimumOverlap) return null
    val maxConflicts = ((bottom - top) * (1.0 - MIN_AGREEMENT)).toInt() + 1

    var rows = 0
    var changedRows = 0
    var transitions = 0
    var conflicts = 0
    var moved = 0
    var previousEqual = false
    var previousMasked = false
    for (oldY in top until bottom) {
      val newY = oldY - shift
      val equal = old[oldY] == next[newY]
      val masked = !equal && panels.coversConflict(oldY, newY)
      if (!masked) {
        rows++
        if (!equal && ++changedRows > maxConflicts) return null
      }
      if (oldY > top && (old[oldY] != old[oldY - 1] || next[newY] != next[newY - 1])) {
        if (equal && previousEqual) {
          transitions++
          val sourceChanged = transitionChangedInPlace(old, next, oldY)
          // A small feature can move on an otherwise stationary pattern. Confirm
          // both where it left and where it arrived before treating that as motion.
          val displaced = if (requirePairedChanges) {
            sourceChanged && transitionChangedInPlace(old, next, newY)
          } else {
            sourceChanged || transitionChangedInPlace(old, next, newY)
          }
          if (displaced) moved++
        } else if (!masked && !previousMasked) {
          conflicts++
          if (conflicts > maxConflicts) return null
        }
      }
      previousEqual = equal
      previousMasked = masked
    }
    if (rows < minimumOverlap || transitions < MIN_TRANSITIONS) return null
    val rowAgreement = 1.0 - changedRows.toDouble() / rows
    val transitionAgreement = transitions.toDouble() / (transitions + conflicts)
    val quality = minOf(rowAgreement, transitionAgreement)
    return if (quality >= MIN_AGREEMENT) Match(shift, transitions, moved, quality) else null
  }

  private fun changedInPlace(old: LongArray, next: LongArray, row: Int): Boolean =
    row >= sharedTop && row < sharedBottom && old[row] != next[row]

  private fun transitionChangedInPlace(old: LongArray, next: LongArray, row: Int): Boolean =
    changedInPlace(old, next, row - 1) || changedInPlace(old, next, row)

  private enum class Stationary { EXACT, LOCAL_CHANGE }

  private fun stationary(): Stationary? {
    val old = previous.whole
    val next = current.whole
    val top = sharedTop
    val bottom = sharedBottom
    val height = bottom - top
    if (height < minimumOverlap) return null
    var firstChange = bottom
    var lastChange = top - 1
    var matches = 0
    var conflicts = 0
    for (y in top until bottom) {
      if ((y - top) % 64 == 0) checkActive()
      val equal = old[y] == next[y]
      if (!equal) {
        firstChange = minOf(firstChange, y)
        lastChange = y
      }
      if (y > top && (old[y] != old[y - 1] || next[y] != next[y - 1])) {
        if (equal && old[y - 1] == next[y - 1]) matches++ else conflicts++
      }
    }
    if (matches < MIN_TRANSITIONS) return null
    if (lastChange < top) return Stationary.EXACT
    val edge = height / 5
    val atEdge = lastChange < top + edge || firstChange >= bottom - edge
    val local = lastChange - firstChange + 1 <= height / 16 && matches >= 4 * conflicts
    return if (atEdge || local) Stationary.LOCAL_CHANGE else null
  }

  private data class Match(val shift: Int, val transitions: Int, val moved: Int, val quality: Double)

  private class Matches {
    var best: Match? = null
      private set
    private var competitor: Match? = null

    val hasTwoExact: Boolean
      get() = best?.quality == 1.0 && competitor?.quality == 1.0

    val unique: Match?
      get() {
        val winner = best ?: return null
        val second = competitor ?: return winner
        val indistinguishable = if (winner.quality == 1.0) {
          second.quality == 1.0
        } else {
          winner.quality - second.quality < AMBIGUITY_MARGIN
        }
        return winner.takeUnless { indistinguishable }
      }

    fun add(match: Match) {
      val first = best
      val second = competitor
      if (first == null || better(match, first)) {
        competitor = first
        best = match
      } else if (second == null || better(match, second)) {
        competitor = match
      }
    }

    private fun better(a: Match, b: Match): Boolean =
      a.quality > b.quality || (a.quality == b.quality && a.transitions > b.transitions)
  }

  private companion object {
    const val MIN_TRANSITIONS = 2
    const val MIN_AGREEMENT = 0.80
    const val AMBIGUITY_MARGIN = 0.06
  }
}
