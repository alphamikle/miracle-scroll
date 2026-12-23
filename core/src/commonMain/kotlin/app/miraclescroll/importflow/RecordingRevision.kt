package app.miraclescroll.importflow

import kotlin.math.abs

/** Two views of the same stop, on opposite sides of a possible feed update. */
internal class RecordingRevision(val before: RecordingView, val loaded: RecordingSample) {
  var bridge: RecordingView? = null

  // The unchanged upper document and the newly drawn pixels must both travel
  // with the next swipe. A fixed sheet or a disappearing overlay cannot do this.
  fun continues(next: RecordingSample, expected: Int): Boolean {
    val h = loaded.height
    val shift = loaded.videoOffset(next) ?: return false
    // A resized recording can round two references to neighboring rows.
    if (abs(shift - expected) > 1) return false
    return follows(next, shift, h / 8 + shift, h / 2, changed = false) &&
      follows(next, shift, h * 5 / 8, h * 9 / 10, changed = true)
  }

  fun replacesContinuation(current: RecordingView, previous: RecordingView): Boolean {
    val h = loaded.height
    val start = before.position + h
    val end = current.position + h - h / 8
    // Sparse samples may leave only an earlier witness that ends inside
    // this strip. Both neighboring rows must also belong to that view.
    if (start <= previous.position || end >= previous.position + h) return false
    // Verify through the bottom of the newly exposed strip. An inline
    // image can extend past the old viewport, then reveal unchanged text.
    // Allow a one-row rounding difference at each band independently.
    val differences = IntArray(3)
    for (band in 0 until 4) {
      differences.fill(0)
      val first = start + (end - start) * band / 4
      val last = start + (end - start) * (band + 1) / 4
      for (y in first until last) {
        val i = (y - current.position) * RECORDING_COLUMNS
        val j = (y - previous.position) * RECORDING_COLUMNS
        for (x in 0 until RECORDING_COLUMNS) {
          val value = current.sample.value(i + x)
          for (offset in -1..1) {
            val old = previous.sample.value(j + offset * RECORDING_COLUMNS + x)
            if (abs(value - old) > 24) differences[offset + 1]++
          }
        }
      }
      if (differences.min() * 5 < (last - first) * RECORDING_COLUMNS) return false
    }
    return true
  }

  private fun follows(next: RecordingSample, shift: Int, start: Int, end: Int, changed: Boolean): Boolean {
    var moving = 0
    var matched = 0
    var columns = 0L
    for (i in start * RECORDING_COLUMNS until end * RECORDING_COLUMNS) {
      val value = loaded.value(i)
      if (changed && abs(before.sample.value(i) - value) <= 24) continue
      if (abs(next.value(i) - value) <= 24) continue
      moving++
      if (abs(next.value(i - shift * RECORDING_COLUMNS) - value) <= 20) {
        matched++
        columns = columns or (1L shl (i % RECORDING_COLUMNS))
      }
    }
    return matched >= maxOf(16, (end - start) / 3) && columns.countOneBits() >= 12 &&
      matched * 4 >= moving * 3
  }
}

// Ignore fixed chrome. Require broad replacement in two separate lower bands,
// with a detailed, stationary upper body extending through the splice row.
internal fun RecordingSample.replacesSuffixOf(old: RecordingSample): Boolean {
  fun changed(start: Int, end: Int): Boolean {
    val first = start * RECORDING_COLUMNS
    val last = end * RECORDING_COLUMNS
    var count = 0
    for (i in first until last) if (abs(value(i) - old.value(i)) > 24) count++
    return count * 5 >= last - first
  }
  if (!changed(height * 5 / 8, height * 3 / 4) || !changed(height * 3 / 4, height * 9 / 10)) return false
  var different = 0
  var detailed = 0
  for (i in height / 8 * RECORDING_COLUMNS until height * 9 / 16 * RECORDING_COLUMNS) {
    if (abs(value(i) - old.value(i)) > 20 && ++different > luma.size / 500) return false
    if (abs(value(i) - value(i - 2 * RECORDING_COLUMNS)) > 38) detailed++
  }
  return detailed >= height / 12 && old.videoOffset(this) == 0
}
