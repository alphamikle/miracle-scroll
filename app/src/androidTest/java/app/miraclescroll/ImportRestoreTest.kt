package app.miraclescroll

import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import app.miraclescroll.importflow.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ImportRestoreTest {
  private val permissionChecks = AtomicInteger()
  private val expiredGrants = object : Application() {
    init { attachBaseContext(testApp) }

    override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
      permissionChecks.incrementAndGet()
      return PackageManager.PERMISSION_DENIED
    }
  }
  private val screenshots = ImportRequest(false, listOf(
    Uri.parse("content://expired/page/2"), Uri.parse("content://expired/page/1")))
  private val recording = ImportRequest(true, listOf(Uri.parse("content://expired/video/3")))
  private val output = Uri.parse("content://media/external/images/media/42")

  @Test fun publishedScreenshotsSurviveRecreationAndLateRecordingShare() =
    checkPublished(screenshots, recording)

  @Test fun publishedRecordingSurvivesRecreationAndLateScreenshotShare() =
    checkPublished(recording, screenshots)

  private fun checkPublished(original: ImportRequest, late: ImportRequest) = runBlocking(Dispatchers.Main) {
    val model = ImportModel(expiredGrants)
    model.restore(original, output)
    val saved = model.state.value
    assertTrue(model.initialized)
    assertEquals(ImportPhase.Saved, saved.phase)
    assertEquals(output, saved.published)
    assertEquals(original.recording, saved.recording)
    assertEquals(original, model.snapshot)
    assertNull(saved.error)
    assertFalse(saved.canCreate)
    assertEquals(1f, saved.conversionProgress, 0f)

    assertFalse(model.receive(late, late.recording))
    model.restore(late, Uri.parse("content://media/external/images/media/99"))
    assertSame(saved, model.state.value)
    assertEquals(original, model.snapshot)
    assertEquals("Revalidated stale source handles", 0, permissionChecks.get())
  }

  @Test fun unpublishedSelectionStillChecksExpiredGrants() = runBlocking(Dispatchers.Main) {
    val model = ImportModel(expiredGrants)
    model.restore(recording, published = null)
    val result = withTimeout(5000) { model.state.first { it.phase == ImportPhase.Ready } }
    assertTrue(permissionChecks.get() > 0)
    assertEquals(R.string.import_invalid, result.error?.message)
    assertNull(result.published)
    assertFalse(result.canCreate)
  }
}
