package app.miraclescroll

import android.graphics.Rect
import app.miraclescroll.importflow.ImportEngine
import app.miraclescroll.importflow.ImportFailure
import app.miraclescroll.util.ImageStitcherOpenCV
import app.miraclescroll.util.StitchResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StitchingPixelsTest {
    private val width = 240
    private val height = 420

    @Test fun shuffledPngsWithDuplicateRecoverEveryDocumentRow() = runBlocking {
        val files = PngFiles()
        try {
            val pages = listOf(173, 361, 0, 173).map { offset ->
                raster(width, height) { x, y -> texture(x, y + offset) }.owned(files::write)
            }
            ImportEngine.assemble(testApp, pages) {}.owned {
                assertRaster("import", it, width, height + 361, ::texture)
            }
        } finally {
            files.delete()
        }
    }

    @Test fun duplicateOnlyImportCannotInventAScroll() = runBlocking {
        val files = PngFiles()
        try {
            val pages = raster(width, height, ::texture).owned { listOf(files.write(it), files.write(it)) }
            try {
                ImportEngine.assemble(testApp, pages) {}.recycle()
                fail("Identical images must be rejected")
            } catch (failure: ImportFailure) {
                assertNull(failure.pair)
            }
        } finally {
            files.delete()
        }
    }

    @Test fun fixedBarsShortFinalStepAndRejectedFramesPreserveTheNativeJoin() = runBlocking {
        val stitcher = ImageStitcherOpenCV(testApp, allowDiagnosticFrames = false)
        val body = Rect(0, 38, width, height - 42)
        val window = Rect(0, 0, width, height)
        fun page(x: Int, y: Int, shift: Int): Int = when {
            y < body.top -> texture(x, y)
            y >= body.bottom -> texture(x, y + 2000)
            else -> texture(x, y + shift)
        }
        suspend fun submit(shift: Int, columns: Int = width) =
            raster(columns, height) { x, y -> page(x, y, shift) }.owned { frame ->
                val result = stitcher.addFrame(frame, 170, body, window)
                assertFalse(frame.isRecycled)
                result
            }

        try {
            assertEquals(StitchResult.Accepted(0), submit(0))
            assertEquals(StitchResult.Accepted(168), submit(168))
            assertEquals(StitchResult.GeometryChanged, submit(230, width - 1))
            assertEquals(StitchResult.Accepted(137), submit(305))
            assertEquals(StitchResult.Accepted(19), submit(324))
            val info = requireNotNull(stitcher.previewInfo())
            assertEquals(StitchResult.EndReached, submit(324))
            assertEquals(info, stitcher.previewInfo())
            val total = height + 324
            fun expected(x: Int, y: Int) =
                if (y < body.bottom + 324) texture(x, y) else texture(x, y - 324 + 2000)
            requireNotNull(stitcher.getFinalScreenshot()).owned {
                assertRaster("capture", it, width, total, ::expected)
            }
            val join = requireNotNull(info.lastJoinY)
            val top = (join - 40).coerceIn(0, total - 81)
            requireNotNull(stitcher.createJoinPreview(width, 81)).owned { sample ->
                stitcher.reset()
                assertNull(stitcher.previewInfo())
                assertNull(stitcher.getFinalScreenshot())
                assertRaster("join", sample, width, 81) { x, y -> expected(x, top + y) }
            }
        } finally {
            stitcher.reset()
        }
    }
}
