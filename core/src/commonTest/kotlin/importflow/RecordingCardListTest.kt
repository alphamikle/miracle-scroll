package app.miraclescroll.importflow

import kotlin.test.*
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
    assertEquals(stops, views.map { it.position }.distinct(), "missing, duplicated or displaced card positions")
    for (view in views) {
      val time = view.sample.timeUs
      assertEquals(expected[time], view.position, "unexpected source or displacement at $time us")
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
    assertTrue(expected.keys.containsAll(plan.keys), "a non-document frame supplied pixels")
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
    assertFailsWith<ImportFailure> { track(first + switch + second) }
  }

  @Test fun overshootExposesBlankPaperBehindFloatingControlAboveStationaryFooter() {
    val doc = document(31)
    val offsets = stops.dropLast(1) + listOf(bottom + 36, bottom + 14, bottom, bottom, bottom, bottom)
    val frames = offsets.map { page(doc, it, floating = true) }
    val expected = frames.map { it.timeUs }.zip(offsets).filter { it.second <= bottom }.toMap()
    val views = assertPositions(frames, expected)
    assertEquals(bottom, views.last().position, "the settled bottom owns the footer")
    assertEquals(header + cards * pitch + footer, RecordingMosaic(views).height)
  }

  @Test fun aSecondSwipeBackDoesNotRestoreElasticPadding() {
    val doc = document(31)
    val offsets = stops.dropLast(1) + listOf(bottom + 56, bottom + 56, bottom + 25, bottom + 9) +
      List(10) { bottom } + listOf(bottom - 130, bottom - 300, bottom - 412, bottom - 221) +
      List(6) { bottom - 190 }
    val frames = offsets.map { page(doc, it, floating = true) }
    val stream = RecordingStream()
    frames.forEach { stream.observe(it) { false } }
    val plan = assertNotNull(stream.finish { false }).plan
    assertEquals(height + bottom, plan.height)
    val footer = plan.pages.single { page -> page.patches.any { it.destinationY + it.height == plan.height } }
    assertEquals(bottom, offsets[footer.sourceIndex])
  }

  @Test fun laterSwipeCannotEraseDetailOrAnIntentionalVisitToTheBottom() {
    val doc = document(31)
    val back = List(8) { bottom - 80 } + listOf(bottom - 270, bottom - 430)
    val scroll = (stops + back).map { page(doc, it) }
    assertEquals(bottom, track(scroll).last().position, "the last card has real content")
    val held = stops + List(9) { bottom + 56 } + List(8) { bottom } + back
    assertEquals(bottom + 56, track(held.map { page(doc, it) }).last().position)
  }

  // Simulate a fling into a pinned bottom edge. The same row moves by
  // different amounts along the viewport, then the list returns to rest.
  private fun stretched(rest: RecordingSample, amount: Int): RecordingSample {
    val pixels = IntArray(height * columns) { i ->
      val y = i / columns
      val source = if (y in header until height - footer)
        y + (amount * (height - footer - y) + height / 2) / height else y
      rest.value(source * columns + i % columns)
    }
    return sample(pixels)
  }

  @Test fun immediateReverseAfterStretchKeepsTheLastRigidBottomAcrossWindows() {
    // The only rigid bottom is the single frame just before the fling
    // stretches the page. The next swipe leaves no stationary evidence.
    verifyFastReturn(held = 0, elastic = true)
  }

  @Test fun immediateRigidReverseCannotDiscardTheLastDetailedCard() {
    verifyFastReturn(held = 0, elastic = false)
  }

  @Test fun shortRestAfterStretchSurvivesAReverseSwipeAcrossWindows() {
    for (held in listOf(4, 6)) verifyFastReturn(held, elastic = true)
  }

  @Test fun shortRestAfterRigidTurnKeepsTheNewlyExposedLastLine() {
    verifyFastReturn(4, elastic = false)
  }

  private fun verifyFastReturn(held: Int, elastic: Boolean) {
    // Start near the bottom, then reverse far enough to flush during the return.
    val start = 3 * cards * pitch
    val doc = document(21) + document(42) + document(63) + document(83)
    val end = start + bottom
    val stream = RecordingStream()
    val windows = mutableListOf<RecordingWindow>()
    val validEnds = mutableSetOf<Long>()
    var pts = 0L
    fun feed(frame: RecordingSample, atEnd: Boolean = false) {
      if (atEnd) validEnds += pts
      val timed = RecordingSample(pts, width, height, frame.luma)
      stream.observe(timed) { false }?.let { windows += WindowCodec.decode(it.encode()) }
      pts += 23_000L
    }
    for (top in stops) feed(page(doc, start + top), atEnd = top == bottom)
    val rest = if (elastic) end else end - 80
    if (elastic) {
      val rigid = page(doc, end)
      // The deformation decays for 322 ms after the peak. The next swipe
      // can follow immediately or after a short hold of 69 or 115 ms.
      for (amount in listOf(22, 28, 32, 31, 28, 25, 20, 15, 13, 12, 10, 8, 6, 4, 2, 1)) {
        feed(stretched(rigid, amount))
      }
    }
    repeat(held) { feed(page(doc, rest), atEnd = elastic) }
    assertTrue(windows.isEmpty())
    for (top in rest - 180 downTo 1 step 180) feed(page(doc, top))
    feed(page(doc, 0))
    assertTrue(windows.isNotEmpty(), "expected a flush on the reverse swipe")
    stream.finish { false }?.let { windows += WindowCodec.decode(it.encode()) }
    assertEquals(end + height, stream.height)
    val edge = windows.first()
    assertEquals(stream.top + stream.height, edge.origin + edge.end)
    val owner = edge.plan.pages.single { it.patches.any { p -> p.destinationY + p.height == edge.end } }
    assertTrue(owner.timeUs in validEnds, "wrong bottom owner at ${owner.timeUs} us")
  }

  @Test fun stretchedEndFramesCannotExtendTheListPastItsRestingPosition() {
    val doc = document(83)
    val rest = page(doc, bottom)
    val stream = RecordingStream()
    for (top in stops) stream.observe(page(doc, top)) { false }
    for (amount in listOf(22, 28, 32, 31, 28, 25, 20, 15, 13, 12, 10, 8, 6, 4, 2, 1)) {
      stream.observe(stretched(rest, amount)) { false }
    }
    val held = List(12) { page(doc, bottom) }
    for (sample in held) stream.observe(sample) { false }
    val plan = assertNotNull(stream.finish { false }).plan
    assertEquals(bottom + height, plan.height)
    val last = plan.pages.single { it.patches.any { p -> p.destinationY + p.height == plan.height } }
    assertEquals(bottom, last.position)
    assertTrue(last.timeUs in held.map { it.timeUs })
  }
}
