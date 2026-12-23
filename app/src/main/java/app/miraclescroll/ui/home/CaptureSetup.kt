package app.miraclescroll.ui.home

import android.content.ActivityNotFoundException
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import app.miraclescroll.ui.theme.LocalNotices
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.model.AccessibilityServiceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private enum class SetupStep { Overlay, Accessibility }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CaptureSetup(access: HomeAccess, onRefresh: () -> Unit) {
  val notices = LocalNotices.current
  val context = LocalContext.current
  var pending by rememberSaveable { mutableStateOf<SetupStep?>(null) }
  var returned by rememberSaveable { mutableStateOf<SetupStep?>(null) }
  var wasComplete by rememberSaveable { mutableStateOf(false) }
  val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
    returned = pending
    pending = null
    onRefresh()
  }
  val openSettings: (SetupStep) -> Unit = { step ->
    returned = null
    pending = step
    wasComplete = if (step == SetupStep.Overlay) access.overlay else access.accessibility == AccessibilityServiceState.CONNECTED
    val intent = when (step) {
      SetupStep.Overlay -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", context.packageName, null))
      SetupStep.Accessibility -> app.miraclescroll.CaptureConsentActivity.intent(context)
    }
    try {
      launcher.launch(intent)
    } catch (e: RuntimeException) {
      if (e !is ActivityNotFoundException && e !is SecurityException) throw e
      pending = null
      notices.show(R.string.home_settings_unavailable)
    }
  }

  val input = androidx.compose.ui.platform.LocalInputModeManager.current
  val focus = remember { FocusRequester() }
  val bringIntoView = remember { BringIntoViewRequester() }
  val target = Modifier.bringIntoViewRequester(bringIntoView).focusRequester(focus).focusProperties { canFocus = true }
  val window = LocalWindowInfo.current
  val accessibilityManager = LocalAccessibilityManager.current
  val announcement = if (wasComplete) null else when (returned) {
    SetupStep.Overlay -> if (access.overlay) R.string.home_overlay_completed else R.string.home_overlay_needed
    SetupStep.Accessibility -> when (access.accessibility) {
      AccessibilityServiceState.CONNECTED -> R.string.home_accessibility_completed
      AccessibilityServiceState.ENABLED_DISCONNECTED -> R.string.home_accessibility_waiting
      AccessibilityServiceState.DISABLED -> R.string.home_accessibility_needed
    }
    null -> null
  }
  LaunchedEffect(returned, announcement, access.ready) {
    if (returned == null) return@LaunchedEffect
    snapshotFlow { window.isWindowFocused }.first { it }
    withFrameNanos { }
    // For touch, restoring keyboard focus leaves a permanent Material focus layer.
    if (input.inputMode == androidx.compose.ui.input.InputMode.Keyboard) focus.requestFocus()
    bringIntoView.bringIntoView()
    // Binding can finish after Android Settings has already returned.
    if (announcement != R.string.home_accessibility_waiting) {
      delay(accessibilityManager?.calculateRecommendedTimeoutMillis(7000, containsText = true) ?: 7000)
      returned = null
    }
  }

  HomePanel {
    if (access.ready) {
      ReadyGuide(access.notifications, target, returned.takeIf { wasComplete }, openSettings)
    } else {
      val connected = access.accessibility == AccessibilityServiceState.CONNECTED
      val completed = listOf(access.overlay, connected, access.quickLaunch).count { it }
      val step = if (!access.overlay) SetupStep.Overlay else SetupStep.Accessibility
      val title = when {
        !access.overlay -> R.string.home_overlay
        access.accessibility == AccessibilityServiceState.ENABLED_DISCONNECTED -> R.string.home_accessibility_disconnected
        else -> R.string.home_accessibility
      }
      val detail = when {
        !access.overlay -> stringResource(R.string.home_overlay_detail)
        access.accessibility == AccessibilityServiceState.ENABLED_DISCONNECTED ->
          stringResource(R.string.home_accessibility_reconnect, stringResource(R.string.app_name))
        else -> stringResource(R.string.home_accessibility_detail, stringResource(R.string.app_name))
      }
      SetupIntro(title, completed, detail)
      Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ReturnNotice(announcement)
        Button(onClick = { openSettings(step) }, modifier = target.fillMaxWidth().heightIn(min = 48.dp)) {
          Text(stringResource(if (!access.overlay) R.string.home_allow_overlay else R.string.home_accessibility_settings))
        }
      }
    }
  }
}

