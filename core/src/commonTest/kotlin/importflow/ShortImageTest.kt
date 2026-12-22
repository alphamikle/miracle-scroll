package app.miraclescroll.importflow

import kotlin.test.Test
import kotlin.test.assertNull

class ShortImageTest {
  @Test fun thumbnailHeightsCannotRevealAScrollbar() {
    for (height in 1..9) {
      val frames = List(5) { i ->
        RecordingSample(i.toLong(), 100, height, ByteArray(RECORDING_COLUMNS * height) { (it + i).toByte() })
      }
      assertNull(ScreenshotTrack.find(frames) {})
    }
  }
}
