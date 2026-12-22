package app.miraclescroll.importflow

import app.miraclescroll.util.ImageSaver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportCancellationTest {
  private val ready = ImportState()
  private val state = MutableStateFlow(ready)

  private fun start(): ImportAttempt {
    check(!state.value.busy)
    val attempt = ImportAttempt(state)
    state.value = ready.copy(phase = ImportPhase.Creating, progress = .95f, attempt = attempt)
    return attempt
  }

  @Test fun cancellationAtLastCheckPreventsUpdateEvenAfterRetryStarts() {
    val first = start()
    lateinit var retry: ImportAttempt
    assertThrows(CancellationException::class.java) {
      ImageSaver.commitPendingImage(checkActive = {
        assertTrue(first.cancel())
        assertEquals(ready, state.value)
        retry = start()
      }, beginCommit = first::beginCommit) { error("Cancelled attempt reached the provider") }
    }
    first.finish(ready)
    assertSame(retry, state.value.attempt)
    assertEquals(ImportPhase.Creating, state.value.phase)
  }

  @Test fun cancellationDuringUpdateOrBeforeResultDeliveryCannotDiscardSuccess() {
    val attempt = start()
    val published = ImageSaver.commitPendingImage({}, attempt::beginCommit) {
      assertFalse(attempt.cancel())
      assertEquals(ImportPhase.Committing, state.value.phase)
      assertTrue(state.value.busy)
      1
    }
    assertTrue(published)
    assertFalse(attempt.cancel())
    val saved = ready.copy(phase = ImportPhase.Saved)
    attempt.finish(saved)
    assertFalse(attempt.cancel())
    attempt.finish(ready)
    assertSame(saved, state.value)
    assertTrue(state.value.busy)
  }

  @Test fun failedUpdateAllowsRetryOnlyAfterFailureIsDelivered() {
    val attempt = start()
    val published = ImageSaver.commitPendingImage({}, attempt::beginCommit) {
      assertFalse(attempt.cancel())
      0
    }
    assertFalse(published)
    assertFalse(attempt.cancel())
    assertTrue(state.value.busy)
    val failed = ready.copy(error = ImportError(1))
    attempt.finish(failed)
    assertSame(failed, state.value)
    val retry = start()
    attempt.finish(ready)
    assertSame(retry, state.value.attempt)
  }

  @Test fun providerFallbackRechecksAccessWithinSameCommit() {
    val attempt = start()
    val events = mutableListOf<String>()
    val published = ImageSaver.commitPendingImage(
      checkActive = { events.add("check") },
      beginCommit = { events.add("commit"); attempt.beginCommit() }
    ) { includeDate ->
      assertFalse(attempt.cancel())
      events.add(if (includeDate) "dated" else "undated")
      if (includeDate) throw IllegalArgumentException()
      1
    }
    assertTrue(published)
    assertEquals(listOf("check", "commit", "dated", "check", "undated"), events)
  }
}
