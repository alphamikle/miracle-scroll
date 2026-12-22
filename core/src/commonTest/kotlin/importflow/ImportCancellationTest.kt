package app.miraclescroll.importflow

import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImportCancellationTest {
  private val height = 512
  private val document = Random(42).nextBytes(2000 * RECORDING_COLUMNS)

  private fun frame(top: Int) = RecordingSample(top.toLong(), 256, height,
    document.copyOfRange(top * RECORDING_COLUMNS, (top + height) * RECORDING_COLUMNS))

  private fun recording() = RecordingImport().apply {
    for (top in 0..480 step 120) observe(frame(top))
  }

  private fun assertConsumed(session: RecordingImport) {
    assertFailsWith<ImportFailure> { session.observe(frame(600)) }
    assertFailsWith<ImportFailure> { session.finish() }
  }

  @Test fun cancellationInterruptsSamplingBeforeAnInvalidJoin() {
    var polls = 0
    assertFailsWith<CancellationException> {
      ImportPlanner.orderedScreenshots(listOf(frame(0), frame(1200)), true) { ++polls >= 5 }
    }
  }

  @Test fun cancellationInterruptsOverlapSearchInBothOrderingModes() {
    val frames = listOf(frame(0), frame(1200))
    for (manual in listOf(true, false)) {
      var sampled = false
      val inputs = object : List<RecordingSample> by frames {
        override fun iterator() = iterator {
          yieldAll(frames)
          sampled = true
        }
      }
      assertFailsWith<CancellationException> {
        ImportPlanner.orderedScreenshots(inputs, manual) { sampled }
      }
    }
  }

  @Test fun cancellationDuringRelocationDiscardsPartialTracking() {
    val session = recording()
    var polls = 0
    // A distant frame forces a search through several earlier references.
    assertFailsWith<CancellationException> { session.observe(frame(1200)) { ++polls >= 3 } }
    assertConsumed(session)
  }

  @Test fun cancellationConsumesTheSessionBeforeOrDuringMosaicPlanning() {
    for (threshold in listOf(1, 20)) {
      val session = recording()
      var polls = 0
      assertFailsWith<CancellationException> { session.finish { ++polls >= threshold } }
      assertConsumed(session)
    }
  }

  @Test fun activeCallbacksPreserveOrderingTimingAndFailureDetails() {
    val frames = listOf(frame(0), frame(120), frame(240))
    val ordered = ImportPlanner.orderedScreenshots(frames.reversed(), false) { false }
    assertEquals(listOf(2, 1, 0), ordered.pages.map { it.sourceIndex })
    val failure = assertFailsWith<ImportFailure> {
      ImportPlanner.orderedScreenshots(frames.reversed(), true) { false }
    }
    assertEquals(1, failure.pair)

    val session = RecordingImport()
    var cancelled = false
    session.observe(frames.first()) { cancelled }
    cancelled = true
    session.observe(frames[1]) { false }
    session.observe(frames.last())
    val plan = session.finish { false }
    assertEquals(height + 240, plan.height)
    assertEquals(240L, plan.pages.last().timeUs)
    assertConsumed(session)
  }
}
