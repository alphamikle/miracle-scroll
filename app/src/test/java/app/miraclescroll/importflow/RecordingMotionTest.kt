package app.miraclescroll.importflow

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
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
    assertThrows(CancellationException::class.java) {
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
      assertEquals("wrong document coordinate for frame $index", positions[index], view.position)
    }
  }

  @Test fun jumpingBackIntoUnseenContentWithNoBridgeCannotBeTreatedAsARevisit() {
    // Two coherent runs with the same fixed chrome but no shared document rows.
    assertThrows(ImportFailure::class.java) {
      track(1640, 1853, 2077, 2291, 2510, 2735, 0, 202, 411, 609).finish {}
    }
  }

  @Test fun onlyAProvenReturnCanReconnectAfterForeignScrolling() {
    val output = track(0, 155, 319, 2000, 2210, 2240, 275, 472, 701).finish {}
    assertEquals(0, output.first().position)
    assertEquals(701, output.last().position)
    assertTrue(output.zipWithNext().all { (a, b) -> a.position <= b.position })
    assertFalse(output.any { it.sample.timeUs in 120_000L..200_000L })
    assertThrows(ImportFailure::class.java) { track(0, 155, 319, 2000, 2210, 2240).finish {} }
    assertThrows(ImportFailure::class.java) { track(42, 42, 42, 42).finish {} }
  }
}
