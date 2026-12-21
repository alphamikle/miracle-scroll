package app.miraclescroll.editor

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import app.miraclescroll.R

internal fun EditorActivity.installEditorGlass(entering: Boolean) {
  findViewById<View>(R.id.cropRoot).setBackgroundColor(getColor(R.color.palette_page))
  if (entering) {
    findViewById<View>(R.id.editorBar).revealGlass()
    findViewById<View>(R.id.editorTools).revealGlass()
  }
}

internal fun View.revealGlass(duration: Long = 180) {
  animate().cancel()
  if (!ValueAnimator.areAnimatorsEnabled()) {
    alpha = 1f
    return
  }
  alpha = 0.35f
  animate().alpha(1f).setDuration(duration).setInterpolator(DecelerateInterpolator()).start()
}
