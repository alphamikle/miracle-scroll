package app.miraclescroll.editor

import android.widget.Button
import app.miraclescroll.R
import kotlinx.coroutines.flow.StateFlow

internal class CutoutControls(
  private val activity: EditorActivity,
  private val crop: LongScreenshotCropView,
  private val premium: StateFlow<Boolean>,
  private val notice: EditorPremiumNotice
) {
  private val add = activity.findViewById<Button>(R.id.cropAddCutout)
  private var lastLabel: Pair<Boolean, Int>? = null

  init {
    add.setOnClickListener { onAdd() }
  }

  fun update(enabled: Boolean, cutouts: List<Cutout>) {
    val granted = premium.value
    val limit = CutoutGeometry.MAX_CUTOUTS
    add.isEnabled = enabled && (!granted || cutouts.size < limit)
    val key = granted to cutouts.size
    if (lastLabel == key) return
    lastLabel = key
    val label = activity.getString(R.string.crop_cutout_add)
    add.stateDescription = if (granted) activity.getString(R.string.crop_cutout_count_description, cutouts.size, limit)
      else activity.getString(R.string.crop_cutout_premium)
    add.contentDescription = label
    add.text = when {
      !granted -> add.withPremiumLock(label)
      cutouts.isNotEmpty() -> "$label  ${activity.getString(R.string.crop_cutout_count, cutouts.size, limit)}"
      else -> label
    }
  }

  private fun onAdd() {
    if (!notice.canUse(add)) return
    val granted = premium.value
    crop.setCutoutsEnabled(granted)
    if (granted) {
      notice.dismiss()
      crop.addCutout()
    } else {
      notice.explain(add, R.string.crop_cutout_premium_message)
    }
  }
}
