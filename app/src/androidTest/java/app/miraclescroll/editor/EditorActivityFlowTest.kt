package app.miraclescroll.editor

import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import app.miraclescroll.PngFiles
import app.miraclescroll.R
import app.miraclescroll.editor.text.CaptureTextStore
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.gallery.GalleryStore
import app.miraclescroll.owned
import app.miraclescroll.testApp
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.ImageSaver
import app.miraclescroll.util.WatermarkStore
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorActivityFlowTest {
  @Test fun chooseNativeCoverColorUndoRedoAndSaveASeparateFlattenedImage() = withEditor { scenario, source ->
    val before = source.readBytes()
    scenario.onActivity { activity ->
      for (label in listOf("Crop", "Select", "Shapes", "Draw", "Annotate", "Redact")) {
        val action = activity.requireControl(label)
        assertTrue("$label must expose an accessible control", action.isFocusable && action.isClickable)
        val density = activity.resources.displayMetrics.density
        val minimum = (48 * density).roundToInt()
        assertTrue("$label touch target is ${action.width} × ${action.height} px, expected at least $minimum px per side",
          action.width >= minimum && action.height >= minimum)
      }
      activity.press("Redact")
      activity.press("Opaque cover")
      activity.press("Style")
      activity.press("Color")
      activity.press("HEX")
      val input = activity.controls().filterIsInstance<EditText>()
        .single { it.isShown && it.contentDescription == "HEX color" }
      input.setText("#223355")
      activity.press("Apply")
      activity.press("Style")
      activity.press("Color")
      assertTrue(activity.requireControl("Recent color #223355").isEnabled)
      activity.press("Close")
    }
    scenario.await { !it.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      val canvas = activity.crop
      val a11y = canvas.createAccessibilityNodeInfo()
      assertEquals("Image editor canvas", a11y.contentDescription.toString())
      assertTrue(a11y.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(240, 360, 380, 430)
      val item = requireNotNull(canvas.editorInteraction?.document?.selected)
      assertEquals(EditorTool.COVER, item.tool)
      assertEquals(0xff223355.toInt(), item.style.color)
      assertEquals(EditorFrame(240f, 360f, 140f, 70f), item.frame)
      activity.press("Undo")
      assertTrue(canvas.editorInteraction?.document?.items.orEmpty().isEmpty())
      activity.press("Redo")
      assertEquals(listOf(item), canvas.editorInteraction?.document?.items)
      assertTrue(activity.findViewById<View>(R.id.btnExportEditor).performClick())
    }
    val result = scenario.result
    val uri = result.resultData?.data
    try {
      assertEquals(Activity.RESULT_OK, result.resultCode)
      assertRasterizedCover(requireNotNull(uri))
      assertArrayEquals("Save should preserve the original source PNG", before, source.readBytes())
    } finally {
      if (uri != null) assertEquals(1, testApp.contentResolver.delete(uri, null, null))
    }
  }

  @Test fun eyedropperSamplesNativeImageAndUpdatesTheNextShapeFill() = withEditor { scenario, _ ->
    scenario.onActivity { activity ->
      activity.press("Shapes")
      activity.press("Rectangle")
      activity.press("Style")
      activity.press("Fill")
      activity.press("Eyedropper")
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(180, 500, 180, 500)
      assertTrue(requireNotNull(canvas.editorInteraction).document.items.isEmpty())
    }
    scenario.await { activity -> activity.crop.editorInteraction?.pickColor == null && !activity.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      val canvas = activity.crop
      canvas.drag(250, 400, 390, 480)
      val item = requireNotNull(canvas.editorInteraction?.document?.selected)
      assertEquals(EditorTool.RECTANGLE, item.tool)
      assertEquals(paper, item.style.fill)
    }
  }

  @Test fun privacyOptionsReportReviewAndOneUndoRemovesTheWholeDetectedBatch() = withEditor { scenario, _ ->
    scenario.onActivity { activity ->
      activity.press("Redact")
      activity.press("Miracle Privacy")
      assertTrue(activity.requireControl("English text only. Automatic detection can miss details.",
        clickable = false).isShown)
      for (level in listOf("Secrets", "Personal Data", "All Text")) {
        assertTrue(activity.requireControl(level).isShown)
      }
      activity.press("Personal Data")
      activity.pressPrivacyMode(opaque = true)
      activity.press("Scan on device")
      assertTrue(activity.requireControl("Miracle Privacy scan progress", clickable = false).isShown)
    }
    scenario.await { activity -> activity.controls().any { it.isShown && (it as? TextView)?.text?.toString() == "Scan again" } }
    scenario.onActivity { activity ->
      val document = requireNotNull(activity.crop.editorInteraction).document
      val detected = document.items
      assertTrue("Expected separate password and email masks", detected.size >= 2)
      assertTrue("Every scan mask retains its native detection for review", detected.all {
        it.tool == EditorTool.COVER && it.detection != null && it.padding == 4
      })
      assertTrue(detected.any { it.frame.top in 78f..129f })
      assertTrue(detected.any { it.frame.top in 165f..220f })
      assertFalse(detected.any { it.frame.top in 240f..305f })
      val addedFeedback = "${detected.size} regions added"
      activity.assertReviewCount(detected.size)
      assertTrue("A completed scan reports its additions", activity.showsReviewFeedback(addedFeedback))
      activity.press("Next region")
      val next = requireNotNull(document.selected)
      assertTrue(next in detected)
      activity.press("Undo")
      assertTrue(document.items.isEmpty())
      activity.assertReviewCount(0)
      assertFalse("Undo clears feedback from the completed scan", activity.showsReviewFeedback(addedFeedback))
      activity.press("Redo")
      assertEquals(detected, document.items)
      activity.assertReviewCount(detected.size)
      assertFalse("Redo does not report a fresh scan", activity.showsReviewFeedback(addedFeedback))

      activity.press("Next region")
      val automatic = requireNotNull(document.selected)
      activity.press("Delete")
      val remaining = detected.filterNot { it.id == automatic.id }
      assertEquals(remaining, document.items)
      activity.assertReviewCount(remaining.size)
      assertFalse("Deletion does not report the pre-deletion additions", activity.showsReviewFeedback(addedFeedback))
      activity.press("Undo")
      assertEquals(detected, document.items)
      activity.press("Redo")
      assertEquals(remaining, document.items)
      activity.assertReviewCount(remaining.size)
      assertFalse("Redo of deletion leaves the old scan feedback cleared", activity.showsReviewFeedback(addedFeedback))
      repeat(remaining.size) {
        activity.press("Next region")
        activity.press("Delete")
      }
      assertTrue("Deleting the last mask leaves no regions to review", document.items.isEmpty())
      activity.assertReviewCount(0)
      assertFalse("Deleting the last mask clears old scan feedback", activity.showsReviewFeedback(addedFeedback))
      repeat(detected.size) { activity.press("Undo") }
      assertEquals(detected, document.items)

      activity.press("Add missed region")
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(360, 410, 460, 460)
      val manual = requireNotNull(document.selected)
      assertEquals(EditorTool.COVER, manual.tool)
      assertEquals(null, manual.detection)
      assertEquals(detected + manual, document.items)
      activity.press("Delete")
      assertEquals(detected, document.items)
    }
  }

  @Test fun rescanReappliesModePaddingAndPixelSizeWithoutDuplicatingTheDetectedBatch() = withEditor { scenario, _ ->
    scenario.onActivity { activity ->
      activity.press("Redact")
      activity.press("Opaque cover")
    }
    scenario.await { !it.crop.isLayoutRequested }
    lateinit var manual: EditorObject
    scenario.onActivity { activity ->
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(350, 460, 450, 520)
      manual = requireNotNull(canvas.editorInteraction?.document?.selected)
      assertEquals(EditorTool.COVER, manual.tool)
      assertEquals(null, manual.detection)
      activity.press("Miracle Privacy")
      activity.press("Personal Data")
      activity.pressPrivacyMode(opaque = false)
      activity.press("Scan on device")
    }
    scenario.awaitPrivacyReview()

    lateinit var initial: List<EditorObject>
    lateinit var nativeRegions: Set<EditorFrame>
    scenario.onActivity { activity ->
      initial = requireNotNull(activity.crop.editorInteraction).document.items
      val masks = initial.filter { it.detection != null }
      nativeRegions = masks.map { requireNotNull(it.detection) }.toSet()
      assertTrue("Password and email produce separate automatic regions", nativeRegions.size >= 2)
      assertScanOptions(initial, manual, nativeRegions, EditorTool.PIXELATE, padding = 4, intensity = 24)
      activity.assertScanReview(added = nativeRegions.size, updated = 0)

      activity.setPrivacySlider("Padding 4 px", "Privacy padding", progress = 10)
      activity.setPrivacySlider("Pixel size 24 px", "Pixel size", progress = 7)
      activity.press("Scan again")
    }
    scenario.awaitPrivacyReview()

    lateinit var resizedPixels: List<EditorObject>
    scenario.onActivity { activity ->
      resizedPixels = requireNotNull(activity.crop.editorInteraction).document.items
      assertScanOptions(resizedPixels, manual, nativeRegions, EditorTool.PIXELATE, padding = 10, intensity = 9)
      assertEquals(initial.map { it.id }, resizedPixels.map { it.id })
      activity.assertScanReview(added = 0, updated = nativeRegions.size)

      activity.pressPrivacyMode(opaque = true)
      activity.setPrivacySlider("Padding 10 px", "Privacy padding", progress = 2)
      activity.press("Scan again")
    }
    scenario.awaitPrivacyReview()

    lateinit var opaque: List<EditorObject>
    scenario.onActivity { activity ->
      val document = requireNotNull(activity.crop.editorInteraction).document
      opaque = document.items
      assertScanOptions(opaque, manual, nativeRegions, EditorTool.COVER, padding = 2)
      assertEquals(initial.map { it.id }, opaque.map { it.id })
      activity.assertScanReview(added = 0, updated = nativeRegions.size)
      activity.pressPrivacyMode(opaque = false)
      activity.press("Scan again")
    }
    scenario.awaitPrivacyReview()
    scenario.onActivity { activity ->
      val document = requireNotNull(activity.crop.editorInteraction).document
      assertEquals("Pixelate rescan never downgrades an existing opaque region", opaque, document.items)
      activity.assertScanReview(added = 0, updated = 0, keptCovers = nativeRegions.size)
      activity.press("Undo")
      assertEquals("One undo restores the whole prior pixelation batch", resizedPixels, document.items)
      activity.press("Undo")
      assertEquals("A second undo restores the first batch", initial, document.items)
      activity.press("Redo")
      assertEquals(resizedPixels, document.items)
      activity.press("Redo")
      assertEquals(opaque, document.items)
    }
  }

  @Test fun allTextScansRenderedCalloutsAndInlineEditsEvenBehindAnExistingCover() = withEditor { scenario, _ ->
    scenario.onActivity { activity ->
      activity.press(R.id.textTool)
      assertTrue(activity.crop.performAccessibilityAction(R.id.cropNative, null))
    }
    scenario.await { it.crop.onTextTap != null && !it.crop.isLayoutRequested }
    scenario.onActivity { it.crop.drag(250, 286, 250, 286) }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { it.press(R.id.textToolConfirm) }
    scenario.await { it.findViewById<InlineTextEditor>(R.id.inlineTextEditor).isShown }

    lateinit var previousInk: Rect
    scenario.onActivity { activity ->
      val input = activity.findViewById<InlineTextEditor>(R.id.inlineTextEditor)
      assertEquals("Welcome to the notes page", input.text.toString().trim())
      previousInk = Rect(requireNotNull(input.template).bounds)
      input.text.replace(0, input.length(), "Daily notes")
      activity.press(R.id.textToolDone)
      activity.press(R.id.textToolCancel)
      activity.press("Annotate")
      activity.press("Callout")
    }
    scenario.await { !it.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(145, 404, 580, 536)
      val field = activity.controls().filterIsInstance<EditText>()
        .single { it.isShown && it.contentDescription == "Annotation text" }
      field.setText("Evening notes")
      activity.press("Apply")
      activity.press("Redact")
      activity.press("Miracle Privacy")
      activity.press("All Text")
      activity.pressPrivacyMode(opaque = false)
      activity.press("Scan on device")
    }
    scenario.awaitPrivacyReview()

    lateinit var calloutMask: EditorObject
    lateinit var inlineMask: EditorObject
    scenario.onActivity { activity ->
      val canvas = activity.crop
      val items = requireNotNull(canvas.editorInteraction).document.items
      val masks = items.filter { it.detection != null }
      calloutMask = masks.single { it.frame.top in 405f..515f && it.frame.left in 145f..580f }
      inlineMask = masks.single { it.frame.top in (previousInk.top - 10f)..(previousInk.bottom - 1f) }
      val edited = requireNotNull(inlineMask.detection)
      assertTrue("Detection should follow the shorter replacement, not the original line",
        edited.width < previousInk.width() * 0.8f)
      assertTrue(edited.rect.intersects(previousInk.left.toFloat(), previousInk.top.toFloat(),
        previousInk.right.toFloat(), previousInk.bottom.toFloat()))
      activity.pressPrivacyMode(opaque = true)
      activity.press("Add missed region")
    }
    scenario.await { !it.crop.isLayoutRequested }

    lateinit var manual: EditorObject
    scenario.onActivity { activity ->
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(135, 392, 590, 547)
      manual = requireNotNull(canvas.editorInteraction?.document?.selected)
      assertEquals(EditorTool.COVER, manual.tool)
      assertEquals(null, manual.detection)
      assertTrue("The cover must hide the entire callout detection",
        manual.frame.rect.contains(requireNotNull(calloutMask.detection).rect))
      activity.press("Scan again")
    }
    scenario.awaitPrivacyReview()
    scenario.onActivity { activity ->
      val items = requireNotNull(activity.crop.editorInteraction).document.items
      assertEquals(manual, items.single { it.id == manual.id })
      for (before in listOf(calloutMask, inlineMask)) {
        val after = items.single { it.id == before.id }
        assertEquals("Rescan must still detect the rendered text", EditorTool.COVER, after.tool)
        assertEquals(before.detection, after.detection)
        assertEquals(1, items.count { it.detection == before.detection })
      }
    }
  }

  @Test fun rescanSkipsAMovedDetectionAndKeepsAnUnmatchedPreviousMask() = withEditor { scenario, _ ->
    scenario.onActivity { activity ->
      activity.press("Redact")
      activity.press("Miracle Privacy")
      activity.press("Personal Data")
      activity.pressPrivacyMode(opaque = false)
      activity.press("Scan on device")
    }
    scenario.awaitPrivacyReview()

    lateinit var movedBatch: List<EditorObject>
    lateinit var moved: EditorObject
    scenario.onActivity { activity ->
      val canvas = activity.crop
      val document = requireNotNull(canvas.editorInteraction).document
      val selected = requireNotNull(document.selected)
      val original = requireNotNull(selected.detection)
      assertTrue("Move the password region so Secrets still matches it", original.top in 78f..129f)
      assertTrue("A second automatic mask is needed to check mixed updates", document.items.size >= 2)
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      val center = selected.frame.center
      canvas.drag(center.x.roundToInt(), center.y.roundToInt(), center.x.roundToInt() + 54, center.y.roundToInt())
      moved = requireNotNull(document.selected)
      assertEquals(selected.id, moved.id)
      assertEquals(original, moved.manuallyAdjustedDetection)
      assertEquals(selected.frame.moved(54f, 0f), moved.frame)
      movedBatch = document.items

      activity.pressPrivacyMode(opaque = true)
      activity.setPrivacySlider("Padding 4 px", "Privacy padding", progress = 12)
      activity.press("Scan again")
    }
    scenario.awaitPrivacyReview()

    lateinit var afterOpaque: List<EditorObject>
    scenario.onActivity { activity ->
      val document = requireNotNull(activity.crop.editorInteraction).document
      afterOpaque = document.items
      assertEquals(movedBatch.map { it.id }, afterOpaque.map { it.id })
      assertEquals(moved, afterOpaque.single { it.id == moved.id })
      assertTrue(afterOpaque.filterNot { it.id == moved.id }.all { it.tool == EditorTool.COVER && it.padding == 12 })
      activity.assertScanReview(added = 0, updated = afterOpaque.size - 1)

      activity.press("Secrets")
      activity.press("Scan again")
    }
    scenario.awaitPrivacyReview()
    scenario.onActivity { activity ->
      val document = requireNotNull(activity.crop.editorInteraction).document
      assertEquals("A lower-level rescan preserves the manual adjustment and unmatched matches", afterOpaque, document.items)
      activity.assertScanReview(added = 0, updated = 0)
      activity.press("Undo")
      assertEquals("A no-op scan does not create a history step", movedBatch, document.items)
      activity.press("Redo")
      assertEquals(afterOpaque, document.items)
    }
  }

  private fun EditorActivity.assertReviewCount(count: Int) {
    val summary = when (count) {
      0 -> "No privacy regions in this edit."
      1 -> "1 privacy region in this edit."
      else -> "$count privacy regions in this edit."
    }
    assertTrue("Privacy review should show $count current regions", showsReviewFeedback(summary))
  }

  private fun EditorActivity.showsReviewFeedback(fragment: String): Boolean =
    controls().filterIsInstance<TextView>().any { it.isShown && it.text.contains(fragment) }

  private fun EditorActivity.assertScanReview(added: Int, updated: Int, keptCovers: Int = 0) {
    val state = ViewModelProvider(this)[CropEditorSession::class.java].editor.scan.value
    require(state is EditorScanStatus.Review) { "Expected the completed scan review" }
    assertEquals(added, state.added)
    assertEquals(updated, state.updated)
    assertEquals(keptCovers, state.keptCovers)
  }

  private fun EditorActivity.pressPrivacyMode(opaque: Boolean) {
    press(if (opaque) "Opaque mode" else "Pixelate mode")
    assertEquals(opaque, requireControl("Opaque mode").isSelected)
    assertEquals(!opaque, requireControl("Pixelate mode").isSelected)
  }

  private fun ActivityScenario<EditorActivity>.awaitPrivacyReview() = await { activity ->
    activity.controls().any { it.isShown && (it as? TextView)?.text?.toString() == "Scan again" }
  }

  private fun EditorActivity.setPrivacySlider(button: String, label: String, progress: Int) {
    press(button)
    val slider = controls().filterIsInstance<SeekBar>()
      .single { it.isShown && it.contentDescription == label }
    slider.progress = progress
    press("Apply")
  }

  private fun assertScanOptions(
    items: List<EditorObject>, manual: EditorObject, detections: Set<EditorFrame>,
    tool: EditorTool, padding: Int, intensity: Int? = null
  ) {
    assertEquals(listOf(manual), items.filter { it.detection == null })
    val masks = items.filter { it.detection != null }
    assertEquals("Rescanning must not duplicate automatic regions", detections.size, masks.size)
    assertEquals(detections, masks.map { requireNotNull(it.detection) }.toSet())
    for (mask in masks) {
      val raw = requireNotNull(mask.detection)
      val left = (raw.left - padding).coerceAtLeast(0f)
      val top = (raw.top - padding).coerceAtLeast(0f)
      val right = (raw.right + padding).coerceAtMost(780f)
      val bottom = (raw.bottom + padding).coerceAtMost(680f)
      assertEquals(tool, mask.tool)
      assertEquals(padding, mask.padding)
      assertEquals(EditorFrame(left, top, right - left, bottom - top), mask.frame)
      if (intensity != null) assertEquals(intensity, mask.style.intensity)
    }
  }

  @Test fun mixedHistoryTraversesCropCutoutShapeInlineTextAndScanInBothDirections() = withEditor { scenario, _ ->
    scenario.onActivity { activity ->
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropTop, null))
      assertTrue(canvas.performAccessibilityAction(R.id.cropIncrease, null))
      assertEquals(1, requireNotNull(canvas.selection).top)
      activity.press("Shapes")
      activity.press("Rectangle")
    }
    scenario.await { !it.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      assertTrue(activity.crop.performAccessibilityAction(R.id.cropNative, null))
      activity.crop.drag(225, 430, 370, 500)
      activity.press("Crop")
      activity.press(R.id.textTool)
    }
    scenario.await { it.crop.onTextTap != null && !it.crop.isLayoutRequested }
    scenario.onActivity { it.crop.drag(250, 286, 250, 286) }
    scenario.await { it.findViewById<View>(R.id.textToolConfirm).isShown }
    scenario.onActivity { it.press(R.id.textToolConfirm) }
    scenario.await { it.findViewById<InlineTextEditor>(R.id.inlineTextEditor).isShown }
    scenario.onActivity { activity ->
      val input = activity.findViewById<InlineTextEditor>(R.id.inlineTextEditor)
      assertEquals("Welcome to the notes page", input.text.toString().trim())
      input.text.replace(0, input.length(), "Updated notes")
      activity.press(R.id.textToolDone)
      activity.press(R.id.textToolCancel)
      activity.press("Redact")
      activity.press("Miracle Privacy")
      activity.press("Personal Data")
      activity.press("Scan on device")
    }
    scenario.await { activity -> activity.controls().any {
      it.isShown && (it as? TextView)?.text?.toString() == "Scan again"
    } }
    lateinit var masks: List<EditorObject>
    lateinit var cutouts: List<Cutout>
    scenario.onActivity { activity ->
      val document = requireNotNull(activity.crop.editorInteraction).document
      masks = document.items.filter { it.tool.isRegion }
      assertTrue("The scan creates a batch with multiple regions", masks.size >= 2)
      activity.press("Crop")
      activity.press(R.id.cropAddCutout)
      cutouts = activity.crop.cutouts
      assertEquals(1, cutouts.size)
      activity.press(R.id.textTool)
    }
    scenario.await { it.crop.onTextTap != null && !it.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      val session = ViewModelProvider(activity)[CropEditorSession::class.java]
      val canvas = activity.crop
      val shape = session.editor.objects.items.single { !it.tool.isRegion }
      fun state(top: Int, cuts: List<Cutout>, objects: List<EditorObject>, text: List<String>) {
        assertEquals(top, requireNotNull(canvas.selection).top)
        assertEquals(cuts, canvas.cutouts)
        assertEquals(objects, session.editor.objects.items)
        assertEquals(text, session.document.edits.map { it.text })
        assertTrue("Undo and redo keep inline Text in the foreground", canvas.onTextTap != null)
      }

      val changedText = listOf("Updated notes")
      state(1, cutouts, listOf(shape) + masks, changedText)
      activity.press(R.id.textToolUndo)
      state(1, emptyList(), listOf(shape) + masks, changedText)
      activity.press(R.id.textToolUndo)
      state(1, emptyList(), listOf(shape), changedText)
      activity.press(R.id.textToolUndo)
      state(1, emptyList(), listOf(shape), emptyList())
      activity.press(R.id.textToolUndo)
      state(1, emptyList(), emptyList(), emptyList())
      activity.press(R.id.textToolUndo)
      state(0, emptyList(), emptyList(), emptyList())
      assertFalse(session.history.canUndo)

      activity.press(R.id.textToolRedo)
      state(1, emptyList(), emptyList(), emptyList())
      activity.press(R.id.textToolRedo)
      state(1, emptyList(), listOf(shape), emptyList())
      activity.press(R.id.textToolRedo)
      state(1, emptyList(), listOf(shape), changedText)
      activity.press(R.id.textToolRedo)
      state(1, emptyList(), listOf(shape) + masks, changedText)
      activity.press(R.id.textToolRedo)
      state(1, cutouts, listOf(shape) + masks, changedText)
      assertFalse(session.history.canRedo)

      activity.press(R.id.textToolUndo)
      activity.press(R.id.textToolUndo)
      activity.press(R.id.textToolCancel)
      activity.press("Shapes")
      activity.press("Circle")
    }
    scenario.await { !it.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      val session = ViewModelProvider(activity)[CropEditorSession::class.java]
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(470, 450, 550, 515)
      assertFalse("A new branch clears the old scan and cutout redo steps", session.history.canRedo)
      assertEquals(EditorGroup.SHAPES, session.editor.group)
      assertEquals(EditorTool.CIRCLE, canvas.editorInteraction?.tool)
      assertEquals(listOf(EditorTool.RECTANGLE, EditorTool.CIRCLE), session.editor.objects.items.map { it.tool })
      assertEquals(listOf("Updated notes"), session.document.edits.map { it.text })
      assertTrue(canvas.cutouts.isEmpty())
      activity.press("Undo")
      assertEquals(listOf(EditorTool.RECTANGLE), session.editor.objects.items.map { it.tool })
      activity.press("Redo")
      assertEquals(listOf(EditorTool.RECTANGLE, EditorTool.CIRCLE), session.editor.objects.items.map { it.tool })
      assertEquals(EditorTool.CIRCLE, canvas.editorInteraction?.tool)
      assertFalse(session.history.canRedo)
    }
  }

  @Test fun galleryPrivacySaveKeepsOriginalAndDoesNotAttachOriginalTextOrACopy() = withSource { source ->
    val resolver = testApp.contentResolver
    val original = requireNotNull(ImageSaver.publishPng(testApp, 780, 680, {}, {}) { out ->
      source.inputStream().use { it.copyTo(out) }
      true
    }).uri
    var output: Uri? = null
    try {
      val expected = source.readBytes()
      CaptureTextStore.save(testApp, original, 780, 680, sourceRegions())
      assertTrue("Fixture must have a readable OCR sidecar",
        CaptureTextStore.read(testApp, source, original, 780, 680).isNotEmpty())
      val sourceSidecar = gallerySidecar(original)
      val sidecarBefore = sourceSidecar.readBytes()
      val retainedBefore = retainedEditorFiles()
      val editorCache = File(testApp.cacheDir, "editor")
      val previousCopies = editorCache.list().orEmpty().filter { it.startsWith("gallery-") }.toSet()

      val gallery = GalleryStore(testApp)
      val visibleBefore = gallery.load().mapTo(HashSet()) { it.uri }
      launchEditor(EditorActivity.fromGallery(testApp, original), forResult = false) { scenario ->
        savePasswordCover(scenario)
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (output == null && SystemClock.uptimeMillis() < deadline) {
          val additions = gallery.load().filter { it.uri !in visibleBefore }
          assertTrue("Only one new gallery record should be published", additions.size <= 1)
          output = additions.singleOrNull()?.uri
          if (output == null) SystemClock.sleep(50)
        }
        while (scenario.state != Lifecycle.State.DESTROYED && SystemClock.uptimeMillis() < deadline) {
          SystemClock.sleep(50)
        }
        assertEquals("The editor finishes after Save", Lifecycle.State.DESTROYED, scenario.state)
      }
      val saved = requireNotNull(output)
      assertFalse("A gallery privacy save must create a new item", saved == original)
      assertPasswordCover(saved, 680, 0)
      assertFalse("The privacy export must not attach original OCR metadata", gallerySidecar(saved).exists())
      assertArrayEquals("The existing gallery item remains byte-for-byte unchanged", expected,
        requireNotNull(resolver.openInputStream(original)).use { it.readBytes() })
      assertArrayEquals("Only the original item retains its original text sidecar",
        sidecarBefore, sourceSidecar.readBytes())
      assertEquals("The export must not stash an unredacted original", retainedBefore, retainedEditorFiles())
      assertEquals("The editor's temporary gallery copy must be closed and removed", previousCopies,
        editorCache.list().orEmpty().filter { it.startsWith("gallery-") }.toSet())
    } finally {
      output?.let(::deletePublished)
      deletePublished(original)
    }
  }

  @Test fun temporaryCapturePrivacySaveRemovesRecoveryFileAndSourceTextLikeBaseline() = withSource { source ->
    val editorCache = File(testApp.cacheDir, "editor").apply { mkdirs() }
    val handoff = File.createTempFile("editable_", ".png", editorCache)
    val draft = requireNotNull(EditorCaptureSource.fromHandoff(testApp, handoff))
    val archived = File(draft.retained.parentFile, "originals/${draft.retained.name}")
    val temporaryText = File(editorCache, "capture-text/${handoff.name}.bin")
    var output: Uri? = null
    try {
      source.copyTo(handoff, overwrite = true)
      CaptureTextStore.save(testApp, handoff, 780, 680, sourceRegions())
      val intent = draft.prepareEditorIntent(testApp, focusRow = 125, focusColumn = 330)
      assertTrue("Fixture must reproduce the live handoff and retained recovery file",
        handoff.isFile && draft.retained.isFile && temporaryText.isFile)
      assertTrue(CaptureTextStore.read(testApp, draft.retained, null, 780, 680).isNotEmpty())
      val watermark = CaptureWatermark.plan(780, WatermarkStore.current(testApp))

      launchEditor(intent) { scenario ->
        savePasswordCover(scenario)
        val result = scenario.result
        output = result.resultData?.data
        assertEquals(Activity.RESULT_OK, result.resultCode)
      }
      val saved = requireNotNull(output)
      assertPasswordCover(saved, 680 + watermark.extra, watermark.above)
      assertFalse("No OCR sidecar on the exported capture", gallerySidecar(saved).exists())
      assertTrue("Successful save must remove handoff, recovery, OCR, and any hidden original archive",
        listOf(handoff, draft.retained, temporaryText, archived).none { it.exists() })
    } finally {
      output?.let(::deletePublished)
      draft.remove()
      archived.delete()
    }
  }

  private fun sourceRegions() = listOf(TextRegion("Password: RiverPebble47", Rect(67, 80, 605, 128)))

  private fun gallerySidecar(uri: Uri) =
    File(testApp.noBackupFilesDir, "capture-text/${ContentUris.parseId(uri)}.bin")

  private fun retainedEditorFiles(): Set<String> =
    EditorCaptureSource.directory(testApp).walkTopDown().filter { it.isFile }.map { it.path }.toSet()

  private fun deletePublished(uri: Uri) {
    CaptureTextStore.remove(testApp, uri)
    assertEquals(1, testApp.contentResolver.delete(uri, null, null))
  }

  private fun savePasswordCover(scenario: ActivityScenario<EditorActivity>) {
    scenario.onActivity { activity ->
      activity.press("Redact")
      activity.press("Opaque cover")
    }
    scenario.await { !it.crop.isLayoutRequested }
    scenario.onActivity { activity ->
      val canvas = activity.crop
      assertTrue(canvas.performAccessibilityAction(R.id.cropNative, null))
      canvas.drag(60, 74, 650, 137)
      val cover = requireNotNull(canvas.editorInteraction?.document?.selected)
      assertEquals(EditorFrame(60f, 74f, 590f, 63f), cover.frame)
      assertEquals(EditorTool.COVER, cover.tool)
      val save = activity.findViewById<View>(R.id.btnExportEditor)
      assertTrue(save.isEnabled && save.performClick())
    }
  }

  private fun assertPasswordCover(uri: Uri, height: Int, top: Int) {
    val bitmap = testApp.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
    requireNotNull(bitmap).owned {
      assertEquals(780, it.width)
      assertEquals(height, it.height)
      assertEquals(Color.BLACK, it.getPixel(60, 74 + top))
      assertEquals(Color.BLACK, it.getPixel(649, 136 + top))
      assertEquals(paper, it.getPixel(59, 74 + top))
      assertEquals(paper, it.getPixel(650, 136 + top))
      assertEquals(paper, it.getPixel(60, 137 + top))
    }
  }

  private val EditorActivity.crop get() = findViewById<LongScreenshotCropView>(R.id.cropImageView)

  private fun withEditor(test: (ActivityScenario<EditorActivity>, File) -> Unit) = withSource { source ->
    val intent = EditorActivity.createIntent(testApp, source, false, 340, 390)
    launchEditor(intent) { test(it, source) }
  }

  private fun withSource(test: (File) -> Unit) {
    val files = PngFiles()
    try {
      val source = Bitmap.createBitmap(780, 680, Bitmap.Config.ARGB_8888).owned { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.drawColor(paper)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = Color.BLACK
          textSize = 42f
        }
        canvas.drawText("Password: RiverPebble47", 70f, 122f, paint)
        canvas.drawText("Email: robin@example.com", 70f, 212f, paint)
        canvas.drawText("Welcome to the notes page", 70f, 302f, paint)
        File(requireNotNull(files.write(bitmap).path))
      }
      test(source)
    } finally {
      files.delete()
    }
  }

  private fun launchEditor(intent: Intent, forResult: Boolean = true, test: (ActivityScenario<EditorActivity>) -> Unit) {
    val launched = if (forResult) ActivityScenario.launchActivityForResult<EditorActivity>(intent)
      else ActivityScenario.launch<EditorActivity>(intent)
    launched.use { scenario ->
      scenario.await {
        it.crop.isEnabled && it.crop.isLaidOut && !it.crop.isLayoutRequested &&
          it.findViewById<View>(R.id.editorObjectTools).isShown
      }
      test(scenario)
    }
  }

  private fun assertRasterizedCover(uri: Uri) {
    val bitmap = testApp.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
    requireNotNull(bitmap).owned {
      assertEquals(780, it.width)
      assertEquals(680, it.height)
      assertEquals(0xff223355.toInt(), it.getPixel(240, 360))
      assertEquals(0xff223355.toInt(), it.getPixel(379, 429))
      assertEquals(paper, it.getPixel(239, 360))
      assertEquals(paper, it.getPixel(380, 429))
      assertEquals(paper, it.getPixel(240, 430))
    }
  }

  private fun ActivityScenario<EditorActivity>.await(condition: (EditorActivity) -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 60_000
    while (SystemClock.uptimeMillis() < deadline) {
      var ready = false
      onActivity { ready = condition(it) }
      if (ready) return
      SystemClock.sleep(50)
    }
    throw AssertionError("The editor did not reach the required state in time")
  }

  private fun EditorActivity.controls(): Sequence<View> {
    fun children(view: View): Sequence<View> = sequence {
      yield(view)
      if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(children(view.getChildAt(index)))
    }
    return children(window.decorView)
  }

  private fun EditorActivity.requireControl(label: String, clickable: Boolean = true): View =
    requireNotNull(controls().firstOrNull { view ->
      view.isShown && (!clickable || view.isClickable) &&
        ((view as? TextView)?.text?.toString() == label || view.contentDescription?.toString() == label)
    }) { "Missing visible editor control '$label'" }

  private fun EditorActivity.press(id: Int) {
    val control = findViewById<View>(id)
    assertTrue(resources.getResourceEntryName(id), control.isShown && control.isEnabled && control.performClick())
  }

  private fun EditorActivity.press(label: String) {
    val control = requireControl(label)
    control.requestRectangleOnScreen(Rect(0, 0, control.width, control.height), true)
    assertTrue(label, control.isEnabled && control.performClick())
  }

  private fun LongScreenshotCropView.drag(x: Int, y: Int, toX: Int, toY: Int) {
    val state = requireNotNull(saveCropState())
    assertEquals(1.0, state.getDouble("scale"), 0.0)
    val left = (width / 2.0 - state.getDouble("x")).roundToInt()
    val top = (height / 2.0 - state.getDouble("y")).roundToInt()
    val time = SystemClock.uptimeMillis()
    fun send(action: Int, atX: Int, atY: Int) {
      val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action,
        (left + atX).toFloat(), (top + atY).toFloat(), 0)
      try { assertTrue(dispatchTouchEvent(event)) } finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN, x, y)
    send(MotionEvent.ACTION_MOVE, toX, toY)
    send(MotionEvent.ACTION_UP, toX, toY)
  }

  private companion object {
    val paper = Color.rgb(204, 227, 245)
  }
}
