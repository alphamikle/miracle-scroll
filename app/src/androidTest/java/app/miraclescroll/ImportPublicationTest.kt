package app.miraclescroll

import android.graphics.Bitmap
import androidx.core.content.FileProvider
import app.miraclescroll.importflow.ImportAccess
import app.miraclescroll.importflow.ImportEngine
import app.miraclescroll.importflow.ImportRestricted
import app.miraclescroll.licensing.ImportLimit
import app.miraclescroll.util.ImageSaver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class ImportPublicationTest {
    @Test fun losingPremiumWhileEncodingPreventsPublication() = runBlocking {
        val writer = ImageSaver.galleryPngWriter
        val files = mutableListOf<File>()
        val dir = File(testApp.cacheDir, "shared").apply { mkdirs() }
        var premium = true
        val access = ImportAccess(2, { 7 }, { 200 to 240 }, { premium })
        try {
            val pages = listOf(0, 173).map { offset ->
                val file = File.createTempFile("source-", ".png", dir).also(files::add)
                raster(240, 420) { x, y -> texture(x, y + offset) }.owned { image ->
                    file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                }
                FileProvider.getUriForFile(testApp, "${testApp.packageName}.fileprovider", file)
            }
            ImageSaver.galleryPngWriter = { bitmap, output ->
                writer(bitmap, output).also { premium = false }
            }
            try {
                val published = ImportEngine.create(testApp, pages, false, access) {}
                testApp.contentResolver.delete(published, null, null)
                fail("An over-limit import was published after revocation")
            } catch (error: ImportRestricted) {
                assertEquals(ImportLimit.SCREENSHOT_HEIGHT, error.reason)
                assertEquals(360L, error.maxHeight)
            }
        } finally {
            ImageSaver.galleryPngWriter = writer
            files.forEach { it.delete() }
        }
    }
}
