package app.miraclescroll.importflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RecordingDecoderRetryTest {
  @Test fun aLateFrameRestartsOnceAndProgressNeverMovesBackwards() = runBlocking {
    val attempts = mutableListOf<String?>()
    val updates = mutableListOf<Float>()
    val result = RecordingStitcher.retryReorderedOutput({ updates.add(it) }) { rejected, report ->
      attempts += rejected
      report(0f)
      report(.12f)
      if (rejected == null) {
        report(.81f)
        throw RecordingDecoder.ReorderedOutput("primary")
      }
      report(.92f)
      report(1f)
      "complete"
    }
    assertEquals("complete", result)
    assertEquals(listOf(null, "primary"), attempts)
    assertEquals(listOf(0f, .12f, .81f, .92f, 1f), updates)
  }

  @Test fun aSecondBrokenDecoderCannotLoopOrReturnPartialPixels() {
    var attempts = 0
    assertThrows(ImportFailure::class.java) {
      runBlocking {
        RecordingStitcher.retryReorderedOutput<Unit>({}) { _, _ ->
          attempts++
          throw RecordingDecoder.ReorderedOutput("codec-$attempts")
        }
      }
    }
    assertEquals(2, attempts)
  }

  @Test fun cancellationRestrictionsAndUnmatchedContentNeverTriggerASecondDecode() {
    for (cause in listOf(CancellationException(), ImportFailure(),
      ImportRestricted(app.miraclescroll.licensing.ImportLimit.VIDEO_DURATION))) {
      var attempts = 0
      val actual = assertThrows(cause.javaClass) {
        runBlocking {
          RecordingStitcher.retryReorderedOutput<Unit>({}) { rejected, _ ->
            attempts++
            assertNull(rejected)
            throw cause
          }
        }
      }
      assertSame(cause, actual)
      assertEquals(1, attempts)
    }
  }
}
