package app.miraclescroll.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureProgressTest {
    @Test
    fun captureFailureRetriesAtTheSamePositionAndChargesOnlyTheAcceptedFrame() = runBlocking {
        val progress = CaptureProgress()
        progress.acceptFirstFrame()
        var gestures = 0
        var position = 0
        val captures = mutableListOf<Pair<Int, Int>>()
        val gesture: suspend () -> GestureOutcome = {
            gestures++
            position += 550
            GestureOutcome.COMPLETED
        }
        val capture: suspend (Int) -> FrameDecision = { prediction ->
            captures.add(position to prediction)
            if (captures.size == 1) FrameDecision.RETRY else FrameDecision.ACCEPTED
        }

        assertEquals(1, progress.acceptedFragments)
        assertEquals(GestureOutcome.COMPLETED, progress.prepare(550, gesture))
        assertTrue("advancing must leave the document uncaptured", captures.isEmpty())
        assertEquals(1, progress.acceptedFragments)
        assertEquals(550, progress.pendingDistance)
        assertEquals(FrameDecision.RETRY, progress.capture(capture))
        assertEquals(listOf(550 to 550), captures)
        assertEquals(1, progress.acceptedFragments)
        assertEquals(550, progress.pendingDistance)
        assertFalse(progress.endReached)

        val duplicate = runCatching { progress.prepare(650, gesture) }
        assertTrue(duplicate.exceptionOrNull() is IllegalStateException)
        assertEquals(1, gestures)
        assertEquals(550, progress.pendingDistance)
        assertEquals(FrameDecision.ACCEPTED, progress.capture(capture))
        assertEquals(1, gestures)
        assertEquals(listOf(550 to 550, 550 to 550), captures)
        assertEquals(2, progress.acceptedFragments)
        assertNull(progress.pendingDistance)
        assertFalse(progress.endReached)
    }

    @Test
    fun rejectedGestureLeavesTheOriginalFrameAndAllowsAnotherGesture() = runBlocking {
        val progress = CaptureProgress().apply { acceptFirstFrame() }
        assertEquals(GestureOutcome.REJECTED, progress.prepare(550) { GestureOutcome.REJECTED })
        assertEquals(1, progress.acceptedFragments)
        assertNull(progress.pendingDistance)
        assertFalse(progress.endReached)

        assertEquals(GestureOutcome.COMPLETED, progress.prepare(550) { GestureOutcome.COMPLETED })
        assertEquals(FrameDecision.ACCEPTED, progress.capture { FrameDecision.ACCEPTED })
        assertEquals(2, progress.acceptedFragments)
    }

    @Test
    fun unchangedRetryAfterInterruptedGestureAllowsAnotherSwipe() = runBlocking {
        val progress = CaptureProgress().apply { acceptFirstFrame() }
        assertEquals(GestureOutcome.INTERRUPTED, progress.prepare(550) { GestureOutcome.INTERRUPTED })
        assertEquals(1, progress.acceptedFragments)
        assertEquals(550, progress.pendingDistance)
        assertFalse(progress.endReached)

        assertEquals(FrameDecision.END_REACHED, progress.capture { prediction ->
            assertEquals(550, prediction)
            FrameDecision.END_REACHED
        })
        assertEquals(1, progress.acceptedFragments)
        assertNull(progress.pendingDistance)
        assertFalse(progress.endReached)

        var newGestures = 0
        assertEquals(GestureOutcome.COMPLETED, progress.prepare(650) {
            newGestures++
            GestureOutcome.COMPLETED
        })
        assertEquals(FrameDecision.END_REACHED, progress.capture { prediction ->
            assertEquals(650, prediction)
            FrameDecision.END_REACHED
        })
        assertEquals(1, newGestures)
        assertEquals(1, progress.acceptedFragments)
        assertNull(progress.pendingDistance)
        assertTrue(progress.endReached)
    }

    @Test
    fun lastPositionCannotFinishUntilItsFrameHasBeenAccepted() = runBlocking {
        val progress = CaptureProgress().apply { acceptFirstFrame() }
        progress.prepare(370) { GestureOutcome.COMPLETED }
        assertThrows(IllegalStateException::class.java) { progress.confirmBottom() }
        repeat(2) {
            assertEquals(FrameDecision.RETRY, progress.capture { distance ->
                assertEquals(370, distance)
                FrameDecision.RETRY
            })
            assertEquals(1, progress.acceptedFragments)
            assertFalse(progress.endReached)
            assertEquals(370, progress.pendingDistance)
        }
        progress.capture { FrameDecision.ACCEPTED }
        progress.confirmBottom()
        assertTrue(progress.endReached)
        assertEquals(2, progress.acceptedFragments)
        assertNull(progress.pendingDistance)
    }

    @Test
    fun captureNeedsAnOutstandingPositionAndCannotReuseAnAcceptedOne() = runBlocking {
        val progress = CaptureProgress().apply { acceptFirstFrame() }
        var requests = 0
        val readFrame: suspend (Int) -> FrameDecision = { requests++; FrameDecision.ACCEPTED }

        assertTrue(runCatching { progress.capture(readFrame) }.exceptionOrNull() is IllegalStateException)
        progress.prepare(550) { GestureOutcome.COMPLETED }
        assertEquals(FrameDecision.ACCEPTED, progress.capture(readFrame))
        assertTrue(runCatching { progress.capture(readFrame) }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, requests)
        assertEquals(2, progress.acceptedFragments)
    }

    @Test
    fun premiumIsAlwaysUnlimitedAndFreeAllowsFiveFrames() {
        assertEquals(5, fragmentLimit(isPremium = false))
        assertNull(fragmentLimit(isPremium = true))
    }
}
