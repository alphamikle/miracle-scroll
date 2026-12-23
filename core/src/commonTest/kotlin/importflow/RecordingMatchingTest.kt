package app.miraclescroll.importflow

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingMatchingTest {
  private val width = 288
  private val height = 512
  private val columns = RECORDING_COLUMNS

  @Test fun everyFrameOfARapidFlickContributesItsOwnRowsInBothDirections() {
    // No two nonconsecutive frames overlap. Even a single skipped observation
    // loses document rows. Some steps also need the narrow-strip video match.
    val tops = List(16) { i -> i * 359 + (i % 3) * 21 }
    val document = Random(91).nextBytes((tops.last() + height) * columns)
    for (positions in listOf(tops, tops.reversed())) {
      val stream = RecordingStream()
      val frames = positions.mapIndexed { index, top ->
        val noise = Random(index)
        val luma = ByteArray(height * columns) { i ->
          val value = document[top * columns + i].toInt() and 255
          (value + noise.nextInt(-3, 4)).coerceIn(0, 255).toByte()
        }
        RecordingSample(5_000_000_000L + index * 8_333L, width, height, luma)
      }
      val inputs = frames.associateBy { it.timeUs }
      val sources = mutableMapOf<Long, Long>()
      fun read(window: RecordingWindow?) {
        if (window == null) return
        for (page in window.plan.pages) {
          assertTrue(window.matches(inputs.getValue(page.timeUs)))
          val coordinate = window.origin + page.position
          // A shared boundary frame must register identically in both windows.
          sources.put(page.timeUs, coordinate)?.let { assertEquals(it, coordinate) }
          assertTrue(page.patches.any { it.width > 0 && it.height > 0 })
        }
      }
      for (frame in frames) read(stream.observe(frame) { false })
      read(stream.finish { false })
      val expected = frames.indices.associate { frames[it].timeUs to stream.top + positions[it] }
      assertEquals(expected, sources)
      assertEquals(height + tops.last(), stream.height)
    }
  }

  @Test fun aSingleFrameOneRowBeyondAHoldSuppliesTheLastOutputRow() {
    val tops = listOf(0, 150, 300, 450, 450, 450, 451, 450, 450, 450)
    val document = Random(188).nextBytes((height + tops.max()) * columns)
    val frames = tops.mapIndexed { index, top ->
      RecordingSample(index * 8_333L, width, height,
        document.copyOfRange(top * columns, (top + height) * columns))
    }
    val plan = ImportPlanner.recording(frames)
    assertEquals(height + 451, plan.height)
    val peak = plan.pages.single { it.sourceIndex == tops.indexOf(451) }
    assertEquals(frames[peak.sourceIndex].timeUs, peak.timeUs)
    val lastRow = peak.patches.filter { it.destinationY + it.height == plan.height }
    assertEquals(width, lastRow.sumOf { it.width })
    assertTrue(lastRow.all { it.sourceY + it.height == height })
  }

  @Test fun narrowOverlapAtTheTravelLimitDoesNotRelaxOrdinaryOrRevisitMatching() {
    val document = Random(992).nextBytes(2 * height * columns)
    fun frame(top: Int) = RecordingSample(top.toLong(), width, height,
      document.copyOfRange(top * columns, (top + height) * columns))
    val start = frame(0)
    val limit = height * 7 / 8
    val edge = frame(limit)
    assertEquals(limit, start.videoOffset(edge))
    assertEquals(-limit, edge.videoOffset(start))
    assertNull(start.videoOffset(frame(limit + 1)))
    assertNull(start.offset(edge))
    val nearby = frame(height / 3)
    assertEquals(height / 3, start.offset(nearby, revisit = true))
    val farther = frame(height / 3 + 1)
    assertEquals(height / 3 + 1, start.videoOffset(farther))
    assertNull(start.offset(farther, revisit = true))
  }

  @Test fun equallyStrongFlicksInOppositeDirectionsStayAmbiguous() {
    val random = Random(751)
    val first = RecordingSample(0, width, height, random.nextBytes(height * columns))
    val shift = 384
    val forward = random.nextBytes(height * columns)
    first.luma.copyInto(forward, startIndex = shift * columns)
    assertEquals(shift, first.videoOffset(RecordingSample(1, width, height, forward)))

    // Preserve the entire forward overlap and add an exact reverse overlap.
    val both = forward.copyOf()
    first.luma.copyInto(both, shift * columns, 0, (height - shift) * columns)
    val second = RecordingSample(2, width, height, both)
    assertNull(first.videoOffset(second))
    assertNull(second.videoOffset(first))
  }

  @Test fun signedQuarterRowRegistrationSurvivesIntegerPeakSelection() {
    // Independent triangular strokes rise or fall by 24 levels per row.
    // A quarter-row translation is exactly representable in byte luma.
    val random = Random(516)
    val signs = IntArray(height * columns / 4) { if (random.nextBoolean()) 1 else -1 }
    fun frame(top: Int, quarter: Int): RecordingSample {
      val luma = ByteArray(height * columns) { i ->
        val y = top + i / columns
        val sign = signs[y / 8 * columns + i % columns]
        val distance = kotlin.math.abs((y % 8) * 4 + quarter - 16)
        (128 + sign * (16 - distance) * 6).toByte()
      }
      return RecordingSample(top.toLong(), width, height, luma)
    }
    val a = frame(0, 0)
    val b = frame(113, 1)
    assertEquals(113, a.videoOffset(b))
    assertEquals(-113, b.videoOffset(a))
    assertEquals(113.25, a.refinedOffset(b, 113), .001)
    assertEquals(-113.25, b.refinedOffset(a, -113), .001)
  }
}
