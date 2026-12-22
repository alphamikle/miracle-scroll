package app.miraclescroll.util

/** Detects fixed edge panels painted inside the candidate scroll viewports. */
internal class StitchFixedPanels(
  private val old: LongArray,
  private val next: LongArray,
  private val previousViewport: StitchBody,
  private val currentViewport: StitchBody,
  footerSearchPercent: Int,
  private val checkActive: () -> Unit
) {
  private val previousFooterRows = previousViewport.height * footerSearchPercent / 100
  private val currentFooterRows = currentViewport.height * footerSearchPercent / 100
  private val stationaryTop = currentViewport.top + commonEdgeRows(
    previousViewport.top, currentViewport.top, minOf(previousViewport.height, currentViewport.height) / 5
  )
  // Count changed rows from the aligned bottom edges, including isolated changes at the edge.
  private val alignedFooterChanges = IntArray(minOf(previousFooterRows, currentFooterRows) + 1).also { changes ->
    for (length in 1..changes.lastIndex) {
      if (length % 64 == 0) checkActive()
      val equal = old[previousViewport.bottom - length] == next[currentViewport.bottom - length]
      changes[length] = changes[length - 1] + if (equal) 0 else 1
    }
  }
  private val stationaryBottom = previousViewport.bottom -
    ((alignedFooterChanges.lastIndex downTo 2).firstOrNull(::agreesAtBottom) ?: 0)

  fun coversConflict(oldY: Int, newY: Int): Boolean = oldY >= stationaryBottom || newY < stationaryTop

  fun headerBottom(shift: Int, previousBody: StitchBody): Int {
    val first = maxOf(currentViewport.top + 2, previousBody.top - shift + 1)
    val last = minOf(stationaryTop, previousBody.bottom - shift - 2, currentViewport.bottom - 2)
    for (row in last downTo first) {
      if (row % 64 == 0) checkActive()
      if (next[row - 1] != old[row - 1 + shift] && next[row] == old[row + shift] &&
          next[row + 1] == old[row + 1 + shift]) {
        return row
      }
    }
    return currentViewport.top
  }

  /** Null means that the location of a likely fixed panel could not be resolved. */
  fun footerStarts(shift: Int, previousBody: StitchBody): Pair<Int, Int>? {
    val hasPreviousFooter = previousBody.bottom < previousViewport.bottom
    // A known fixed footer can blend into blank paper at the end of a
    // document. Keep its geometry only when its entire suffix is unchanged
    // and the displaced body immediately above it is independently proven.
    if (hasPreviousFooter && shift > 0 && currentViewport == previousViewport) {
      val end = previousBody.bottom
      val length = previousViewport.bottom - end
      val start = maxOf(previousBody.top, currentViewport.top + shift, end - 256)
      if (length in 2..alignedFooterChanges.lastIndex && alignedFooterChanges[length] == 0 &&
          end - start >= 32 && (old[end] == old[end - 1] || next[end] == next[end - 1])) {
        var detail = 0
        for (y in start until end) {
          if (old[y] != next[y - shift]) {
            detail = 0
            break
          }
          if (y > start && old[y] != old[y - 1]) detail++
        }
        if (detail >= 8) return end to end
      }
    }
    if (shift > 0) {
      // A panel can move upward when new rows appear below it. The disrupted
      // overlap and a unique matching panel still establish its old boundary.
      val start = maxOf(
        previousViewport.bottom - previousFooterRows, previousBody.top + 1, currentViewport.top + shift + 1
      )
      val end = minOf(previousViewport.bottom, currentViewport.bottom + shift) - 1
      var match: Pair<Int, Int>? = null
      for (row in start until end) {
        if (row % 64 == 0) checkActive()
        val shifted = row - shift
        if (old[row - 1] != next[shifted - 1] || old[row] == next[shifted] ||
            old[row + 1] == next[shifted + 1]) continue
        val otherStart = matchingFooter(row) ?: return null
        if (otherStart == currentViewport.bottom) continue
        if (match != null) return null
        match = row to otherStart
        // A document divider can match a few rows inside a fixed panel at
        // the scroll offset. Once the entire suffix matches at rest, later
        // breaks within it cannot establish another panel boundary.
        val length = previousViewport.bottom - row
        if (otherStart == currentViewport.bottom - length && alignedFooterChanges[length] == 0) {
          return match
        }
      }
      if (match != null) return match
    }

    if (!hasPreviousFooter) return previousBody.bottom to currentViewport.bottom

    // The retained boundary is usable when the displaced body still reaches it.
    val lastBodyRow = previousBody.bottom - 1
    val shifted = lastBodyRow - shift
    if (shift > 0 && (shifted !in currentViewport.top until currentViewport.bottom ||
        old[lastBodyRow] != next[shifted])) {
      return null
    }
    return previousBody.bottom to (matchingFooter(previousBody.bottom) ?: return null)
  }

  // A visible edge and agreement through the panel support a placement independently
  // of the shifted overlap. A missing edge can leave the placement ambiguous.
  private fun matchingFooter(start: Int): Int? {
    val previousLength = previousViewport.bottom - start
    val aligned = currentViewport.bottom - previousLength
    val alignedAgreement = aligned > currentViewport.top && agreesAtBottom(previousLength)
    val previousEdge = old[start - 1] != old[start]
    if (alignedAgreement && edgeRowsAgree(start, aligned, previousLength)) {
      return aligned.takeIf { previousEdge && next[aligned - 1] != next[aligned] }
    }
    if (!previousEdge) return if (alignedAgreement) null else currentViewport.bottom

    var match: Int? = null
    val earliest = maxOf(currentViewport.top + 1, minOf(aligned, currentViewport.bottom - currentFooterRows))
    for (row in earliest until currentViewport.bottom - 1) {
      if (row % 64 == 0) checkActive()
      val length = minOf(previousLength, currentViewport.bottom - row)
      if (length < minOf(previousLength, 8) ||
          next[row - 1] == next[row] || !edgeRowsAgree(start, row, length)) continue
      val changes = (0 until length).count { old[start + it] != next[row + it] }
      if (changes > length / 4) continue
      if (match != null) return null
      match = row
    }
    return match ?: if (alignedAgreement) null else currentViewport.bottom
  }

  private fun agreesAtBottom(length: Int): Boolean =
    length in 2..alignedFooterChanges.lastIndex && alignedFooterChanges[length] <= length / 4

  private fun edgeRowsAgree(start: Int, row: Int, length: Int): Boolean =
    (0 until minOf(4, length)).all { old[start + it] == next[row + it] }

  private fun commonEdgeRows(oldEdge: Int, newEdge: Int, limit: Int): Int {
    for (offset in 0 until limit) {
      if (offset % 64 == 0) checkActive()
      if (old[oldEdge + offset] != next[newEdge + offset]) return offset
    }
    return limit
  }
}
