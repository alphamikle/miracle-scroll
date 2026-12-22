package geometry

import app.miraclescroll.video.FrameSize
import app.miraclescroll.video.ScrollPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VideoPlanningTest {
  @Test fun portraitRatioUsesEvenOutputHeight() {
    val phone = FrameSize(3200, 1440).portrait()
    assertEquals("9:20", phone.ratio)
    assertEquals(FrameSize(1080, 2400), phone.atWidth(1080))
    assertEquals(FrameSize(100, 178), FrameSize(9, 16).atWidth(100))
  }

  @Test fun motionUsesFrameNumberAndCoversTheEntireImage() {
    val plan = ScrollPlan(FrameSize(1440, 7680), FrameSize(1080, 1920), 4)
    assertEquals(241, plan.frameCount)
    assertEquals(8033L, plan.durationMs)
    for (i in 0 until plan.frameCount) {
      assertEquals(i * 16.0, plan.offset(i))
      assertEquals(-i * 16.0, plan.imageTop(i))
      assertEquals(i * 1_000_000_000L / 30, plan.timestampNs(i))
      assertTrue(plan.sourceTop(i) >= 0)
    }
    assertEquals(7680.0, plan.sourceTop(240) + plan.visibleSourceHeight)
  }

  @Test fun shortStillsAreCenteredAndTinyScrollsHaveAMinimumDuration() {
    val frame = FrameSize(1080, 1920)
    val still = ScrollPlan(FrameSize(720, 960), frame, 4)
    assertEquals(3000L, still.durationMs)
    assertEquals(240.0, still.imageTop(89))
    assertEquals(960.0, still.visibleSourceHeight)
    val moving = ScrollPlan(FrameSize(1080, 1921), frame, 4)
    assertEquals(31, moving.frameCount)
    assertEquals(1.0, moving.sourceTop(30))
    assertEquals(1_000_000_000L, moving.timestampNs(30))
  }
}
