package app.miraclescroll.service

import app.miraclescroll.service.CaptureConnectionRecovery.Step
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureConnectionRecoveryTest {
    @Test
    fun enabledWithoutAnIdentifiedTargetAndDisabledWithATargetBothRequireConfirmation() {
        val recovery = CaptureConnectionRecovery()
        recovery.park(Step.FIRST, targetKnown = false, enabled = true)
        assertTrue(recovery.active)
        assertNull(recovery.takeOnBind())

        recovery.park(Step.NEXT, targetKnown = true, enabled = true)
        recovery.park(Step.NEXT, targetKnown = true, enabled = false)
        assertNull("disabling must invalidate an older authorized continuation", recovery.takeOnBind())
    }

    @Test
    fun lateBindingConsumesOnlyOneUserRequestAndCapturesAnAlreadySwipedPosition() = runBlocking {
        val progress = CaptureProgress().apply { acceptFirstFrame() }
        var swipes = 0
        val captured = mutableListOf<Int>()
        val gesture: suspend () -> GestureOutcome = { swipes++; GestureOutcome.COMPLETED }
        progress.prepare(471, gesture)
        progress.capture { captured += it; FrameDecision.RETRY }
        assertEquals(1, progress.acceptedFragments)

        val recovery = CaptureConnectionRecovery()
        repeat(2) { recovery.park(Step.NEXT, targetKnown = true, enabled = true) }
        assertEquals(Step.NEXT, recovery.takeOnBind())
        progress.capture { captured += it; FrameDecision.ACCEPTED }
        assertNull(recovery.takeOnBind())
        assertEquals(1, swipes)
        assertEquals(listOf(471, 471), captured)
        assertEquals(2, progress.acceptedFragments)
        assertNull(progress.pendingDistance)
    }

    @Test
    fun openingSettingsDisarmsAnOlderRequestAndBlocksAutomaticCaptureWhileAway() {
        val recovery = CaptureConnectionRecovery()
        recovery.park(Step.NEXT, targetKnown = true, enabled = true)
        recovery.openingSettings()
        assertTrue(recovery.afterSettings)
        assertNull(recovery.takeOnBind())
        recovery.park(Step.NEXT, targetKnown = true, enabled = true)
        assertNull("a bind in Settings cannot release another gesture", recovery.takeOnBind())

        recovery.completed()
        assertFalse(recovery.afterSettings)
        assertFalse(recovery.active)
        recovery.park(Step.NEXT, targetKnown = true, enabled = true)
        assertEquals(Step.NEXT, recovery.takeOnBind())
        assertNull(recovery.takeOnBind())
    }

    @Test
    fun denialAndFinishingInvalidateAnOutstandingStepBeforeAnyLaterCallback() {
        val recovery = CaptureConnectionRecovery()
        recovery.park(Step.FIRST, targetKnown = true, enabled = true)
        recovery.requireRetry()
        assertTrue(recovery.active)
        assertNull(recovery.takeOnBind())
        recovery.park(Step.NEXT, targetKnown = true, enabled = true)
        recovery.completed()
        assertFalse(recovery.active)
        assertNull(recovery.takeOnBind())
    }
}
