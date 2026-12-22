package app.miraclescroll.util

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StitchPlannerTest {
  private class Image(
    override val width: Int,
    override val height: Int,
    val color: (Int, Int) -> Int
  ) : PixelBuffer {
    override fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
      require(x >= 0 && y >= 0 && x + width <= this.width && y + height <= this.height)
      for (row in 0 until height) for (column in 0 until width) {
        pixels[offset + row * stride + column] = color(x + column, y + row)
      }
    }
  }

  private fun document(x: Int, y: Int) = 0xff000000.toInt() or (x shl 16) or y

  private fun viewport(offset: Int, header: Int = 0, footer: Int = 0) = Image(64, 240) { x, y ->
    when {
      y < header -> document(x, 5000 + y)
      y >= 240 - footer -> document(x, 6000 + y)
      else -> document(x, offset + y)
    }
  }

  private class Capture {
    var latest: StitchFrame<Image>? = null
    val committed = mutableListOf<Int>()
    var maxRows = Long.MAX_VALUE
    var canStore = true

    fun planner() = StitchPlanner(
      latest, { true }, { 20 }, { _, _, output -> output <= maxRows }, {}
    ) { frame, cut, blend ->
      assertNull(blend)
      if (canStore) {
        latest?.let { old ->
          for (y in old.firstOutputRow until cut) committed.add(old.pixels.getPixel(11, y))
        }
        latest = frame
      }
      canStore
    }

    fun output(): List<Int> {
      val last = assertNotNull(latest)
      return committed + (last.firstOutputRow until last.pixels.height).map { last.pixels.getPixel(11, it) }
    }
  }

  @Test fun joinsThreeFramesWithoutRepeatingFixedChromeOrDroppingDocumentRows() {
    val capture = Capture()
    assertEquals(StitchResult.Accepted(0), capture.planner().plan(viewport(0, 12, 16), 0))
    assertEquals(StitchPreviewInfo(64, 240, null), capture.latest?.previewInfo())
    assertEquals(StitchResult.Accepted(58), capture.planner().plan(viewport(58, 12, 16), 40))
    assertEquals(StitchResult.Accepted(79), capture.planner().plan(viewport(137, 12, 16), 90))
    val expected = (0 until 12).map { document(11, 5000 + it) } +
      (12 until 224 + 137).map { document(11, it) } +
      (224 until 240).map { document(11, 6000 + it) }
    assertEquals(expected, capture.output())
    val info = assertNotNull(capture.latest).previewInfo()
    assertEquals(StitchPreviewInfo(64, 377, capture.committed.size, 31), info)
    assertEquals(24, info.sampleLeft(16))
    assertEquals(StitchResult.EndReached, capture.planner().plan(viewport(137, 12, 16), 90))
    assertEquals(expected, capture.output())
  }

  @Test fun rasterMotionSurvivesSmallColorChangesOnEveryRow() {
    val random = Random(735)
    val texture = IntArray(64 * 320) { 0xff000000.toInt() or random.nextInt(0x1000000) }
    val first = Image(64, 240) { x, y -> texture[y * 64 + x] }
    val next = Image(64, 240) { x, y -> texture[(y + 80) * 64 + x] xor 1 }
    val capture = Capture()
    assertEquals(StitchResult.Accepted(0), capture.planner().plan(first, 0))
    assertEquals(StitchResult.Accepted(80), capture.planner().plan(next, 45))
    val output = capture.output()
    assertEquals(320, output.size)
    for (y in output.indices) {
      val source = texture[y * 64 + 11]
      assertEquals(if (y < capture.committed.size) source else source xor 1, output[y])
    }
  }

  @Test fun resizedViewportReportsOutputGrowthInsteadOfOffset() {
    val capture = Capture()
    val first = viewport(0)
    val next = Image(64, 210) { x, y -> document(x, y + 60) }
    assertEquals(StitchResult.Accepted(0), capture.planner().plan(first, 0, StitchBounds(0, 0, 64, 240)))
    assertEquals(StitchResult.Accepted(30), capture.planner().plan(next, 60, StitchBounds(0, 0, 64, 210)))
    assertEquals((0 until 270).map { document(11, it) }, capture.output())
  }

  @Test fun statusSampleUsesAnOpaqueSnapshotAndClipsToAvailableRows() {
    val image = Image(2, 10, ::document)
    val pixels = IntArray(6) { document(it, 0) }
    val sample = StatusBarSample(2, 3, pixels)
    pixels.fill(0)
    assertTrue(sample.fits(image))
    assertFalse(StatusBarSample(2, 3, pixels).fits(image))
    assertFalse(sample.fits(Image(2, 3, ::document)))
    val result = IntArray(6)
    sample.copyClientRows(result, 2, 2, 5)
    assertContentEquals(intArrayOf(0, 0, document(4, 0), document(5, 0), 0, 0), result)
  }

  @Test fun panelMeasurementRejectsCompetingDisplacementsAndRepeatedRows() {
    val old = LongArray(200) { it.toLong() }
    val body = StitchBody(0, old.size)
    val competing = LongArray(200) { if (it < 80) it + 30L else it + 50L }
    assertNull(PanelOverlap.displacement(old, competing, body) {})
    assertNull(PanelOverlap.displacement(LongArray(200) { it % 5L }, LongArray(200) { (it + 2) % 5L }, body) {})
    assertEquals(0, PanelOverlap.displacement(old, old, body) {})
    assertNull(PanelOverlap.displacement(old, old, StitchBody(0, 95)) {})
  }

  @Test fun knownPanelRejectsConflictingPixelsAndKeepsReferenceForRetry() {
    val capture = Capture()
    val bounds = StitchBounds(0, 16, 64, 224)
    fun append(image: Image) = capture.planner().plan(image, 70, bounds, panelBoundsKnown = true)
    assertEquals(StitchResult.Accepted(0), append(viewport(0)))
    val reference = capture.latest
    val repaint = Image(64, 240) { x, y -> if (x == 4 && y == 99) -1 else document(x, y + 60) }
    assertEquals(StitchResult.Uncertain, append(repaint))
    assertSame(reference, capture.latest)
    assertEquals(StitchResult.Accepted(60), append(viewport(60)))
    assertEquals((0 until 300).map { document(11, it) }, capture.output())
    assertEquals(StitchResult.EndReached, append(viewport(60)))
  }

  @Test fun geometryAndMemoryRejectionsDoNotCommitStrips() {
    val capture = Capture()
    val image = viewport(0)
    val outside = StitchBounds(90, 0, 120, 20)
    assertEquals(StitchResult.GeometryChanged, capture.planner().plan(image, 0, outside) { error("Unexpected read") })
    capture.maxRows = 239
    assertEquals(StitchResult.MemoryLimit, capture.planner().plan(image, 0) { error("Unexpected conversion") })
    assertNull(capture.latest)
    capture.maxRows = 250
    assertEquals(StitchResult.MemoryLimit, capture.planner().plan(image, 0) { null })
    assertEquals(StitchResult.Accepted(0), capture.planner().plan(image, 0))
    val reference = capture.latest
    assertEquals(StitchResult.GeometryChanged, capture.planner().plan(Image(63, 240, ::document), 0))
    assertEquals(StitchResult.GeometryChanged, capture.planner().plan(Image(64, 210, ::document), 0))
    assertEquals(StitchResult.MemoryLimit, capture.planner().plan(viewport(60), 60))
    capture.maxRows = 300
    capture.canStore = false
    assertEquals(StitchResult.MemoryLimit, capture.planner().plan(viewport(60), 60))
    assertSame(reference, capture.latest)
    assertTrue(capture.committed.isEmpty())
    capture.canStore = true
    assertEquals(StitchResult.Accepted(60), capture.planner().plan(viewport(60), 60))
  }

  @Test fun matchingClipsScrollNodeToWindowAndImageAndAnchorsPreviewInsidePane() {
    val capture = Capture()
    val scroll = StitchBounds(30, -6, 90, 221)
    val window = StitchBounds(11, 5, 80, 260)
    val image = viewport(0)
    assertEquals(StitchResult.Accepted(0), capture.planner().plan(image, 0, scroll, window))
    assertEquals(StitchBounds(30, 5, 64, 221), capture.latest?.bounds)
    assertEquals(StitchResult.GeometryChanged, capture.planner().plan(image, 0, scroll, StitchBounds(0, 0, 30, 240)))
    val shifted = Image(64, 240) { x, y -> document(x, if (x < 30) y else y + 48) }
    assertEquals(StitchResult.Accepted(48), capture.planner().plan(shifted, 48, scroll, window))
    val info = assertNotNull(capture.latest).previewInfo()
    assertEquals(46, info.lastJoinX)
    assertEquals(39, info.sampleLeft(16))
  }

  @Test fun rowSignaturesIgnoreGuttersAndCheckCancellationBetweenBlocks() {
    val base = Image(20, 35, ::document)
    val changed = Image(20, 35) { x, y -> if (x !in 2..16 || x == 16 && y == 34) -1 else document(x, y) }
    val a = StitchRows.read(base, 2, 17, 4) {}
    val b = StitchRows.read(changed, 2, 17, 4) {}
    assertEquals(listOf(34), a.whole.indices.filter { a.whole[it] != b.whole[it] })
    for (band in 0..2) assertContentEquals(a.bands[band], b.bands[band])
    assertFalse(a.bands.last().contentEquals(b.bands.last()))
    var checks = 0
    assertFailsWith<IllegalStateException> {
      StitchRows.read(base, 2, 17, 4) { if (++checks == 2) error("Cancelled") }
    }
  }

  @Test fun motionDistinguishesStableLocalAndBroadChangesAndCombinesMasks() {
    val bounds = StitchBounds(-5, 0, 55, 96)
    fun sample(changed: IntRange) = FrameMotion.Sample(Image(48, 96) { x, y ->
      val pixel = if (x % 2 == 0) -1 else 0xff000000.toInt()
      if (y in changed && (x < 16 || changed.count() == 96)) pixel xor 0xffffff else pixel
    }, bounds)
    val base = sample(IntRange.EMPTY)
    assertNull(assertNotNull(base.compare(base)).motion)
    assertNull(base.compare(sample(0..95)))
    val top = assertNotNull(base.compare(sample(10..24))?.motion)
    val bottom = assertNotNull(base.compare(sample(60..79))?.motion)
    assertTrue(top.covers(10, 15))
    assertFalse(top.covers(35, 15))
    assertFalse(top.crosses(70))
    val both = bottom.include(top)
    assertTrue(both.crosses(70))
    assertTrue(both.crosses(15))
    assertFalse(both.crosses(45))
  }

  @Test fun layeredSeamBlendsAllChannelsWithTruncationAndRespectsStripOrigin() {
    val strip = Image(1, 5) { _, _ -> 0xff0000ff.toInt() }
    val next = Image(1, 12) { _, y -> 0x80ff0000.toInt() or (y shl 8) }
    val rows = mutableMapOf<Int, Int>()
    LayeredOverlap.blend(strip, next, LayeredOverlap.Join(4, 8, 11), {}) { y, pixels ->
      rows[y] = pixels.single()
    }
    assertEquals(mapOf(2 to 0xff0000ff.toInt(), 3 to 0xbf7f027f.toInt(), 4 to 0x80ff0600.toInt()), rows)
  }
}
