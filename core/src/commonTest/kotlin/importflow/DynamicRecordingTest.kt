package app.miraclescroll.importflow

import kotlin.random.Random
import kotlin.test.*

class DynamicRecordingTest {
  private val width = 480
  private val height = 960
  private val header = 56
  private val navigation = 32
  private val columns = RECORDING_COLUMNS
  private val stride = height / 4

  // The feed is already known in its final form. Before each load a button
  // and a detailed temporary footer replace all content from cut onwards.
  private data class Frame(
    val top: Int, val cut: Int = Int.MAX_VALUE, val loading: Boolean = false,
    val refreshedImage: IntRange = IntRange.EMPTY
  )

  private fun sample(index: Int, frame: Frame): RecordingSample {
    val pixels = ByteArray(columns * height)
    for (y in 0 until height) {
      val row = frame.top + y
      val start = y * columns
      when {
        y < header -> pixels.fill(17, start, start + columns)
        y >= height - navigation -> pixels.fill(88, start, start + columns)
        row in frame.refreshedImage -> Random(-row).nextBytes(pixels, start, start + columns)
        row < frame.cut -> Random(row).nextBytes(pixels, start, start + columns)
        else -> {
          Random(-row).nextBytes(pixels, start, start + columns)
          if (row - frame.cut < 64) {
            pixels.fill(if (frame.loading) 52 else 116, start + 12, start + 52)
          }
        }
      }
    }
    return RecordingSample(index * 40_000L, width, height, pixels)
  }

  @Test fun loadingMoreReplacesTheFooterWithoutLosingTheLastOriginalRow() {
    verifyLoads(listOf(10 * stride))
  }

  @Test fun threeLoadsReplaceEvenAFooterAlreadyWrittenToTheJournal() {
    verifyLoads(listOf(20 * stride, 40 * stride, 60 * stride))
  }

  @Test fun sparseEarlierViewMustCoverTheContinuationAndBothNeighborRows() {
    val old = RecordingView(sample(0, Frame(0, cut = 600)), 0)
    val revision = RecordingRevision(old, sample(1, Frame(0)))
    val bridge = sample(2, Frame(160))
    assertTrue(revision.continues(bridge, 160))
    val current = RecordingView(sample(3, Frame(480)), 480)
    fun witness(top: Int) = RecordingView(sample(0, Frame(top, cut = 600)), top)

    // Rows 960..1319 need one extra row on both sides to tolerate rounding.
    // A witness starting at 360 ends at 1319, one row too early.
    assertFalse(revision.replacesContinuation(current, witness(320)))
    assertFalse(revision.replacesContinuation(current, witness(360)))
    assertTrue(revision.replacesContinuation(current, witness(361)))
  }

  @Test fun incompleteReloadCannotLeaveAnOldJournaledFooterBelowTheNewTail() {
    val hold = 20 * stride
    val frames = loadedFrames(listOf(hold), finalTop = hold + 2 * stride)
    val stream = RecordingStream()
    var committedEnd = 0L
    for ((i, frame) in frames.withIndex()) {
      val window = stream.observe(sample(i, frame)) { false } ?: continue
      committedEnd = maxOf(committedEnd, window.origin + window.end)
    }
    assertTrue(committedEnd > frames.last().top + height, "fixture must leave a stale suffix")
    assertFailsWith<ImportFailure> { stream.finish { false } }
  }

  private fun verifyLoads(holds: List<Int>) {
    verify(loadedFrames(holds, holds.last() + 10 * stride), requireFlushBeforeLoad = holds.size > 1)
  }

  private fun loadedFrames(holds: List<Int>, finalTop: Int): List<Frame> {
    val frames = mutableListOf<Frame>()
    var next = 0
    for (hold in holds) {
      val peak = hold + 5 * stride
      val cut = hold + height * 5 / 8
      for (top in next..peak step stride) frames += Frame(top, cut)
      for (top in peak - stride downTo hold step stride) frames += Frame(top, cut)
      repeat(5) { frames += Frame(hold, cut) }
      repeat(4) { frames += Frame(hold, cut, loading = true) }
      repeat(6) { frames += Frame(hold) }
      next = hold + stride
    }
    for (top in next..finalTop step stride) frames += Frame(top)
    return frames
  }

  @Test fun inlineImageRefreshOnReturnKeepsTheUnflushedBottom() {
    verifyInlineRefresh(hold = 2400, peak = 3600, journaled = false)
  }

  @Test fun inlineImageRefreshOnReturnKeepsTheJournaledBottom() {
    verifyInlineRefresh(hold = 4800, peak = 6000, journaled = true)
  }

  @Test fun inlineImageExtendingBelowTheViewportKeepsTheUnflushedBottom() {
    verifyInlineRefresh(hold = 2400, peak = 3600, journaled = false, lastRow = 1007)
  }

  @Test fun inlineImageExtendingBelowTheViewportKeepsTheJournaledBottom() {
    verifyInlineRefresh(hold = 4800, peak = 6000, journaled = true, lastRow = 1007)
  }

  @Test fun intermediateSwipeFrameAfterInlineRefreshKeepsTheUnflushedBottom() {
    verifyInlineRefresh(hold = 2400, peak = 3600, journaled = false, lastRow = 1007, intermediate = true)
  }

