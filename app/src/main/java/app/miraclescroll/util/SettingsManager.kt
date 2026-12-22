package app.miraclescroll.util

import android.content.Context
import android.content.SharedPreferences
import app.miraclescroll.billing.PremiumManager

/**
 * Manager for screenshot settings stored in SharedPreferences.
 * Provides persistent storage for all screenshot capture parameters.
 */
object SettingsManager {
  private const val PREFS_NAME = "screenshot_settings"

  // Keys for settings
  private const val KEY_COUNTDOWN_SECONDS = "countdown_seconds"
  private const val KEY_AUTO_SAVE_SECONDS = "auto_save_seconds"
  private const val KEY_SWIPE_DURATION = "swipe_duration"
  private const val KEY_SETTLE_DELAY = "settle_delay"

  private const val KEY_NOFLING_HOLD_MS = "nofling_hold_ms"
  private const val KEY_NOFLING_MICRO_BACK_PX = "nofling_micro_back_px"
  private const val KEY_NOFLING_MICRO_BACK_MS = "nofling_micro_back_ms"
  private const val KEY_WATERMARK_ENABLED = "watermark_enabled"
  private const val KEY_PRECISE_STITCHING = "precise_stitching"

  private const val KEY_SCROLL_SHIFT_PERCENT = "scroll_shift_percent"
  private const val KEY_SAVE_INTERMEDIATE_IMAGES = "save_intermediate_images"
  private const val KEY_FOOTER_HEIGHT_PERCENT = "footer_height_percent"


  // Default values
  const val DEFAULT_COUNTDOWN_SECONDS = 5
  const val DEFAULT_AUTO_SAVE_SECONDS = 10
  val AUTO_SAVE_RANGE = 5..30
  const val DEFAULT_SWIPE_DURATION = 500L
  const val DEFAULT_NOFLING_HOLD_MS = 100L
  const val DEFAULT_NOFLING_MICRO_BACK_PX = 1
  const val DEFAULT_NOFLING_MICRO_BACK_MS = 30L
  const val DEFAULT_SCROLL_SHIFT_PERCENT = 55
  const val DEFAULT_FOOTER_HEIGHT_PERCENT = 10
  const val MIN_SETTLE_DELAY_MS = 120L
  const val DEFAULT_SETTLE_DELAY = 150L

