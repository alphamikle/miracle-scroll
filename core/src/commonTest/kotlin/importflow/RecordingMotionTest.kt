package app.miraclescroll.importflow

import kotlin.test.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

class RecordingMotionTest {
  private val height = 960
  private val columns = RECORDING_COLUMNS
  private val document = Random(718).nextBytes(columns * 4000)

  // A deterministic moving texture, two stationary bars and bounded compression noise.
  private fun frame(top: Int, time: Long, obstruction: Boolean = false): RecordingSample {
    val noise = Random(time)
    val pixels = ByteArray(columns * height) { index ->
      val y = index / columns
      val x = index % columns
      when {
        y < 52 || y >= height - 60 -> if (x % 4 == 1) 28 else 220
        obstruction && y in 155..245 -> 162
        obstruction && x in 40..46 && y in 580..632 -> 255
        else -> ((document[index + top * columns].toInt() and 255) + noise.nextInt(-3, 4))
          .coerceIn(0, 255)
      }.toByte()
    }
    return RecordingSample(time, 432, height, pixels)
  }

  // Two copies of a heading are 611 rows apart. The intervening strokes
  // are unique. Both the repeated heading and the scroll are sampled at
  // fractional row phases, so a narrow overlap can look more convincing
  // than the true match across the body.
  private val approach = listOf(0, 53, 100, 139, 180, 222, 266, 299, 329, 346, 360, 378)

  @Test fun repeatedHeadingCannotTurnASmallAdvanceIntoALargeReverse() {
    val random = Random(1)
    val paper = IntArray(1600 * columns) { 240 }
    for (y in 0..(paper.size / columns - 4) step 13) for (x in 1..62) {
      if (random.nextInt(100) >= 18) continue
      repeat(random.nextInt(2, 5)) { dy ->
        paper[(y + dy) * columns + x] = random.nextInt(16, 76)
      }
    }
    val title = 430
    val duplicate = title + 611
    val length = 290
    paper.copyInto(paper, duplicate * columns, title * columns, (title + length) * columns)
    val tops = approach + listOf(413, 446, 493)
    val tracker = RecordingTrack(32L shl 20)
    for ((index, top) in tops.withIndex()) {
      val phase = when (top) {
        360 -> -15
        346, 378 -> 0
        else -> 15
      }
      val pixels = ByteArray(height * columns) { i ->
        val y = i / columns
        val row = y + top
        val shift = if (row in duplicate until duplicate + length) phase - 30 else phase
        val value = paper[row * columns + i % columns]
        val neighbor = paper[(row + if (shift < 0) -1 else 1) * columns + i % columns]
        if (y < 56 || y >= 925) 110 else (value + (neighbor - value) * kotlin.math.abs(shift) / 100).toByte()
      }
      tracker.observe(RecordingSample(index * 11_000L, 432, height, pixels))
    }
    // The transition from the anchor at 360 to 413 is +53, not -558.
    val views = tracker.finish {}
    assertEquals(tops.last(), views.last().position)
    for (view in views) assertEquals(tops[view.sourceIndex], view.position)
  }

  @Test fun realLargeReverseAfterSmallForwardStepsKeepsBothExtremes() {
    val tops = approach + listOf(-198, -241, -299)
    val tracker = RecordingTrack(32L shl 20)
    for ((index, top) in tops.withIndex()) tracker.observe(frame(top + 400, index * 11_000L))
    val views = tracker.finish {}
    assertEquals(tops.max() - tops.min(), views.last().position)
    for (view in views) assertEquals(tops[view.sourceIndex] - tops.min(), view.position)
  }

  @Test fun unevenTimestampsPauseReverseAndLocalOcclusionPreserveExactOffsets() {
    val frames = listOf(
      frame(400, 0), frame(400, 33_333), frame(401, 97_000),
      frame(563, 144_000, obstruction = true), frame(478, 233_000), frame(865, 561_000)
    )
    assertEquals(listOf(0, 1, 162, -85, 387), frames.zipWithNext { a, b -> a.offset(b) })
  }

  @Test fun unrelatedOrFeaturelessOrAmbiguousMotionCannotProveAJoin() {
    assertNull(frame(0, 0).offset(frame(2100, 20_000)))
    val blank = RecordingSample(0, 432, height, ByteArray(columns * height))
    assertNull(blank.offset(blank))
    val tile = Random(255).nextBytes(48 * columns)
    fun repeated(offset: Int) = RecordingSample(10_000, 432, height,
      ByteArray(columns * height) { tile[(it + offset * columns) % tile.size] })
    assertNull(repeated(0).offset(repeated(15)))
    assertNull(repeated(0).videoOffset(repeated(15)))
    assertNull(frame(0, 0).videoOffset(frame(2100, 20_000)))
  }

