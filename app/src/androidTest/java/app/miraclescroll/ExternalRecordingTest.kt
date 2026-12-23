package app.miraclescroll

import androidx.core.content.FileProvider
import app.miraclescroll.importflow.ImportAccess
import app.miraclescroll.importflow.ImportEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class ExternalRecordingTest {
    // Opt in on an isolated installation by staging cache/shared/ScrollFixture/input.mp4.
    @Test fun exportExternalRecording() {
        val context = testApp
        val folder = File(context.cacheDir, "shared/ScrollFixture")
        val video = File(folder, "input.mp4")
        assumeTrue("No isolated external recording supplied",
            context.packageName.endsWith(".portcheck") && video.isFile)
        val source = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", video)
        val access = ImportAccess(0, { null }, { null }, { true })
        val result = runBlocking(Dispatchers.IO) {
            ImportEngine.create(context, listOf(source), recording = true, access = access,
                beginCommit = {}) {}
        }
        try {
            val output = File.createTempFile("output-", ".png", folder)
            checkNotNull(context.contentResolver.openInputStream(result)).use { input ->
                output.outputStream().use { input.copyTo(it) }
            }
        } finally {
            assertEquals(1, context.contentResolver.delete(result, null, null))
        }
    }
}
