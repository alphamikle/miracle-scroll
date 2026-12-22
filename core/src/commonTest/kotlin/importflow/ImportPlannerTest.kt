package app.miraclescroll.importflow

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImportPlannerTest {
  private val width = 257
  private val height = 512
  private val header = 68
  private val footer = 32
  private val columns = 64
  private val document = Random(315).nextBytes(columns * 2400)

  private fun sample(top: Int, time: Long = 0L): RecordingSample {
    val bytes = ByteArray(height * columns) { i ->
      when (i / columns) {
        in 0 until header -> 17
        in height - footer until height -> 88
        else -> document[i + top * columns]
      }
    }
    return RecordingSample(time, width, height, bytes)
  }

  // Verify that every output pixel has exactly one source, that each body row
  // is registered to the original document and that neither toolbar repeats.
  private fun checkDrawing(plan: ImportPlan, inputs: List<RecordingSample>, tops: List<Int>) {
    assertEquals(width, plan.width)
    assertEquals(height + tops.max() - tops.min(), plan.height)
    assertTrue(plan.pages.zipWithNext().all { (a, b) -> a.position <= b.position })
    val drawn = BooleanArray(plan.width * plan.height)
    for (page in plan.pages) {
      assertEquals(tops[page.sourceIndex] - tops.min(), page.position)
      assertEquals(inputs[page.sourceIndex].timeUs, page.timeUs)
      for (patch in page.patches) {
        assertTrue(patch.width > 0 && patch.height > 0)
        assertTrue(patch.x >= 0 && patch.x + patch.width <= width)
        assertTrue(patch.sourceY >= 0 && patch.sourceY + patch.height <= height)
        for (dy in 0 until patch.height) {
          val y = patch.destinationY + dy
          val sourceY = patch.sourceY + dy
          assertEquals(y, sourceY + page.position)
          assertEquals(y < header, sourceY < header)
          assertEquals(y >= plan.height - footer, sourceY >= height - footer)
          for (x in patch.x until patch.x + patch.width) {
            val i = y * width + x
            assertTrue(!drawn[i])
            drawn[i] = true
          }
        }
      }
    }
    assertTrue(drawn.all { it })
  }

  @Test fun fastFlicksUseSmallVerifiedOverlapsInBothDirections() {
    val forward = listOf(0, 359, 729, 1082, 1449)
    for (positions in listOf(forward, forward.reversed())) {
      val frames = positions.mapIndexed { i, top -> sample(top, i * 16_667L) }
      checkDrawing(ImportPlanner.recording(frames), frames, positions)
    }
  }

  @Test fun anActualGapCannotBeBridgedByTheFixedBars() {
    val positions = listOf(0, 290, 580, 1030, 1290, 1610)
    val frames = positions.mapIndexed { i, top -> sample(top, i * 16_667L) }
    assertFailsWith<ImportFailure> { ImportPlanner.recording(frames) }
  }

  @Test fun aNarrowOverlapDoesNotNeedToContainACompleteOutputTile() {
    // The two viewports share rows 473..479. The moving range estimator
    // reserves a safety margin on both sides, leaving just a few usable rows.
    val positions = listOf(0, 405)
    val frames = positions.mapIndexed { i, top -> sample(top, i * 33_333L) }
    val views = frames.mapIndexed { i, frame -> RecordingView(frame, positions[i], sourceIndex = i) }
    val mosaic = RecordingMosaic(views)
    val plan = mosaic.plan {}
    val patches = plan.values.flatten()
    assertEquals(width * (height + 405), patches.sumOf { it.width * it.height })
    assertTrue(plan.getValue(0).all { it.y + it.height <= height - footer })
    assertTrue(plan.getValue(33_333).all { it.y - 405 >= header })
  }

  @Test fun recordingStartsInMiddleAndReversesAcrossTheOrigin() {
    val tops = listOf(400, 560, 560, 408, 260, 85, 175, 315)
    val inputs = tops.mapIndexed { i, top -> sample(top, i * 35_007L) }
    val plan = ImportPlanner.recording(inputs)
    assertEquals(5, plan.pages.first().sourceIndex)
    checkDrawing(plan, inputs, tops)
  }

  @Test fun streamingRetainsOriginalIndicesAfterAReversePassBridgesAJump() {
    val tops = listOf(0, 120, 240, 1100, 920, 740, 560, 380, 240)
    val inputs = tops.mapIndexed { i, top -> sample(top, 5_000_000_000L + i * 38_771L) }
    val session = RecordingImport()
    inputs.forEach(session::observe)
    val plan = session.finish()
    checkDrawing(plan, inputs, tops)
    assertEquals(3, plan.pages.last().sourceIndex)
    assertFailsWith<ImportFailure> { session.finish() }
    assertFailsWith<ImportFailure> { session.observe(sample(0, Long.MAX_VALUE)) }
  }

  @Test fun streamingPreservesBandFadesAndSourceTimesAcrossLongHolds() {
    val stops = listOf(0, 110, 238, 345, 462, 576)
    val tops = stops.flatMap { top -> List(if (top == 238) 100 else 5) { top } }
    fun frame(index: Int, top: Int): RecordingSample {
      val luma = ByteArray(height * columns) { i ->
        val y = i / columns
        val row = y + top
        when {
          y !in header until height - footer -> 100
          row % 58 < 32 && document[i + top * columns] > 65 -> 32
          else -> (145 + y / 5).toByte()
        }
      }
      return RecordingSample(index * 44_000L, width, height, luma)
    }
    val session = RecordingImport()
    tops.forEachIndexed { i, top -> session.observe(frame(i, top)) }
    val plan = session.finish()
    val batch = ImportPlanner.recording(tops.mapIndexed(::frame))
    fun patches(result: ImportPlan) = result.pages.flatMap { page ->
      page.patches.map { listOf(page.sourceIndex, it.x, it.sourceY, it.destinationY, it.width, it.height) }
    }
    fun fades(result: ImportPlan) = result.fades.map {
      listOf(it.beforeSourceIndex, it.afterSourceIndex, it.startY, it.endY)
    }
    assertEquals(patches(batch), patches(plan))
    assertEquals(fades(batch), fades(plan))
    assertEquals(height + stops.last(), plan.height)
    assertTrue(plan.fades.isNotEmpty())
    assertEquals(plan.pages.size - 1, plan.fades.size)
    val pages = plan.pages.associateBy { it.sourceIndex }
    for (page in plan.pages) {
      assertEquals(tops[page.sourceIndex], page.position)
      assertEquals(page.sourceIndex * 44_000L, page.timeUs)
    }
    for (fade in plan.fades) {
      val before = pages.getValue(fade.beforeSourceIndex)
      val after = pages.getValue(fade.afterSourceIndex)
      assertTrue(before.position < after.position)
      assertTrue(fade.startY < fade.endY)
      assertTrue((fade.startY until fade.endY).all { it % 58 >= 32 })
      val seam = (fade.startY + fade.endY) / 2
      assertEquals(seam, before.patches.last().let { it.destinationY + it.height })
      assertEquals(seam, after.patches.first().destinationY)
    }
  }

  @Test fun streamingRejectsOutOfOrderTimesAndInvalidatesThePartialPlan() {
    val session = RecordingImport()
    session.observe(sample(0, 100))
    session.observe(sample(150, 200))
    val failure = assertFailsWith<ImportFailure> { session.observe(sample(200, 199)) }
    assertEquals(2, failure.pair)
    assertFailsWith<ImportFailure> { session.finish() }
  }

  @Test fun manualOrderValidatesEachAdjacentJoinWithoutSkippingOrReordering() {
    val tops = listOf(0, 220, 440)
    val inputs = tops.map { sample(it) }
    val plan = ImportPlanner.orderedScreenshots(inputs, manualOrder = true)
    assertEquals(listOf(0, 1, 2), plan.pages.map { it.sourceIndex })
    checkDrawing(plan, inputs, tops)
    val reversed = inputs.reversed()
    assertEquals(listOf(2, 1, 0),
      ImportPlanner.orderedScreenshots(reversed, manualOrder = false).pages.map { it.sourceIndex })
    for (bad in listOf(reversed, listOf(inputs[0], inputs[2], inputs[1]), listOf(inputs[0]) + inputs)) {
      val failure = assertFailsWith<ImportFailure> { ImportPlanner.orderedScreenshots(bad, true) }
      assertEquals(1, failure.pair)
    }
    val missing = assertFailsWith<ImportFailure> { ImportPlanner.orderedScreenshots(inputs + sample(1500), true) }
    assertEquals(3, missing.pair)
  }

  @Test fun screenshotsRecoverAChainAcrossTheAnchorAndDiscardTheLaterDuplicate() {
    val tops = listOf(581, 41, 851, 311, 581)
    val inputs = tops.map { sample(it) }
    val plan = ImportPlanner.screenshots(inputs)
    assertEquals(listOf(1, 3, 0, 2), plan.pages.map { it.sourceIndex })
    checkDrawing(plan, inputs, tops)
  }

  @Test fun shortOverlapOverARepaintedBackgroundExposesTheQuietBlendRegion() {
    fun frame(top: Int): RecordingSample {
      val bytes = sample(top).luma
      for (i in bytes.indices) {
        val y = i / columns
        if (y !in header until height - footer) continue
        val level = if (y + top in 428..448) 94 else (bytes[i].toInt() and 255) * 3 / 4
        bytes[i] = (level + top / 100).toByte()
      }
      return RecordingSample(top.toLong(), width, height, bytes)
    }
    val tops = listOf(330, 0)
    val inputs = tops.map(::frame)
    val plan = ImportPlanner.screenshots(inputs)
    checkDrawing(plan, inputs, tops)
    val fade = plan.fades.single()
    assertEquals(1, fade.beforeSourceIndex)
    assertEquals(0, fade.afterSourceIndex)
    assertTrue(fade.startY >= 428 && fade.startY < fade.endY && fade.endY <= 449)
  }

  @Test fun graphRejectsContradictoryDisplacementsBetweenThreeMatchedPairs() {
    val rows = List(3) { k -> LongArray(height) { (it + k * height).toLong() } }
    // A -> B and B -> C each advance 100, but A -> C advances only 160.
    rows[0].copyInto(rows[1], 20, 120, 150)
    rows[1].copyInto(rows[2], 100, 200, 230)
    rows[0].copyInto(rows[2], 300, 460, 490)
    val sketches = rows.mapIndexed { i, hashes -> ScreenshotSketch(i, hashes, sample(0)) }
    assertFailsWith<ImportFailure> { ScreenshotGraph.resolve(sketches, false, {}, {}) }
  }

  @Test fun calibratedScrollbarAllowsOnlyAnExplicitBreakAcrossMissingRows() {
    val tops = listOf(960, 160, 1280, 0, 1120)
    val sketches = tops.mapIndexed { i, top ->
      val bytes = sample(top).luma
      val thumb = 72 + top / 4
      for (y in 0 until height) {
        if ((y + top) % 80 in 8..32) bytes.fill(90, y * columns, (y + 1) * columns)
        bytes[(y + 1) * columns - 1] = if (y in thumb until thumb + 24) 32 else 120
      }
      val rows = LongArray(height) { y ->
        bytes.copyOfRange(y * columns, (y + 1) * columns).contentHashCode().toLong()
      }
      ScreenshotSketch(i, rows, RecordingSample(0, width, height, bytes))
    }
    assertFailsWith<ImportFailure> { ImportPlanner.screenshots(sketches.map { it.sample }) }
    val order = ScreenshotGraph.resolve(sketches, true, {}, {})
    assertEquals(listOf(3, 1, 0, 4, 2), order.pages.map { it.sourceIndex })
    assertEquals(2, order.gap)
    assertEquals(listOf(72, 112, 312, 352, 392), order.track?.thumbs?.map { it.first })
    assertEquals(listOf(true, false, true, true), order.cuts.map { it.fade > 0 })
  }

  @Test fun invalidInputsFailBeforeDrawing() {
    assertEquals(columns, ImportPlanner.columns)
    assertFailsWith<ImportFailure> { RecordingSample(0, width, height, ByteArray(height)) }
    assertFailsWith<ImportFailure> { ImportPlanner.recording(listOf(sample(0), sample(175))) }
    assertFailsWith<ImportFailure> { ImportPlanner.recording(listOf(sample(0, 1), sample(0, 2))) }
    assertFailsWith<ImportFailure> { ImportPlanner.screenshots(listOf(sample(0), sample(0))) }
    val failure = assertFailsWith<ImportFailure> {
      ImportPlanner.screenshots(listOf(sample(0), sample(0), sample(1200)))
    }
    assertEquals(2, failure.pair)
  }
}
