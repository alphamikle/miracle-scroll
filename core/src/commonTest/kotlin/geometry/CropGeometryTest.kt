package geometry

import app.miraclescroll.editor.CropPlan
import app.miraclescroll.editor.CropRows
import app.miraclescroll.editor.Cutout
import app.miraclescroll.editor.CutoutGeometry
import app.miraclescroll.editor.SnapRows
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CropGeometryTest {
  @Test fun keepsEachUncoveredRowOnce() {
    val random = Random(9031)
    repeat(600) {
      val start = random.nextInt(-4, 70)
      val end = random.nextInt(start, 80)
      val cuts = List(random.nextInt(6)) { id ->
        val first = random.nextInt(-5, 85)
        Cutout(id, first, random.nextInt(first, 90))
      }
      val expected = (maxOf(0, start) until end).filter { y -> cuts.none { y in it.top until it.bottom } }
      val plan = CropPlan(start, end, cuts, 12)
      assertEquals(expected, plan.keptRows.flatMap { it.top until it.bottom })
      assertEquals(expected.size, plan.keptHeight)
      assertEquals(if (expected.isEmpty()) 0L else expected.size + 12L, plan.outputHeight)
    }
  }

  @Test fun mergesTouchingAndOverlappingRangesBeforeExport() {
    val rows = listOf(CropRows(15, 27), CropRows(7, 9), CropRows(2, 8), CropRows(9, 10))
    assertEquals(listOf(CropRows(4, 10), CropRows(15, 20)), CutoutGeometry.union(4, 20, rows))
    assertEquals(Int.MAX_VALUE + 5L, CropPlan(0, Int.MAX_VALUE, emptyList(), 5).outputHeight)
  }

  @Test fun placesInNearestGapAndPreservesLengthDuringDrag() {
    val cut = CutoutGeometry.place(1, 10, 110, 15, listOf(Cutout(0, 35, 55)))
    assertEquals(Cutout(1, 75, 90), cut)
    assertEquals(Cutout(1, 0, 15), cut.movedTo(-5, 110))
    assertEquals(Cutout(1, 95, 110), cut.movedTo(105, 110))
    assertEquals(Cutout(2, 9, 10), CutoutGeometry.place(2, 9, 10, 20, listOf(Cutout(1, 9, 10))))
    assertEquals(9, CutoutGeometry.clampBoundary(Long.MAX_VALUE, true, 3, 10, 30))
    assertEquals(4, CutoutGeometry.clampBoundary(Long.MIN_VALUE, false, 3, 10, 30))
  }

  @Test fun snapSpansStripsAndPrefersUpperRowOnTies() {
    val scan = SnapRows.Scan(16, 12)
    for (color in listOf(0xff0000, 0x00ff00, 0xff0000)) scan.consume(IntArray(64) { color }, 4)
    val rows = scan.finish()
    assertEquals(4, rows.nearest(4, 0.0, 0, 12))
    assertEquals(4, rows.nearest(6, 2.0, 0, 12))
    assertEquals(8, rows.nearest(6, 2.0, 5, 12))
    assertNull(rows.nearest(6, 1.99, 0, 12))
    assertNull(rows.nearest(6, 3.0, 5, 7))
  }

  @Test fun rejectsBusyTextures() {
    val scan = SnapRows.Scan(16, 12)
    scan.consume(IntArray(192) { if (it / 16 % 2 == 0) 0 else -1 }, 12)
    assertNull(scan.finish().nearest(6, 10.0, 0, 12))
  }
}
