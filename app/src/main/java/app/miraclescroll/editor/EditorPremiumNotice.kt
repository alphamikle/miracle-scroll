package app.miraclescroll.editor

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.miraclescroll.R
import app.miraclescroll.billing.CommunityActivity
import kotlinx.coroutines.flow.StateFlow

/** The second tap must refer to the feature currently described on screen. */
internal class EditorPremiumNotice(
  private val activity: EditorActivity,
  private val premium: StateFlow<Boolean>
) : DefaultLifecycleObserver {
  private val notice = activity.findViewById<View>(R.id.cropPremiumNotice)
  private val message = activity.findViewById<TextView>(R.id.cropPremiumMessage)
  private val action = activity.findViewById<View>(R.id.cropPremiumAction)
  private val bounds = Rect()
  private val hideNotice = Runnable { dismiss() }
  private var source: Button? = null
  private var noticeUntil = 0L
  private var openingPremium = false

  init {
    notice.setOnClickListener { openPremium() }
    action.setOnClickListener { openPremium() }
    activity.lifecycle.addObserver(this)
  }

  fun canUse(button: Button) = !openingPremium && button.isEnabled && button.isShown &&
    activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

  fun explain(button: Button, messageId: Int) {
    if (!canUse(button) || premium.value) return
    if (source === button && noticeOnScreen()) {
      openPremium()
      return
    }
    dismiss()
    val accessibility = activity.getSystemService(AccessibilityManager::class.java)
    val timeout = accessibility.getRecommendedTimeoutMillis(3500,
      AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
    source = button
    noticeUntil = SystemClock.uptimeMillis() + timeout
    message.setText(messageId)
    notice.accessibilityPaneTitle = message.text
    action.accessibilityTraversalAfter = button.id
    notice.isVisible = true
    notice.revealGlass()
    notice.postDelayed(hideNotice, timeout)
  }

  fun update() {
    val button = source ?: return
    if (premium.value || !canUse(button)) dismiss()
  }

  private fun noticeOnScreen() = SystemClock.uptimeMillis() < noticeUntil && notice.isShown &&
    notice.windowVisibility == View.VISIBLE && notice.getGlobalVisibleRect(bounds)

  private fun openPremium() {
    val button = source ?: return
    val allowed = noticeOnScreen() && canUse(button) && !premium.value
    dismiss()
    if (!allowed) return
    openingPremium = true
    activity.startActivity(Intent(activity, CommunityActivity::class.java))
  }

  fun dismiss() {
    val button = source ?: return
    source = null
    noticeUntil = 0L
    notice.removeCallbacks(hideNotice)
    val hadFocus = notice.hasFocus()
    notice.animate().cancel()
    notice.isVisible = false
    if (hadFocus && button.isEnabled) button.requestFocus()
  }

  override fun onPause(owner: LifecycleOwner) = dismiss()
  override fun onResume(owner: LifecycleOwner) { openingPremium = false }
}

internal fun Button.withPremiumLock(label: String): CharSequence =
  SpannableString("$label  ￼").apply {
    val lock = requireNotNull(context.getDrawable(R.drawable.bls_lock)).mutate()
    val size = (textSize * .94f).toInt()
    lock.setBounds(0, 0, size, size)
    lock.setTint(context.getColor(R.color.editor_accent_ink))
    lock.alpha = 185
    setSpan(ImageSpan(lock, ImageSpan.ALIGN_CENTER), length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
  }
