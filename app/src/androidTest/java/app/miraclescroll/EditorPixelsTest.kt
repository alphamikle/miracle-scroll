package app.miraclescroll

import app.miraclescroll.editor.Cutout
import app.miraclescroll.editor.CutoutGeometry
import app.miraclescroll.editor.LongScreenshotCropView
import app.miraclescroll.editor.withKeptBitmap
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class EditorPixelsTest {
    @Test fun cutoutsUseOriginalPixelsEvenWithADownsampledPreview() {
        val files = PngFiles()
        try {
            val uri = raster(131, 4237, ::texture).owned(files::write)
            val image = requireNotNull(LongScreenshotCropView.Image.decode(File(requireNotNull(uri.path))))
            image.preview.owned { preview ->
                assertTrue(image.previewSample > 1)
                val kept = CutoutGeometry.kept(11, 4229, listOf(
                    Cutout(1, 4100, 4300), Cutout(2, 97, 233), Cutout(3, 80, 131), Cutout(4, 902, 903)
                ))
                val rows = (11 until 80) + (233 until 902) + (903 until 4100)
                assertNull(withKeptBitmap(image, kept, { false }) { fail("Cancelled export") })
                val exported = requireNotNull(withKeptBitmap(image, kept) { output ->
                    assertRaster("editor", output, 131, rows.size) { x, y -> texture(x, rows[y]) }
                    output
                })
                assertTrue(exported.isRecycled)
                assertFalse(preview.isRecycled)
            }
        } finally {
            files.delete()
        }
    }
}
