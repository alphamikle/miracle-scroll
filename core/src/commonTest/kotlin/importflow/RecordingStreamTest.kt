package app.miraclescroll.importflow

import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.*

class RecordingStreamTest {
  private val width = 1080
  private val height = 1920
  private val header = 96
  private val footer = 80
  private val columns = RECORDING_COLUMNS

  // Regenerate any viewport by document coordinate, including negative coordinates.
  // Long timestamps catch journal fields accidentally narrowed to 32 bits.
  private fun time(index: Int) = 5_000_000_000L + index * 40_003L
  private fun frame(top: Int, index: Int): RecordingSample {
    val pixels = ByteArray(columns * height)
    pixels.fill(17, 0, header * columns)
    for (y in header until height - footer) {
      Random(top + y).nextBytes(pixels, y * columns, (y + 1) * columns)
    }
    pixels.fill(88, (height - footer) * columns)
    return RecordingSample(time(index), width, height, pixels)
  }

  private fun verifyScroll(tops: List<Int>) {
    val stream = RecordingStream()
    val first = tops.min()
    val rows = height + tops.max() - first
    // Model only row ownership, never retain windows or build the full raster.
    // A later write can replace temporary chrome from an earlier window.
    val correct = BooleanArray(rows)
    var windows = 0
    var lastTime = Long.MIN_VALUE
    var originOfFirstRow: Long? = null

    fun write(record: ByteArray, observed: Int) {
      val window = WindowCodec.decode(record)
      val plan = window.plan
      assertEquals(width, plan.width)
      assertTrue(plan.width.toLong() * plan.height <= 32_000_000L, "unbounded window: ${plan.height} rows")
      assertTrue(window.start in 0 until window.end && window.end <= plan.height)
      assertTrue(plan.pages.isNotEmpty())
      assertTrue(plan.pages.zipWithNext().all { (a, b) -> a.position <= b.position })
      assertTrue(plan.pages.minOf { it.timeUs } >= lastTime, "would require rewinding the decoder")
      lastTime = plan.pages.maxOf { it.timeUs }
      assertTrue(lastTime <= time(observed))

      val covered = IntArray(plan.height)
      val valid = BooleanArray(plan.height) { true }
      val patches = mutableListOf<ImportPatch>()
      for (page in plan.pages) {
        val index = tops.indices.first { time(it) == page.timeUs }
        val expected = tops[index] - first
        val base = window.origin + page.position - expected
        if (originOfFirstRow == null) originOfFirstRow = base
        assertEquals(originOfFirstRow, base, "registration drift at frame $index")
        assertTrue(window.matches(frame(tops[index], index)))
        for (patch in page.patches) {
          assertTrue(patch.x >= 0 && patch.width in 1..width - patch.x)
          assertTrue(patch.sourceY >= 0 && patch.height in 1..height - patch.sourceY)
          assertEquals(page.position + patch.sourceY, patch.destinationY)
          assertTrue(patch.destinationY in 0..plan.height - patch.height)
          patches += patch
          for (dy in 0 until patch.height) {
            val y = patch.destinationY + dy
            val source = patch.sourceY + dy
            val output = expected + source
            if ((source < header) != (output < header) ||
              (source >= height - footer) != (output >= rows - footer)) valid[y] = false
          }
        }
      }
      // Equal total widths alone could hide a hole offset by a double write.
      for (patch in patches.sortedBy { it.x }) {
        for (y in patch.destinationY until patch.destinationY + patch.height) {
          if (patch.x != covered[y]) fail("Gap or overlap in window $windows at (${patch.x}, $y)")
          covered[y] += patch.width
        }
      }
      val offset = window.origin - checkNotNull(originOfFirstRow)
      assertTrue(offset + window.start >= 0 && offset + window.end <= rows)
      for (y in window.start until window.end) {
        if (covered[y] != width) fail("Window $windows row $y covers ${covered[y]} of $width pixels")
        correct[offset.toInt() + y] = valid[y]
      }
      windows++
    }

    for ((index, top) in tops.withIndex()) {
      stream.observe(frame(top, index)) { false }?.let { write(it.encode(), index) }
    }
    assertTrue(windows >= 2, "expected incremental writes before finish")
    stream.finish { false }?.let { write(it.encode(), tops.lastIndex) }
    assertEquals(width, stream.width)
    assertEquals(rows, stream.height)
    assertEquals(originOfFirstRow, stream.top)
    val gap = correct.indexOf(false)
    assertEquals(-1, gap, "missing row or repeated toolbar at $gap")
  }