@Composable
internal fun SetupIntro(title: Int, completed: Int, detail: String) {
  Column(Modifier.fillMaxWidth().padding(20.dp).semantics { liveRegion = LiveRegionMode.Polite },
    verticalArrangement = Arrangement.spacedBy(12.dp)) {
    val progress by animateFloatAsState(completed / 3f, label = "Capture setup")
    SetupHeading(title, stringResource(R.string.home_setup_progress, completed))
    LinearProgressIndicator(
      progress = { progress }, modifier = Modifier.fillMaxWidth(),
      trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f)
    )
    DetailText(detail)
  }
}

@Composable
private fun ReturnNotice(message: Int?) {
  if (message != null) Text(
    stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface
  )
}

@Composable
private fun ReadyGuide(
  notifications: Boolean, target: Modifier, returnToCheck: SetupStep?, openSettings: (SetupStep) -> Unit
) {
  var checksExpanded by rememberSaveable { mutableStateOf(false) }
  val focusedCheck = returnToCheck.takeIf { checksExpanded }
  HomeRow(
    Icons.Outlined.VerifiedUser, stringResource(R.string.home_ready),
    modifier = if (focusedCheck == null) target else Modifier,
    description = stringResource(R.string.home_ready_checks),
    accent = MaterialTheme.colorScheme.secondary, expanded = checksExpanded, onClick = { checksExpanded = !checksExpanded }
  )
  Disclosure(checksExpanded) {
    Column {
      GroupDivider()
      Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GuideLine(Icons.Outlined.PhoneAndroid, stringResource(R.string.home_open_page))
        if (notifications) GuideLine(Icons.Outlined.NotificationsNone,
          stringResource(R.string.home_guide_notification, stringResource(R.string.notification_action_capture)))
        else GuideLine(Icons.Outlined.GridView,
          stringResource(R.string.home_use_tile, stringResource(R.string.qs_tile_label)))
      }
      GroupDivider()
      HomeRow(
        Icons.Outlined.Layers, stringResource(R.string.home_overlay), description = stringResource(R.string.home_allowed),
        modifier = if (focusedCheck == SetupStep.Overlay) target else Modifier,
        onClick = { openSettings(SetupStep.Overlay) }
      )
      GroupDivider()
      HomeRow(
        Icons.Outlined.AccessibilityNew, stringResource(R.string.home_accessibility),
        modifier = if (focusedCheck == SetupStep.Accessibility) target else Modifier,
        description = stringResource(R.string.home_accessibility_connected),
        onClick = { openSettings(SetupStep.Accessibility) }
      )
    }
  }
}

@Composable
private fun SetupHeading(title: Int, status: String) {
  val accent = MaterialTheme.colorScheme.primary
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val showArt = maxWidth >= 266.dp && LocalDensity.current.fontScale < 1.36f
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(
          Modifier.background(accent.copy(.11f), CircleShape).padding(horizontal = 10.dp, vertical = 5.dp),
          verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
          Text(status, color = accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        }
        Text(
          stringResource(title), Modifier.semantics { heading() }, fontSize = 23.sp,
          letterSpacing = (-.55).sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold
        )
      }
      if (showArt) CaptureArtwork(Modifier.size(if (this@BoxWithConstraints.maxWidth < 315.dp) 86.dp else 102.dp))
    }
  }
}

@Composable
private fun GuideLine(icon: ImageVector, text: String) {
  Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
    Box(
      Modifier.size(32.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(9.dp)),
      contentAlignment = Alignment.Center
    ) {
      Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
    }
    Text(text, Modifier.weight(1f).padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
  }
}
