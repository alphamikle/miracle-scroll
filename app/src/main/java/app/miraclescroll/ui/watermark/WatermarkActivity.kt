package app.miraclescroll.ui.watermark

import android.app.Application
import android.net.Uri
import android.os.Bundle
import app.miraclescroll.ui.theme.NoticeHost
import app.miraclescroll.ui.theme.NoticeState
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.miraclescroll.R
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.ui.home.Disclosure
import app.miraclescroll.ui.theme.MiracleScrollTheme
import app.miraclescroll.ui.theme.GlassBackdrop
import app.miraclescroll.ui.theme.GlassPanel
import app.miraclescroll.util.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WatermarkActivity : ComponentActivity() {
  private val editor by viewModels<WatermarkDraft>()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      val premium by PremiumManager.isPremium.collectAsStateWithLifecycle()
      val granted = AccessPolicy(premium).canCustomizeWatermark
      LaunchedEffect(granted, editor.saved) { if (!granted || editor.saved) finish() }
      if (granted) MiracleScrollTheme(dynamicColor = false) {
        NoticeHost(editor.notices) { WatermarkScreen(editor, ::finish) }
      }
    }
  }
}

internal class WatermarkDraft(private val app: Application) : AndroidViewModel(app) {
  val notices = NoticeState()
  var profile by mutableStateOf(WatermarkStore.read(app))
  var busy by mutableStateOf(false)
    private set
  var saved by mutableStateOf(false)
    private set
  var pickingBottom = false
  private var separateBottom = profile.bottom.takeUnless { profile.linked }

  fun link(shared: Boolean) {
    if (shared) separateBottom = profile.bottom
    profile = profile.copy(linked = shared, bottom = if (shared) profile.top else separateBottom ?: profile.top)
  }

  fun change(bottom: Boolean, content: WatermarkContent) {
    profile = if (bottom) profile.copy(bottom = content) else profile.copy(top = content)
  }

  fun import(uri: Uri) {
    val bottom = pickingBottom
    run(R.string.wm_error) {
      val logo = withContext(Dispatchers.IO) { WatermarkStore.importLogo(app, uri) }
      change(bottom, (if (bottom) profile.bottom else profile.top).copy(logo = logo))
    }
  }

  fun save() {
    val value = profile
    run(R.string.wm_save_error) {
      check(withContext(Dispatchers.IO) { WatermarkStore.save(app, value) })
      saved = true
    }
  }

  private fun run(message: Int, action: suspend () -> Unit) {
    if (busy) return
    busy = true
    viewModelScope.launch {
      try {
        action()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        notices.show(message)
      } finally {
        busy = false
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WatermarkScreen(editor: WatermarkDraft, close: () -> Unit) {
  val value = editor.profile
  val focus = androidx.compose.ui.platform.LocalFocusManager.current
  val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri -> if (uri != null) editor.import(uri) }
  val canSave = listOfNotNull(value.topContent, value.bottomContent).none { it.text.isBlank() }
  val portrait = LocalConfiguration.current.screenHeightDp >= 590
  GlassBackdrop {
    Column(Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing)
      .imePadding().widthIn(max = 600.dp).fillMaxSize().padding(horizontal = 16.dp)) {
      Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.paywall_back)) }
        Text(stringResource(R.string.home_watermark), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        FilledTonalIconButton(editor::save, enabled = canSave && !editor.busy) {
          if (editor.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
          else Icon(Icons.Outlined.Check, stringResource(R.string.crop_save))
        }
      }
      if (portrait) WatermarkPreview(value)
      Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
        .padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!portrait) WatermarkPreview(value)
        GlassPanel {
          ToggleRow(R.string.wm_enabled, value.enabled) { focus.clearFocus(); editor.profile = value.copy(enabled = it) }
          Disclosure(value.enabled) {
            Column(Modifier.padding(horizontal = 16.dp)) {
              HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
              Text(stringResource(R.string.wm_place), Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
              SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                val labels = listOf(R.string.wm_top, R.string.wm_both, R.string.wm_bottom)
                val index = if (!value.showBottom) 0 else if (value.showTop) 1 else 2
                labels.forEachIndexed { i, label ->
                  SegmentedButton(
                    selected = index == i, onClick = { focus.clearFocus(); editor.profile = value.copy(showTop = i != 2, showBottom = i != 0) },
                    shape = SegmentedButtonDefaults.itemShape(i, labels.size)
                  ) { Text(stringResource(label)) }
                }
              }
            }
          }
          Disclosure(value.enabled && value.showTop && value.showBottom) {
            ToggleRow(R.string.wm_linked, value.linked) { shared ->
              focus.clearFocus()
              editor.link(shared)
            }
          }
        }
        Disclosure(value.enabled) {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val both = value.showTop && value.showBottom
            for (bottom in listOf(false, true)) {
              val show = if (bottom) value.showBottom && !value.linked else value.showTop || value.linked
              if (!show) continue
              val title = when {
                both && value.linked -> R.string.wm_shared
                bottom || !value.showTop -> R.string.wm_title_bottom
                else -> R.string.wm_title_top
              }
              key(bottom) {
                ContentEditor(title, if (bottom) value.bottom else value.top, !editor.busy,
                  { editor.change(bottom, it) },
                  {
                    editor.pickingBottom = bottom
                    picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                  })
              }
            }
            Text(stringResource(R.string.wm_hint), Modifier.padding(horizontal = 8.dp),
              color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
          }
        }
      }
    }
  }
}

@Composable
private fun ToggleRow(label: Int, checked: Boolean, change: (Boolean) -> Unit) {
  Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change)
    .padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
    Switch(checked, onCheckedChange = null)
  }
}

@Composable
private fun ContentEditor(title: Int, content: WatermarkContent, enabled: Boolean,
                          change: (WatermarkContent) -> Unit, choose: () -> Unit) {
  GlassPanel {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
      OutlinedTextField(
        value = content.text, onValueChange = { change(content.copy(text = it)) },
        label = { Text(stringResource(title)) }, maxLines = 4, minLines = 2,
        shape = RoundedCornerShape(14.dp), enabled = enabled, modifier = Modifier.fillMaxWidth(),
        isError = content.text.isBlank(),
        supportingText = if (content.text.isBlank()) ({ Text(stringResource(R.string.wm_empty)) }) else null
      )
      Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val icon = remember(content.logo) { content.logo?.let(WatermarkStore::decodeLogo)?.asImageBitmap() }
        TextButton(onClick = choose, enabled = enabled, modifier = Modifier.weight(1f),
          contentPadding = PaddingValues(horizontal = 4.dp)) {
          if (icon != null) Image(icon, null, Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)))
          else AppIcon()
          Spacer(Modifier.width(12.dp))
          Text(stringResource(R.string.wm_logo), Modifier.weight(1f))
        }
        if (content.logo != null) IconButton(onClick = { change(content.copy(logo = null)) }, enabled = enabled) {
          Icon(Icons.Outlined.RestartAlt, stringResource(R.string.wm_reset))
        }
      }
    }
  }
}
