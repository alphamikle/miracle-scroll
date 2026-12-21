package app.miraclescroll.importflow

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class RecordingCardListTest {
  private val columns = RECORDING_COLUMNS
  private val width = 512
  private val height = 960
  private val header = 80
  private val footer = 80
  private val pitch = 160
  private val cards = 13
  private val bottom = cards * pitch - (height - header - footer)
  private val stops = listOf(0, 124, 301, 437, 632, 782, 916, 1103, bottom)
  private var timeUs = 0L

  // A thumbnail and variable-length lines of text distinguish cards even when
  // the same borders and dividers appear at every multiple of the card pitch.
  private fun document(seed: Int): IntArray {
    val random = Random(seed)
    val paper = IntArray(cards * pitch * columns) { 232 }
    fun fill(x: Int, y: Int, w: Int, h: Int, color: Int) {
      for (row in y until y + h) {
        val start = row * columns + x
        paper.fill(color, start, start + w)
      }
    }
    for (card in 0 until cards) {
      val top = card * pitch
      fill(2, top + 4, columns - 4, 134, 249)
      for (y in 0 until 112 step 4) for (x in 4..17) {
        fill(x, top + 14 + y, 1, 4, random.nextInt(22, 224))
      }
      for (line in 0..4) {
        var x = 21
        val right = random.nextInt(45, 61)
        while (x < right) {
          val size = minOf(random.nextInt(2, 9), right - x)
          fill(x, top + 14 + line * 23, size, random.nextInt(8, 17), random.nextInt(22, 115))
          x += size + 2
        }
      }
    }
    return paper
  }

  private fun sample(pixels: IntArray): RecordingSample {
    timeUs += 43_000L
    val noise = Random(timeUs)
    return RecordingSample(timeUs, width, height, ByteArray(pixels.size) {
      (pixels[it] + noise.nextInt(-2, 3)).toByte()
    })
  }

  private fun page(doc: IntArray, top: Int, floating: Boolean = false): RecordingSample =
    sample(IntArray(height * columns) { i ->
      val x = i % columns
      val y = i / columns
      val dx = (x - 55) * width / columns
      val dy = y - (height - footer - 4)
      when {
        // A circular action button straddles the navigation bar and the blank
        // padding below the last card. It never obscures the final text line.
        floating && dx * dx + dy * dy <= 17 * 17 -> 128
        y < header -> if (x in 4..28 && y in 31..46) 234 else 42
        y >= height - footer -> if (x in 22..41 && y in 929..934) 240 else 52
        else -> doc.getOrElse((y - header + top) * columns + x) { 232 }
      }
    })

  // A separate screen with a textured tile grid. Its content is unchanged on
  // return, but each observation has a new timestamp and quantization noise.
  private val otherScreen = Random(713).let { random ->
    IntArray(height * columns) { i ->
      val x = i % columns
      val y = i / columns
      if (x % 16 in 2..13 && y % 136 in 12..110) random.nextInt(35, 210) else 21
    }
  }

  private fun transition(seed: Int): RecordingSample {
    val random = Random(seed)
    return sample(IntArray(height * columns) { random.nextInt(30, 212) })
  }

  private fun track(frames: List<RecordingSample>): List<RecordingView> {
    val tracker = RecordingTrack(8_000_000L)
    frames.forEach(tracker::observe)
    return tracker.finish {}
  }

  private fun assertPositions(frames: List<RecordingSample>, expected: Map<Long, Int>): List<RecordingView> {
    val views = track(frames)
    assertEquals("missing, duplicated or displaced card positions", stops, views.map { it.position }.distinct())
    for (view in views) {
      val time = view.sample.timeUs
      assertEquals("unexpected source or displacement at $time us", expected[time], view.position)
    }
    return views
  }

  private fun surroundedList(withTransitions: Boolean) {
    val doc = document(31)
    val start = List(6) { sample(otherScreen) }
    val enter = if (withTransitions) listOf(transition(81), transition(82)) else emptyList()
    val scroll = stops.map { page(doc, it) }
    val leave = if (withTransitions) listOf(transition(83)) else emptyList()
    val end = List(8) { sample(otherScreen) }
    assertTrue(start.first().hasContent)
    assertEquals(0, start.first().offset(end.last()))
    val expected = scroll.map { it.timeUs }.zip(stops).toMap()
    val views = assertPositions(start + enter + scroll + leave + end, expected)
    val mosaic = RecordingMosaic(views)
    assertEquals(header + cards * pitch + footer, mosaic.height)
    val plan = mosaic.plan {}
    assertTrue("a non-document frame supplied pixels", expected.keys.containsAll(plan.keys))
    assertEquals(width * mosaic.height, plan.values.flatten().sumOf { it.width * it.height })
  }

  @Test fun sameTexturedStillBeforeAndAfterScrollDoesNotEnterTheDocument() {
    surroundedList(withTransitions = false)
  }

  @Test fun unmatchableTransitionsDoNotLoseTheFirstOrLastCard() {
    surroundedList(withTransitions = true)
  }

  @Test fun unrelatedMovingListsCannotBeDiscardedAsStillScreens() {
    val a = document(31)
    val b = document(92)
    val first = stops.map { page(a, it) }
    val switch = transition(53)
    val second = stops.map { page(b, it) }
    for (run in listOf(first, second)) {
      assertEquals(stops, track(run).map { it.position }.distinct())
    }
    assertThrows(ImportFailure::class.java) { track(first + switch + second) }
  }

  @Test fun overshootExposesBlankPaperBehindFloatingControlAboveStationaryFooter() {
    val doc = document(31)
    val offsets = stops.dropLast(1) + listOf(bottom + 36, bottom + 14, bottom, bottom, bottom, bottom)
    val frames = offsets.map { page(doc, it, floating = true) }
    val expected = frames.map { it.timeUs }.zip(offsets).filter { it.second <= bottom }.toMap()
    val views = assertPositions(frames, expected)
    assertEquals("the settled bottom owns the footer", bottom, views.last().position)
    assertEquals(header + cards * pitch + footer, RecordingMosaic(views).height)
  }
}
