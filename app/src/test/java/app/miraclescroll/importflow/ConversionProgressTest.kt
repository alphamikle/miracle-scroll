package app.miraclescroll.importflow

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversionProgressTest {
  @Test fun neitherEncoderCompletionNorCommitMeansPublished() {
    val creating = ImportState(phase = ImportPhase.Creating, progress = 1f)
    assertEquals(.99f, creating.conversionProgress, 0f)
    assertEquals(.99f, creating.copy(progress = 1.2f).conversionProgress, 0f)
    assertEquals(.99f, creating.copy(phase = ImportPhase.Committing, progress = .7f).conversionProgress, 0f)
    assertEquals(.99f, creating.copy(phase = ImportPhase.Saved, published = null).conversionProgress, 0f)
  }

  @Test fun invalidFractionsNeverReachTheProgressIndicator() {
    val creating = ImportState(recording = true, phase = ImportPhase.Creating, progress = .42f)
    assertEquals(.42f, creating.conversionProgress, 0f)
    for (fraction in listOf(-.1f, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
      assertEquals("reported $fraction", 0f, creating.copy(progress = fraction).conversionProgress, 0f)
    }
  }
}
