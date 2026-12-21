package app.miraclescroll.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.colorResource
import app.miraclescroll.R

/** Use the same color roles in Compose, the floating window, and the native crop editor. */
@Composable
internal fun ColorScheme.withCapturePalette(): ColorScheme = copy(
  primary = colorResource(R.color.palette_ink),
  onPrimary = colorResource(R.color.palette_on_ink),
  primaryContainer = colorResource(R.color.palette_tint),
  onPrimaryContainer = colorResource(R.color.palette_on_tint),
  secondary = colorResource(R.color.palette_secondary),
  onSecondary = colorResource(R.color.palette_on_secondary),
  secondaryContainer = colorResource(R.color.palette_secondary_tint),
  onSecondaryContainer = colorResource(R.color.palette_on_secondary_tint),
  background = colorResource(R.color.palette_page),
  onBackground = colorResource(R.color.palette_text),
  surface = colorResource(R.color.palette_surface),
  onSurface = colorResource(R.color.palette_text),
  surfaceVariant = colorResource(R.color.palette_high),
  onSurfaceVariant = colorResource(R.color.palette_muted),
  surfaceContainerLowest = colorResource(R.color.palette_surface),
  surfaceContainerLow = colorResource(R.color.palette_low),
  surfaceContainer = colorResource(R.color.palette_low),
  surfaceContainerHigh = colorResource(R.color.palette_high),
  surfaceContainerHighest = colorResource(R.color.palette_high),
  outline = colorResource(R.color.palette_outline),
  outlineVariant = colorResource(R.color.palette_divider)
)
