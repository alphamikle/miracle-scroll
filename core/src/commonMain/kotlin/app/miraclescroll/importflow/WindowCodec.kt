package app.miraclescroll.importflow

/**
 * Temporary, process-local journal for the second sequential decode pass.
 * Only geometry, timestamps and frame fingerprints go to disk. No sample or
 * list of frame references needs to survive the current window.
 */
object WindowCodec {
  // Two 32 MiB trackers, at least 84 bytes per sampled row, and one shared viewport.
  private const val MAX_JOURNAL_ROWS = (64 * 1024 * 1024) / (RECORDING_COLUMNS + 20) + 8192

  internal fun encode(window: RecordingWindow): ByteArray {
    val plan = window.plan
    val words = 8 + plan.pages.sumOf { 6 + 5 * it.patches.size } + 4 * plan.fades.size
    val bytes = ByteArray(words * 4)
    var cursor = 0
    fun put(value: Int) {
      for (shift in 0..24 step 8) bytes[cursor++] = (value ushr shift).toByte()
    }
    fun long(value: Long) {
      put(value.toInt())
      put((value ushr 32).toInt())
    }
    long(window.origin)
    put(window.start)
    put(window.end)
    put(plan.width)
    put(plan.height)
    put(plan.pages.size)
    for (page in plan.pages) {
      put(page.sourceIndex)
      long(page.timeUs)
      put(window.hashes.getValue(page.timeUs))
      put(page.position)
      put(page.patches.size)
      for (patch in page.patches) {
        put(patch.x)
        put(patch.sourceY)
        put(patch.destinationY)
        put(patch.width)
        put(patch.height)
      }
    }
    put(plan.fades.size)
    for (fade in plan.fades) {
      put(fade.beforeSourceIndex)
      put(fade.afterSourceIndex)
      put(fade.startY)
      put(fade.endY)
    }
    return bytes
  }

  @Throws(ImportFailure::class)
  fun decode(bytes: ByteArray): RecordingWindow {
    var cursor = 0
    fun read(): Int {
      if (cursor > bytes.size - 4) throw ImportFailure()
      var value = 0
      for (shift in 0..24 step 8) value = value or ((bytes[cursor++].toInt() and 255) shl shift)
      return value
    }
    fun long() = (read().toLong() and 0xffffffffL) or (read().toLong() shl 32)
    fun count(words: Int): Int = read().also {
      if (it !in 0..(bytes.size - cursor) / (4 * words)) throw ImportFailure()
    }
    val origin = long()
    val start = read()
    val end = read()
    val width = read()
    val height = read()
    // A detached run may bridge a gap in reverse. Its extent can exceed a
    // normal window. Replay writes only strips and never allocates width × height.
    if (width !in 96..8192 || height !in 96..MAX_JOURNAL_ROWS ||
      start < 0 || end <= start || end > height) throw ImportFailure()
    val hashes = mutableMapOf<Long, Int>()
    val pages = List(count(6)) {
      val index = read()
      val time = long()
      if (hashes.put(time, read()) != null) throw ImportFailure()
      val position = read()
      val patches = List(count(5)) {
        val x = read()
        val source = read()
        val y = read()
        val w = read()
        val h = read()
        if (x < 0 || source < 0 || y < 0 || w !in 1..width || h !in 1..height ||
          x > width - w || y > height - h || position !in 0..y || source != y - position) throw ImportFailure()
        ImportPatch(x, source, y, w, h)
      }
      ImportPage(index, time, position, patches)
    }
    val fades = List(count(4)) {
      val before = read()
      val after = read()
      val first = read()
      val last = read()
      if (first < 0 || last > height || first >= last) throw ImportFailure()
      ImportFade(before, after, first, last)
    }
    if (cursor != bytes.size || pages.isEmpty()) throw ImportFailure()
    return RecordingWindow(ImportPlan(width, height, pages, fades), origin, start, end, hashes)
  }
}