  @Test fun longForwardScrollWritesEveryRowAcrossWindowBoundaries() {
    verifyScroll(List(126) { it * 803 })
  }

  @Test fun reverseScrollPreservesSpatialOrderWithDescendingPageTimes() {
    verifyScroll(List(82) { -it * 777 })
  }

  @Test fun turnaroundRevisitsEarlierWindowsAndExtendsPastTheOpeningScreen() {
    val outward = List(46) { it * 813 }
    verifyScroll(outward + List(76) { outward.last() - (it + 1) * 811 })
  }

  @Test fun longPauseKeepsTheSameExtentAndPreservesLateTimestamps() {
    val stream = RecordingStream()
    val held = frame(450, 1)
    assertNull(stream.observe(frame(0, 0)) { false })
    // Feed a sparse two-hour hold without allocating a video-length fixture.
    repeat(120) { minute ->
      val sample = RecordingSample(held.timeUs + minute * 60_000_000L, width, height, held.luma)
      assertNull(stream.observe(sample) { false })
    }
    val end = RecordingSample(held.timeUs + 7_200_000_000L, width, height, frame(900, 2).luma)
    assertNull(stream.observe(end) { false })
    val window = WindowCodec.decode(assertNotNull(stream.finish { false }).encode())
    assertEquals(height + 900, stream.height)
    assertTrue(window.matches(end))
    assertEquals(end.timeUs, window.plan.pages.last().timeUs)
  }

  @Test fun journalRoundTripPreservesSelectedSamplesAndRejectsChangedInput() {
    val stream = RecordingStream()
    val tops = listOf(0, -370, -805, -1203)
    for ((index, top) in tops.withIndex()) assertNull(stream.observe(frame(top, index)) { false })
    val original = assertNotNull(stream.finish { false })
    val bytes = original.encode()
    val restored = WindowCodec.decode(bytes)
    assertEquals(original.origin, restored.origin)
    assertEquals(0, restored.start)
    assertEquals(height + 1203, restored.end)
    assertEquals(restored.end, restored.plan.height)
    assertEquals(width, restored.plan.width)
    assertEquals(stream.top, restored.origin)
    assertEquals(restored.end, stream.height)
    assertContentEquals(bytes, restored.encode())
    assertTrue(restored.plan.pages.isNotEmpty())
    for (page in restored.plan.pages) {
      val index = tops.indices.first { time(it) == page.timeUs }
      val sample = frame(tops[index], index)
      assertTrue(restored.matches(sample))
      assertFalse(restored.matches(RecordingSample(sample.timeUs + 1, width, height, sample.luma)))
      val changed = sample.luma.copyOf()
      changed[changed.lastIndex] = (changed.last() + 1).toByte()
      assertFalse(restored.matches(RecordingSample(sample.timeUs, width, height, changed)))
    }
    assertFailsWith<ImportFailure> { WindowCodec.decode(bytes.copyOf(bytes.size - 1)) }
    assertFailsWith<ImportFailure> { WindowCodec.decode(bytes + 0.toByte()) }
  }

  @Test fun endingOnAWindowBoundaryOrJustPastItPreservesTheLastRow() {
    for (extra in listOf(0, 37)) {
      val stream = RecordingStream()
      // Discover the boundary from actual emission, independent of the budget.
      val stop = (0..40).first { stream.observe(frame(it * 800, it)) { false } != null }
      val edge = stop * 800
      if (extra > 0) assertNull(stream.observe(frame(edge + extra, stop + 1)) { false })
      val tail = stream.finish { false }
      if (extra == 0) assertNull(tail) else {
        assertNotNull(tail)
        assertEquals(stream.top + stream.height, tail.origin + tail.end)
        assertEquals(time(stop), tail.plan.pages.minOf { it.timeUs })
        assertEquals(time(stop + 1), tail.plan.pages.maxOf { it.timeUs })
      }
      assertEquals(height + edge + extra, stream.height)
      assertFailsWith<ImportFailure> { stream.finish { false } }
    }
  }