  @Test fun oneMovingCardCannotConnectUnrelatedDocuments() {
    val a = frame(0, 0)
    val foreign = frame(2000, 33_333).luma.copyOf()
    // Copy the same richly textured card, but nothing else, 400 rows up.
    a.luma.copyInto(foreign, 180 * columns, 580 * columns, 680 * columns)
    val b = RecordingSample(33_333, a.width, a.height, foreign)
    assertNull(a.videoOffset(b))
    assertNull(b.videoOffset(a))
  }

  @Test fun aCompressedFlickCanUseTheLastViewBeforeALargeJump() {
    // 430 and 466 share one spatial bin. The earlier view has less than
    // the minimum supported overlap with 1286, while the later one connects.
    val positions = intArrayOf(0, 200, 430, 466, 1286, 1480, 1700)
    val result = track(*positions).finish {}
    assertEquals(1700, result.last().position)
    for (view in result) assertEquals(positions[view.sourceIndex], view.position)
  }

  private fun track(vararg positions: Int): RecordingTrack {
    val track = RecordingTrack(8_000_000L)
    positions.forEachIndexed { index, position -> track.observe(frame(position, index * 40_000L)) }
    return track
  }

  @Test fun aReversePassCanBridgeAGapWithoutDiscardingTheFarthestViewport() {
    val result = track(0, 200, 400, 2000, 1800, 1600, 1400, 1200, 1000, 800, 600, 400).finish {}
    assertEquals(0, result.first().position)
    assertEquals(2000, result.last().position)
    assertTrue(result.zipWithNext().all { (a, b) -> b.position - a.position in 0..height * 2 / 3 })
  }

  @Test fun cancellationInterruptsSeamVerification() {
    val recording = track(0, 121, 330, 620)
    assertFailsWith<CancellationException> {
      recording.finish { throw CancellationException() }
    }
  }

  @Test fun revisitingEarlierRowsCanRecoverTheMissingStartAndThenContinuePastTheOldEnd() {
    // Start mid-page. The long jumps do not overlap the immediately preceding viewport.
    // Only the later passes reach both extremes of the document.
    val positions = intArrayOf(
      625, 845, 1068, 1280, 1501, 1736, 1964, 2188, 2410,
      850, 850, 634, 423, 212, 0,
      1910, 2177, 2401, 2627, 2849,
      718, 930, 1154
    )
    val output = track(*positions).finish {}
    assertEquals(0, output.first().position)
    assertEquals(2849, output.last().position)
    assertTrue(output.zipWithNext().all { (a, b) -> b.position - a.position in 0 until height })
    // Each retained frame has an independent ground truth, even after a reversal.
    for (view in output) {
      val index = (view.sample.timeUs / 40_000L).toInt()
      assertEquals(positions[index], view.position, "wrong document coordinate for frame $index")
    }
  }

  @Test fun jumpingBackIntoUnseenContentWithNoBridgeCannotBeTreatedAsARevisit() {
    // Two coherent runs with the same fixed chrome but no shared document rows.
    assertFailsWith<ImportFailure> {
      track(1640, 1853, 2077, 2291, 2510, 2735, 0, 202, 411, 609).finish {}
    }
  }

  @Test fun onlyAProvenReturnCanReconnectAfterForeignScrolling() {
    val output = track(0, 155, 319, 2000, 2210, 2240, 275, 472, 701).finish {}
    assertEquals(0, output.first().position)
    assertEquals(701, output.last().position)
    assertTrue(output.zipWithNext().all { (a, b) -> a.position <= b.position })
    assertFalse(output.any { it.sample.timeUs in 120_000L..200_000L })
    assertFailsWith<ImportFailure> { track(0, 155, 319, 2000, 2210, 2240).finish {} }
    assertFailsWith<ImportFailure> { track(42, 42, 42, 42).finish {} }
  }

  @Test fun translucentFooterDoesNotBlockAClearViewOfTheSameRows() {
    fun panel(position: Int, time: Long): RecordingView {
      val pixels = frame(position, time).luma.copyOf()
      for (y in 852 until 900) for (x in 0 until columns) {
        val i = y * columns + x
        // Small transparent gaps let the moving-row detector see through the panel.
        if (x % 6 != 0) pixels[i] = (if (x % 3 == 1) 40 else 208).toByte()
      }
      return RecordingView(RecordingSample(time, 432, height, pixels), position)
    }
    val first = panel(0, 0)
    val next = panel(155, 80_000)
    val patches = RecordingMosaic(listOf(first, next)).plan {}
    assertTrue(patches.getValue(80_000L).any { 870 in it.y until it.y + it.height })
    assertTrue(patches.getValue(0L).none { 870 in it.y until it.y + it.height })
  }

  @Test fun aRigidReverseAndAnUnrelatedPageAreNotStretchEvidence() {
    val peak = frame(640, 0)
    assertFalse(peak.stretchedAbove(frame(613, 100_000), 27) {})
    assertFalse(peak.stretchedAbove(frame(2220, 100_000), 27) {})
  }
}
