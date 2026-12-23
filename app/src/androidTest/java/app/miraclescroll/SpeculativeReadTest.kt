package app.miraclescroll

import app.miraclescroll.importflow.readSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SpeculativeReadTest {
  @Test fun cancelledProviderKeepsOnlyItsOwnSlotUntilItPhysicallyReturns() = runBlocking {
    val entered = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    val release = CountDownLatch(1)
    val exited = CountDownLatch(1)
    val extraReads = AtomicInteger()
    val first = launch(start = CoroutineStart.UNDISPATCHED) {
      readSource(speculative = true) { signal ->
        signal.setOnCancelListener { cancelled.countDown() }
        entered.countDown()
        try {
          // Simulate a native provider that ignores both cancellation mechanisms.
          while (true) {
            try {
              release.await()
              break
            } catch (_: InterruptedException) {
              continue
            }
          }
        } finally {
          exited.countDown()
        }
      }
    }
    try {
      assertTrue("Provider did not start", entered.await(5, TimeUnit.SECONDS))
      withTimeout(5000) { first.cancelAndJoin() }
      assertTrue("Cancellation signal missing", cancelled.await(5, TimeUnit.SECONDS))
      assertEquals(1L, exited.count)

      // A free mandatory pool must admit all four reads before any one returns.
      val started = CountDownLatch(4)
      val finish = CountDownLatch(1)
      val mandatory = List(4) { id ->
        async(start = CoroutineStart.UNDISPATCHED) {
          readSource {
            started.countDown()
            finish.await()
            id
          }
        }
      }
      try {
        assertTrue("Speculation occupied a mandatory slot", started.await(5, TimeUnit.SECONDS))
      } finally {
        finish.countDown()
      }
      assertEquals(listOf(0, 1, 2, 3), withTimeout(5000) { mandatory.awaitAll() })

      // A queued request would time out here. A concurrent one would run its callback.
      withTimeout(5000) {
        repeat(3) {
          try {
            readSource(speculative = true) { extraReads.incrementAndGet() }
            fail("A second speculative read ran while the first was still blocked")
          } catch (_: RejectedExecutionException) {
            // Busy speculative reads must be dropped immediately.
          }
        }
      }
      assertEquals(1L, exited.count)
    } finally {
      release.countDown()
    }

    assertTrue("Provider did not exit", exited.await(5, TimeUnit.SECONDS))
    // The worker still has to return from its callback before accepting a handoff.
    withTimeout(5000) {
      while (true) {
        try {
          assertEquals("fresh", readSource(speculative = true) { "fresh" })
          break
        } catch (_: RejectedExecutionException) {
          delay(10)
        }
      }
    }
    assertEquals("Abandoned reads ran after release", 0, extraReads.get())
  }
}
