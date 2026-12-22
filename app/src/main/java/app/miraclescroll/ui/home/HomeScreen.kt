package app.miraclescroll.ui.home

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ShortcutManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import app.miraclescroll.ui.theme.Moonrise
import app.miraclescroll.ui.theme.GlassBackdrop
import app.miraclescroll.ui.theme.GlassPanel
import app.miraclescroll.ui.theme.riseIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.editor.EditorCaptureSource
import app.miraclescroll.model.AccessibilityServiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class HomeAccess(
  val overlay: Boolean,
  val accessibility: AccessibilityServiceState,
  val notifications: Boolean,
  val tileInstalled: Boolean = false
) {
  val permissionsGranted get() = overlay && accessibility == AccessibilityServiceState.CONNECTED
  val quickLaunch get() = notifications || tileInstalled
  val ready get() = permissionsGranted && quickLaunch
}

internal const val CAPTURE_SHORTCUT_ID = "capture"

@Composable
internal fun HomeScreen(
  access: HomeAccess,
  premium: Boolean,
  refresh: Int,
  hasCaptureError: Boolean,
  onRefresh: () -> Unit,
  onNotifications: () -> Unit,
  onPremium: () -> Unit,
  onDiagnostics: () -> Unit
) {
  val context = LocalContext.current
  val shortcutPinned by produceState(false, refresh) {
    value = withContext(Dispatchers.IO) {
      try {
        context.getSystemService(ShortcutManager::class.java)?.pinnedShortcuts.orEmpty()
          .any { it.id == CAPTURE_SHORTCUT_ID && it.isEnabled }
      } catch (_: RuntimeException) {
        false // The launcher or a locked profile can withhold shortcut data.
      }
    }
  }
  val retainedCapture by produceState<EditorCaptureSource?>(null, refresh) {
    value = withContext(Dispatchers.IO) { EditorCaptureSource.latestRetained(context) }
  }
  val disconnected = access.accessibility == AccessibilityServiceState.ENABLED_DISCONNECTED
  val needsLauncher = access.permissionsGranted && !access.quickLaunch
  val scroll = rememberScrollState()
  // A restored scroll offset can hide setup even on the very first composition.
  // Keep normal scrolling intact while the same step remains on screen.
  LaunchedEffect(access.ready, access.overlay, access.permissionsGranted) {
    if (!access.ready) scroll.scrollTo(0)
  }

  GlassBackdrop {
    Box(
      Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
      contentAlignment = Alignment.TopCenter
    ) {
      Column(
        Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(scroll)
          .padding(horizontal = 16.dp).padding(top = 14.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
      ) {
        Moonrise(Modifier.riseIn()) {
          Box(Modifier.fillMaxWidth().padding(horizontal = 15.dp).padding(top = 14.dp, bottom = 40.dp)) {
            HomeHeader(premium, onPremium)
          }
        }
        if (!access.permissionsGranted) {
          CaptureSetup(access, onRefresh)
        } else if (needsLauncher) {
          LaunchMethods(access.notifications, shortcutPinned, onNotifications, onRefresh, LaunchGroup.Quick, access.tileInstalled)
        }
        retainedCapture?.let { source ->
          TextButton(onClick = { context.startActivity(source.recoveryIntent(context)) }) {
            Text(stringResource(R.string.crop_recover_capture))
          }
        }
        HomeGallery()
        CreationTools(AccessPolicy(premium).canExportVideo)
        if (access.ready) CaptureSetup(access, onRefresh)
        LaunchMethods(access.notifications, shortcutPinned, onNotifications, onRefresh,
          if (needsLauncher) LaunchGroup.Shortcut else LaunchGroup.All, access.tileInstalled)
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) XiaomiBackgroundSettings()
        HomeSettings(premium, refresh, onPremium)
        SupportSection(disconnected, hasCaptureError, onDiagnostics)
      }
    }
  }
}

@Composable
private fun XiaomiBackgroundSettings() {
  val context = LocalContext.current
  var expanded by rememberSaveable { mutableStateOf(false) }
  fun open(intent: Intent) {
    try {
      context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
      Toast.makeText(context, R.string.home_settings_unavailable, Toast.LENGTH_LONG).show()
    } catch (_: SecurityException) {
      Toast.makeText(context, R.string.home_settings_unavailable, Toast.LENGTH_LONG).show()
    }
  }
  HomePanel {
    HomeRow(Icons.Outlined.Info, stringResource(R.string.xiaomi_background), expanded = expanded) {
      expanded = !expanded
    }
    Disclosure(expanded) {
      Column {
        GroupDivider()
        Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
          DetailText(stringResource(R.string.xiaomi_autostart_detail))
          TextButton(onClick = {
            open(Intent("miui.intent.action.OP_AUTO_START").setPackage("com.miui.securitycenter"))
          }) { Text(stringResource(R.string.xiaomi_autostart)) }
          DetailText(stringResource(R.string.xiaomi_power_detail))
          TextButton(onClick = {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
          }) { Text(stringResource(R.string.xiaomi_app_info)) }
        }
      }
    }
  }
}