  @Test fun invalidViewportSizesFailBeforeTracking() {
    for ((w, h) in listOf(95 to 512, 512 to 95, 8193 to 512, 512 to 8193, 4096 to 2500)) {
      val sample = RecordingSample(0, w, h, ByteArray(h * columns))
      assertFailsWith<ImportFailure> { RecordingStream().observe(sample) { false } }
    }
  }

  @Test fun emptyStationaryAndDisconnectedRecordingsFail() {
    for (tops in listOf(emptyList(), listOf(0), List(5) { 0 }, listOf(0, 500, 980, 5000, 5500, 6050))) {
      assertFailsWith<ImportFailure> {
        val stream = RecordingStream()
        tops.forEachIndexed { index, top -> stream.observe(frame(top, index)) { false } }
        stream.finish { false }
      }
    }
  }

  @Test fun timestampsMustIncreaseAndDimensionsMustStayFixed() {
    val next = frame(400, 2)
    for (invalid in listOf(frame(400, 1), frame(400, 0),
      RecordingSample(next.timeUs, width + 1, height, next.luma),
      RecordingSample(next.timeUs, width, height - 1, next.luma.copyOf((height - 1) * columns)))) {
      val stream = RecordingStream()
      stream.observe(frame(0, 1)) { false }
      assertFailsWith<ImportFailure> { stream.observe(invalid) { false } }
    }
  }

  @Test fun cancellationInterruptsObservationAndFinalPlanning() {
    for (duringObservation in listOf(true, false)) {
      val stream = RecordingStream()
      repeat(4) { stream.observe(frame(it * 420, it)) { false } }
      assertFailsWith<CancellationException> {
        if (duringObservation) stream.observe(frame(1680, 4)) { true }
        else {
          var polls = 0
          stream.finish { ++polls >= 3 }
        }
      }
      assertFailsWith<ImportFailure> { stream.finish { false } }
    }
  }

  @Test fun verifiedOpeningScreenSurvivesWindowBoundaries() {
    fun scroll(close: Int): RecordingStream {
      val session = RecordingStream()
      var n = 0
      repeat(5) { session.observe(frame(-50000, n++)) { false } }
      repeat(35) { session.observe(frame(it * 700, n++)) { false } }
      repeat(5) { session.observe(frame(close, n++)) { false } }
      return session
    }
    val connected = scroll(-50000)
    connected.finish { false }
    assertEquals(height + 34 * 700, connected.height)
    assertFailsWith<ImportFailure> { scroll(-90000).finish { false } }
  }

  @Test fun aLargeReverseBridgeCanBeJournaledWithTheLatestFrameInsideTheRun() {
    val session = RecordingStream()
    val positions = listOf(0, 500, 1000) + (16000 downTo 0 step 500) + listOf(-500, -1000)
    var bridged = false
    fun checkWindow(window: RecordingWindow?) {
      if (window == null) return
      val decoded = WindowCodec.decode(window.encode())
      if (decoded.plan.height * 2160L > 32_000_000L) bridged = true
      for (page in decoded.plan.pages) {
        val expected = positions[((page.timeUs - time(0)) / 40_003).toInt()]
        assertEquals(expected.toLong(), decoded.origin + page.position)
      }
    }
    for ((i, y) in positions.withIndex()) {
      val input = RecordingSample(time(i), 2160, height, frame(y, i).luma)
      checkWindow(session.observe(input) { false })
    }
    checkWindow(session.finish { false })
    assertTrue(bridged)
    assertEquals(-1000L, session.top)
    assertEquals(height + 17000, session.height)
  }
}
