package app.miraclescroll.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import app.miraclescroll.billing.PremiumManager
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

internal const val DEFAULT_WATERMARK_TEXT = "Made with Miracle Scroll"

internal data class WatermarkContent(
  val text: String = DEFAULT_WATERMARK_TEXT,
  val logo: String? = null
)

internal data class WatermarkProfile(
  val enabled: Boolean = true,
  val showTop: Boolean = true,
  val showBottom: Boolean = true,
  val linked: Boolean = true,
  val top: WatermarkContent = WatermarkContent(),
  val bottom: WatermarkContent = WatermarkContent()
) {
  val active get() = enabled && (showTop || showBottom)
  val topContent get() = top.takeIf { enabled && showTop }
  val bottomContent get() = (if (linked) top else bottom).takeIf { enabled && showBottom }

  companion object {
    val standard = WatermarkProfile()
    val off = WatermarkProfile(enabled = false)
  }
}

/** Keep a bounded, local copy of each logo. No long-lived access to gallery files is needed. */
internal object WatermarkStore {
  private fun prefs(context: Context) = context.getSharedPreferences("watermark_profile", Context.MODE_PRIVATE)

  fun read(context: Context): WatermarkProfile {
    val values = prefs(context).all
    fun content(side: String) = WatermarkContent(
      values["${side}_text"] as? String ?: DEFAULT_WATERMARK_TEXT,
      values["${side}_logo"] as? String
    )
    return WatermarkProfile(
      enabled = values["enabled"] as? Boolean ?: SettingsManager.getWatermarkEnabled(context),
      showTop = values["show_top"] as? Boolean ?: true,
      showBottom = values["show_bottom"] as? Boolean ?: true,
      linked = values["linked"] as? Boolean ?: true,
      top = content("top"), bottom = content("bottom")
    )
  }

  fun current(context: Context): WatermarkProfile =
    if (PremiumManager.access.canCustomizeWatermark) read(context) else WatermarkProfile.standard

  fun save(context: Context, profile: WatermarkProfile): Boolean {
    if (!PremiumManager.access.canCustomizeWatermark) return false
    return prefs(context).edit()
      .putBoolean("enabled", profile.enabled)
      .putBoolean("show_top", profile.showTop)
      .putBoolean("show_bottom", profile.showBottom)
      .putBoolean("linked", profile.linked)
      .putString("top_text", profile.top.text)
      .putString("top_logo", profile.top.logo)
      .putString("bottom_text", profile.bottom.text)
      .putString("bottom_logo", profile.bottom.logo)
      .commit()
  }

  fun importLogo(context: Context, uri: Uri): String {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val logo = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
      val ratio = minOf(1.0, 256.0 / maxOf(info.size.width, info.size.height))
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      decoder.setTargetSize(maxOf(1, (info.size.width * ratio).roundToInt()),
        maxOf(1, (info.size.height * ratio).roundToInt()))
    }
    return try {
      val stream = ByteArrayOutputStream()
      check(logo.compress(Bitmap.CompressFormat.PNG, 100, stream))
      Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    } finally {
      logo.recycle()
    }
  }

  fun decodeLogo(encoded: String): Bitmap? = try {
    val bytes = Base64.decode(encoded, Base64.NO_WRAP)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
  } catch (_: IllegalArgumentException) {
    null
  }
}