  @Test fun intermediateSwipeFrameAfterInlineRefreshKeepsTheJournaledBottom() {
    verifyInlineRefresh(hold = 4800, peak = 6000, journaled = true, lastRow = 1007, intermediate = true)
  }

  private fun verifyInlineRefresh(
    hold: Int, peak: Int, journaled: Boolean, lastRow: Int = 863, intermediate: Boolean = false
  ) {
    // A lazy image moves with the page but the rows below it do not change.
    // Ending one step later cannot invalidate the earlier, deeper visit.
    // The taller variant changes 48 rows below the old viewport as well.
    val image = (hold + 600)..(hold + lastRow)
    val frames = buildList {
      for (top in 0..peak step stride) add(Frame(top))
      for (top in peak - stride downTo hold step stride) add(Frame(top))
      repeat(5) { add(Frame(hold)) }
      repeat(6) { add(Frame(hold, refreshedImage = image)) }
      // Sampling the same swipe 80 rows earlier must not change the outcome.
      if (intermediate) add(Frame(hold + 160, refreshedImage = image))
      add(Frame(hold + stride, refreshedImage = image))
    }
    verify(frames, journaledBeforeRefresh = journaled)
  }

  @Test fun reverseWithATemporaryOverlayKeepsTheEarlierRealBottom() {
    val hold = 20 * stride
    val peak = hold + 5 * stride
    val frames = buildList {
      for (top in 0..peak step stride) add(Frame(top))
      for (top in peak - stride downTo hold step stride) add(Frame(top))
      repeat(5) { add(Frame(hold)) }
      repeat(5) { add(Frame(hold, hold + height * 5 / 8)) }
      repeat(6) { add(Frame(hold)) }
      for (top in hold + stride..peak - 2 * stride step stride) add(Frame(top))
    }
    verify(frames)
  }

  private fun verify(
    frames: List<Frame>, requireFlushBeforeLoad: Boolean = false, journaledBeforeRefresh: Boolean? = null
  ) {
    val stream = RecordingStream()
    val journal = mutableListOf<ByteArray>()
    var crossed = false
    val refresh = frames.indexOfFirst { !it.refreshedImage.isEmpty() }
    for ((i, frame) in frames.withIndex()) {
      if (i == refresh) assertEquals(journaledBeforeRefresh, journal.isNotEmpty())
      val window = stream.observe(sample(i, frame)) { false } ?: continue
      journal += window.encode()
      if (frame.cut != Int.MAX_VALUE && window.origin + window.end > frame.cut) crossed = true
    }
    if (requireFlushBeforeLoad) assertTrue(crossed, "the fixture must flush an obsolete tail")
    stream.finish { false }?.let { journal += it.encode() }
    val rows = frames.maxOf { it.top } + height
    assertEquals(rows, stream.height)
    assertEquals(width, stream.width)

    // Replay the encoded windows with one forward-only decoder. Later writes
    // may repair older rows. Every horizontal span of the final row must come
    // from the right document coordinate, including both sides of a blend.
    val valid = BooleanArray(rows)
    var cursor = 0
    for (record in journal) {
      val window = WindowCodec.decode(record)
      val base = (window.origin - stream.top).toInt()
      val plan = window.plan
      val covered = IntArray(plan.height)
      val clean = BooleanArray(plan.height) { true }
      val sources = mutableMapOf<Int, Frame>()
      for (page in plan.pages.sortedBy { it.timeUs }) {
        while (cursor < frames.size && cursor * 40_000L < page.timeUs) cursor++
        assertTrue(cursor < frames.size, "missing frame at ${page.timeUs}")
        assertTrue(window.matches(sample(cursor, frames[cursor])), "cannot replay at ${page.timeUs}")
        sources[page.sourceIndex] = frames[cursor]
      }
      fun checkSource(page: ImportPage, y: Int, sourceY: Int) {
        val source = sources.getValue(page.sourceIndex)
        val row = base + y
        if (sourceY !in 0 until height || source.top + sourceY != row ||
          (sourceY < header) != (row < header) ||
          (sourceY >= height - navigation) != (row >= rows - navigation) ||
          (sourceY < height - navigation && row >= source.cut)) clean[y] = false
      }
      val patches = plan.pages.flatMap { page -> page.patches.map { page to it } }
      for ((page, patch) in patches.sortedBy { it.second.x }) {
        for (dy in 0 until patch.height) {
          val y = patch.destinationY + dy
          if (y !in window.start until window.end) continue
          if (patch.x != covered[y]) fail("gap or overlap at (${patch.x}, ${base + y})")
          covered[y] += patch.width
          checkSource(page, y, patch.sourceY + dy)
        }
      }
      for (fade in plan.fades) {
        val before = plan.pages.single { it.sourceIndex == fade.beforeSourceIndex }
        val after = plan.pages.single { it.sourceIndex == fade.afterSourceIndex }
        for (y in maxOf(window.start, fade.startY) until minOf(window.end, fade.endY)) {
          checkSource(before, y, y - before.position)
          checkSource(after, y, y - after.position)
        }
      }
      for (y in window.start until window.end) {
        if (covered[y] != width) fail("incomplete row ${base + y}")
        valid[base + y] = clean[y]
      }
    }
    val bad = valid.indexOf(false)
    assertEquals(-1, bad, "missing, displaced or obsolete pixels at row $bad")
  }
}