  private fun getPrefs(context: Context): SharedPreferences {
    return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  /**
   * Get countdown duration before starting screenshot capture (in seconds).
   */
  fun getCountdownSeconds(context: Context): Int {
    if (!PremiumManager.access.canAdjustScroll) return DEFAULT_COUNTDOWN_SECONDS
    return getPrefs(context).getInt(KEY_COUNTDOWN_SECONDS, DEFAULT_COUNTDOWN_SECONDS)
  }

  /**
   * Set countdown duration before starting screenshot capture (in seconds).
   */
  fun setCountdownSeconds(context: Context, seconds: Int) {
    if (!PremiumManager.access.canAdjustScroll) return
    getPrefs(context).edit().putInt(KEY_COUNTDOWN_SECONDS, seconds).apply()
  }

  fun getAutoSaveSeconds(context: Context): Int =
    getPrefs(context).getInt(KEY_AUTO_SAVE_SECONDS, DEFAULT_AUTO_SAVE_SECONDS).coerceIn(AUTO_SAVE_RANGE)

  fun setAutoSaveSeconds(context: Context, seconds: Int) {
    getPrefs(context).edit().putInt(KEY_AUTO_SAVE_SECONDS, seconds.coerceIn(AUTO_SAVE_RANGE)).apply()
  }

  /**
   * Get scroll shift distance as a percentage of the scrollable area.
   */
  fun getScrollShiftPercent(context: Context): Int {
    if (!PremiumManager.access.canAdjustScroll) return DEFAULT_SCROLL_SHIFT_PERCENT
    return getPrefs(context).getInt(KEY_SCROLL_SHIFT_PERCENT, DEFAULT_SCROLL_SHIFT_PERCENT)
  }

  /**
   * Set scroll shift distance as percentage of screen height.
   */
  fun setScrollShiftPercent(context: Context, percent: Int) {
    if (!PremiumManager.access.canAdjustScroll) return
    getPrefs(context).edit().putInt(KEY_SCROLL_SHIFT_PERCENT, percent).apply()
  }

  /**
   * Whether to save intermediate (debug/technical) frames.
   */
  fun getSaveIntermediateImages(context: Context): Boolean {
    return getPrefs(context).getBoolean(KEY_SAVE_INTERMEDIATE_IMAGES, false)
  }

  fun setSaveIntermediateImages(context: Context, enabled: Boolean) {
    getPrefs(context).edit().putBoolean(KEY_SAVE_INTERMEDIATE_IMAGES, enabled).apply()
  }

  /**
   * Maximum percentage of the viewport to check for a fixed footer.
   */
  fun getFooterHeightPercent(context: Context): Int {
    if (!PremiumManager.access.canAdjustScroll) return DEFAULT_FOOTER_HEIGHT_PERCENT
    return getPrefs(context).getInt(KEY_FOOTER_HEIGHT_PERCENT, DEFAULT_FOOTER_HEIGHT_PERCENT)
  }

  fun setFooterHeightPercent(context: Context, percent: Int) {
    if (!PremiumManager.access.canAdjustScroll) return
    getPrefs(context).edit().putInt(KEY_FOOTER_HEIGHT_PERCENT, percent).apply()
  }

  /**
   * Get swipe gesture duration in milliseconds.
   */
  fun getSwipeDuration(context: Context): Long {
    return getPrefs(context).getLong(KEY_SWIPE_DURATION, DEFAULT_SWIPE_DURATION)
  }

  /**
   * Get delay after scroll completes before taking screenshot (in milliseconds).
   */
  fun getSettleDelay(context: Context): Long {
    return getPrefs(context)
      .getLong(KEY_SETTLE_DELAY, DEFAULT_SETTLE_DELAY)
      .coerceAtLeast(MIN_SETTLE_DELAY_MS)
  }

  /**
   * No-fling: get hold duration (ms) at end of swipe before lifting finger.
   */
  fun getNoFlingHoldMs(context: Context): Long {
    return getPrefs(context).getLong(KEY_NOFLING_HOLD_MS, DEFAULT_NOFLING_HOLD_MS)
  }

  /**
   * No-fling: get micro back distance (px) used to kill residual velocity.
   */
  fun getNoFlingMicroBackPx(context: Context): Int {
    return getPrefs(context).getInt(KEY_NOFLING_MICRO_BACK_PX, DEFAULT_NOFLING_MICRO_BACK_PX)
  }

  /**
   * No-fling: get micro back duration (ms).
   */
  fun getNoFlingMicroBackMs(context: Context): Long {
    return getPrefs(context).getLong(KEY_NOFLING_MICRO_BACK_MS, DEFAULT_NOFLING_MICRO_BACK_MS)
  }

  /**
   * No-fling: set micro back duration (ms).
   */
  fun setNoFlingMicroBackMs(context: Context, durationMs: Long) {
    getPrefs(context).edit().putLong(KEY_NOFLING_MICRO_BACK_MS, durationMs).apply()
  }

  fun getWatermarkEnabled(context: Context): Boolean {
    return getPrefs(context).getBoolean(KEY_WATERMARK_ENABLED, PremiumManager.defaultWatermarkEnabled)
  }

  /**
   * Check more overlap evidence when matching frames.
   */
  fun getPreciseStitching(context: Context): Boolean {
    return getPrefs(context).getBoolean(KEY_PRECISE_STITCHING, true)
  }

  fun setPreciseStitching(context: Context, enabled: Boolean) {
    getPrefs(context).edit().putBoolean(KEY_PRECISE_STITCHING, enabled).apply()
  }
}
