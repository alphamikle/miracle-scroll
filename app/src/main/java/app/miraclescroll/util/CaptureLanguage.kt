package app.miraclescroll.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList

/** A service window can inherit the display language instead of Android's per-app language. */
internal fun Context.captureLocales(): LocaleList {
  val fallback = resources.configuration.locales
  if (Build.VERSION.SDK_INT < 33) return fallback
  val preferred = getSystemService(LocaleManager::class.java)?.applicationLocales
  return if (preferred == null || preferred.isEmpty) fallback else
    LocaleList.forLanguageTags(preferred.toLanguageTags() + "," + fallback.toLanguageTags())
}

internal fun Context.captureLanguage(): Context {
  val locales = captureLocales()
  return if (locales == resources.configuration.locales) this
  else createConfigurationContext(Configuration().apply { setLocales(locales) })
}
