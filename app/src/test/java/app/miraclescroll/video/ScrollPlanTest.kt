package app.miraclescroll.video

import org.junit.Assert.*
import org.junit.Test

class ScrollPlanTest {
  @Test fun portraitDeviceAndSocialFormats() {
    val phone = FrameSize(3200, 1440).portrait()
    assertEquals("9:20", phone.ratio)
    assertEquals(FrameSize(1080, 2400), phone.atWidth(1080))
    assertEquals(FrameSize(1080, 1920), FrameSize(9, 16).atWidth(1080))
  }

  @Test fun bothEndsAndEveryStepAreLinear() {
    for (ratio in listOf(FrameSize(9, 20), FrameSize(9, 16), FrameSize(4, 5), FrameSize(1, 1))) {
      val plan = ScrollPlan(FrameSize(1440, 25533), ratio.atWidth(1080), 4)
      val last = plan.frameCount - 1
      assertEquals(0.0, plan.offset(0), 0.0)
      assertEquals(plan.scaledHeight, plan.offset(last) + plan.frame.height, 0.000001)
      for (i in 1..last) {
        assertEquals(plan.distance / last, plan.offset(i) - plan.offset(i - 1), 1e-8)
        assertTrue(plan.timestampNs(i) - plan.timestampNs(i-1) in 33333333L..33333334L)
      }
    }
  }

  @Test fun fitsWithoutScrollingOrStretching() {
    val plan = ScrollPlan(FrameSize(720, 960), FrameSize(1080, 1920), 4)
    assertEquals(1440.0, plan.scaledHeight, 0.0)
    assertEquals(0.0, plan.offset(plan.frameCount-1), 0.0)
    assertEquals(3000L, plan.durationMs)
  }
}