@Composable
private fun HomeHeader(premium: Boolean, onPremium: () -> Unit) {
  val title: @Composable (Modifier) -> Unit = { modifier ->
    Text(
      buildAnnotatedString {
        val name = stringResource(R.string.brand_name)
        append(name)
        addStyle(SpanStyle(fontFamily = FontFamily(Font(R.font.instrument_serif_italic)),
          fontWeight = FontWeight.Normal, fontSize = 32.sp, letterSpacing = 0.sp),
          name.lastIndexOf(' ') + 1, name.length)
      }, modifier.semantics { heading() }, color = Color.White,
      fontSize = 25.sp, lineHeight = 36.sp, letterSpacing = (-.8).sp, fontWeight = FontWeight.Bold
    )
  }
  val entry: @Composable () -> Unit = {
    OutlinedButton(
      onClick = onPremium,
      modifier = Modifier.heightIn(min = 48.dp),
      border = BorderStroke(1.dp, Color.White.copy(alpha = if (premium) .54f else .38f)),
      colors = ButtonDefaults.outlinedButtonColors(
        containerColor = Color(0xD51B1C53),
        contentColor = Color(0xffc9fff6)
      ),
      contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
    ) {
      Icon(if (premium) Icons.Outlined.Check else Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp))
      Spacer(Modifier.width(6.dp))
      Text(stringResource(if (premium) R.string.home_premium_active else R.string.home_premium))
    }
  }
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    if (maxWidth.value < (if (premium) 355 else 312) * LocalDensity.current.fontScale) {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        title(Modifier.fillMaxWidth())
        entry()
      }
    } else {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        title(Modifier.weight(1f))
        entry()
      }
    }
  }
}

@Composable
internal fun HomePanel(content: @Composable ColumnScope.() -> Unit) {
  GlassPanel(content = content)
}

@Composable
internal fun SectionTitle(text: String) {
  Text(
    text, Modifier.padding(start = 5.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
    fontWeight = FontWeight.SemiBold
  )
}

@Composable
internal fun DetailText(text: String, modifier: Modifier = Modifier) {
  Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun GroupDivider() {
  HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun HomeRow(
  icon: ImageVector,
  title: String,
  modifier: Modifier = Modifier,
  description: String? = null,
  action: String? = null,
  expanded: Boolean? = null,
  accent: Color = MaterialTheme.colorScheme.primary,
  onClick: () -> Unit
) {
  val state = when (expanded) {
    true -> stringResource(R.string.home_expanded)
    false -> stringResource(R.string.home_collapsed)
    null -> null
  }
  val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
  val touches = remember(focused) { MutableInteractionSource() }
  val pressed by touches.collectIsPressedAsState()
  val scale by animateFloatAsState(if (focused && pressed) .975f else 1f, label = "Row press")
  Row(
    modifier.fillMaxWidth().graphicsLayer { scaleX = scale; scaleY = scale }
      .clickable(interactionSource = touches, indication = ripple(), role = Role.Button, onClick = onClick)
      .semantics { if (state != null) stateDescription = state }
      .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 13.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
  ) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < .4f
    Box(
      Modifier.size(38.dp).background(accent.copy(alpha = if (dark) .17f else .12f), RoundedCornerShape(12.dp)),
      contentAlignment = Alignment.Center
    ) {
      Icon(icon, null, Modifier.size(21.dp), tint = accent)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Text(title, Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium)
      if (description != null) DetailText(description)
      if (action != null) Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
    val angle by animateFloatAsState(if (expanded == true) 180f else 0f, androidx.compose.animation.core.tween(if (expanded == true) 220 else 170), label = "Disclosure")
    Icon(if (expanded == null) Icons.Outlined.ChevronRight else Icons.Outlined.ExpandMore, null,
      Modifier.size(20.dp).graphicsLayer { rotationZ = angle }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

@Composable
private fun SupportSection(disconnected: Boolean, captureError: Boolean, onDiagnostics: () -> Unit) {
  val trouble = disconnected || captureError
  HomePanel {
    HomeRow(
      icon = if (trouble) Icons.Outlined.Info else Icons.AutoMirrored.Outlined.HelpOutline,
      title = stringResource(R.string.home_diagnostics),
      description = stringResource(when {
        disconnected -> R.string.home_support_disconnected
        captureError -> R.string.home_support_error
        else -> R.string.home_diagnostics_detail
      }),
      onClick = onDiagnostics
    )
  }
}
