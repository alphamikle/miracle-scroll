package app.miraclescroll.editor

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class CutoutGeometryTest {
    @Test
    fun noCutoutsPreserveTheWholeOuterIntervalIncludingOneRow() {
        assertEquals(listOf(CropRows(4, 19)), CutoutGeometry.kept(4, 19, emptyList()))
        assertEquals(listOf(CropRows(4, 5)), CutoutGeometry.kept(4, 5, emptyList()))
        assertEquals(1, CropRows(4, 5).height)
    }

    @Test
    fun aSingleNativeRowIsRemovedExactlyOnce() {
        val cut = Cutout(4, 8, 9)
        assertEquals(listOf(CropRows(4, 8), CropRows(9, 19)), CutoutGeometry.kept(4, 19, listOf(cut)))
    }

    @Test
    fun fiveDisjointCutoutsInSlotOrderKeepEverySeamInImageOrder() {
        assertEquals(5, CutoutGeometry.MAX_CUTOUTS)
        val cuts = listOf(Cutout(0, 21, 23), Cutout(1, 7, 9), Cutout(2, 27, 28),
            Cutout(3, 10, 13), Cutout(4, 18, 20))
        assertEquals(listOf(CropRows(5, 7), CropRows(9, 10), CropRows(13, 18),
            CropRows(20, 21), CropRows(23, 27), CropRows(28, 29)), CutoutGeometry.kept(5, 29, cuts))
    }

    @Test
    fun clippedOverlapsContainmentAndTouchingKeepTheSameRowsInAnyOrder() {
        val cuts = listOf(Cutout(3, 1, 9), Cutout(0, 7, 15), Cutout(4, 10, 12),
            Cutout(1, 15, 17), Cutout(2, 22, 31))
        val expected = listOf(CropRows(17, 22))
        for (seed in 0 until 32) {
            assertEquals(expected, CutoutGeometry.kept(5, 26, cuts.shuffled(Random(seed))))
        }
        assertEquals(listOf(CropRows(17, 26)), CutoutGeometry.kept(5, 26, cuts.filter { it.id != 2 }))
    }

    @Test
    fun intervalsOutsideTheCropDoNothingAndCompleteCoverageKeepsNothing() {
        assertEquals(listOf(CropRows(11, 15)), CutoutGeometry.kept(11, 15,
            listOf(Cutout(1, 2, 11), Cutout(0, 15, 23))))
        assertEquals(emptyList<CropRows>(), CutoutGeometry.kept(11, 15,
            listOf(Cutout(1, 9, 13), Cutout(4, 13, 20))))
        assertEquals(emptyList<CropRows>(), CutoutGeometry.kept(15, 15, emptyList()))
    }

    @Test
    fun keptRangesMatchIndependentRowMembershipAcrossSmallImages() {
        val random = Random(9031)
        repeat(600) {
            val height = random.nextInt(1, 80)
            val start = random.nextInt(height)
            val end = random.nextInt(start + 1, height + 1)
            val cuts = (0 until random.nextInt(6)).map { id ->
                val first = random.nextInt(height)
                Cutout(id, first, random.nextInt(first + 1, height + 1))
            }
            val kept = CutoutGeometry.kept(start, end, cuts)
            val expected = (start until end).filter { y -> cuts.none { y >= it.top && y < it.bottom } }
            assertEquals("outer=[$start,$end), cuts=$cuts", expected, kept.flatMap { it.top until it.bottom })
            assertEquals(expected.size, kept.sumOf { it.height })
        }
    }
}
