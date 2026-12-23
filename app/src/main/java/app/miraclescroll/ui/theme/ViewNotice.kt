package app.miraclescroll.ui.theme

import android.view.View
import app.miraclescroll.R
import com.google.android.material.snackbar.Snackbar

/** Match the Compose notices while preserving the native Snackbar action and lifecycle. */
internal fun View.notice(message: CharSequence, duration: Int = 4000): Snackbar =
  Snackbar.make(this, message, duration).apply {
    setTextColor(context.getColor(R.color.palette_text))
    setActionTextColor(context.getColor(R.color.palette_ink))
    setTextMaxLines(4)
    view.setBackgroundResource(R.drawable.notice_surface)
  }
