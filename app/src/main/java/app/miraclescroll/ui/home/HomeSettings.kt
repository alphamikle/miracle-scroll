package app.miraclescroll.ui.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrandingWatermark
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.VerifiedUser
import app.miraclescroll.ui.watermark.WatermarkActivity
import app.miraclescroll.util.DEFAULT_WATERMARK_TEXT
import app.miraclescroll.util.WatermarkStore
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.util.SettingsManager
import kotlin.math.roundToInt

@Composable
internal fun HomeSettings(premium: Boolean, refresh: Int, onPremium: () -> Unit) {
  val context = LocalContext.current
  val access = AccessPolicy(premium)
  val customizable = access.canCustomizeWatermark
  val watermark = remember(refresh, customizable) { if (customizable) WatermarkStore.read(context) else null }
  var countdown by remember(refresh, access.canAdjustScroll) { mutableIntStateOf(SettingsManager.getCountdownSeconds(context)) }
  var autoSave by remember(refresh) { mutableIntStateOf(SettingsManager.getAutoSaveSeconds(context)) }
  var distance by remember(refresh, access.canAdjustScroll) { mutableIntStateOf(SettingsManager.getScrollShiftPercent(context)) }
  var footer by remember(refresh, access.canAdjustScroll) { mutableIntStateOf(SettingsManager.getFooterHeightPercent(context)) }
  var advanced by rememberSaveable { mutableStateOf(false) }
  val footerSummary = stringResource(R.string.home_footer_value, footer)

  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    SectionTitle(stringResource(R.string.home_settings))
    if (!premium) HomePanel {
      HomeRow(
        Icons.Outlined.WorkspacePremium, stringResource(R.string.home_settings_premium),
        description = stringResource(R.string.home_settings_premium_detail), onClick = onPremium
      )
    }
    SettingsGroup(stringResource(R.string.home_output)) {
      val premiumLabel = stringResource(R.string.home_premium)
      val locked = Modifier.semantics { stateDescription = premiumLabel }
      val summary = when {
        watermark == null -> DEFAULT_WATERMARK_TEXT
        !watermark.active -> stringResource(R.string.wm_off)
        !watermark.showBottom -> stringResource(R.string.wm_top)
        !watermark.showTop -> stringResource(R.string.wm_bottom)
        else -> stringResource(R.string.wm_both_edges)
      }
      HomeRow(
        if (customizable) Icons.Outlined.BrandingWatermark else Icons.Outlined.Lock,
        stringResource(R.string.home_watermark), modifier = if (customizable) Modifier else locked, description = summary
      ) {
        if (customizable) context.startActivity(Intent(context, WatermarkActivity::class.java)) else onPremium()
      }
      access.captureLimit?.let { limit ->
        GroupDivider()
        HomeRow(
          Icons.Outlined.Lock, stringResource(R.string.home_capture_length), modifier = locked,
          description = stringResource(R.string.wm_free_limit, limit)
        ) { onPremium() }
      }
    }
    SettingsGroup(stringResource(R.string.home_capture_settings)) {
      NumberSetting(
        title = stringResource(R.string.home_auto_save),
        summary = pluralStringResource(R.plurals.home_seconds, autoSave, autoSave),
        detail = stringResource(R.string.home_auto_save_detail),
        value = autoSave, range = SettingsManager.AUTO_SAVE_RANGE, step = 1, editable = true
      ) { seconds ->
        autoSave = seconds
        SettingsManager.setAutoSaveSeconds(context, seconds)
      }
      GroupDivider()
      NumberSetting(
        title = stringResource(R.string.home_countdown), summary = pluralStringResource(R.plurals.home_seconds, countdown, countdown),
        value = countdown, range = 1..5, step = 1, editable = access.canAdjustScroll
      ) { seconds ->
        countdown = seconds
        SettingsManager.setCountdownSeconds(context, seconds)
      }
      GroupDivider()
      NumberSetting(
        title = stringResource(R.string.home_scroll_distance), summary = stringResource(R.string.home_scroll_value, distance),
        value = distance, range = 25..75, step = 5, editable = access.canAdjustScroll, percentage = true
      ) { percent ->
        distance = percent
        SettingsManager.setScrollShiftPercent(context, percent)
      }
      GroupDivider()
      HomeRow(
        Icons.Outlined.Tune, stringResource(R.string.home_advanced),
        description = if (advanced) null else stringResource(R.string.home_footer_collapsed, footer),
        expanded = advanced, onClick = { advanced = !advanced }
      )
      Disclosure(advanced) {
        Column {
          GroupDivider()
          NumberSetting(
            title = stringResource(R.string.home_footer), summary = footerSummary,
            value = footer, range = 10..45, step = 5, editable = access.canAdjustScroll, percentage = true
          ) { percent ->
            footer = percent
            SettingsManager.setFooterHeightPercent(context, percent)
          }
          FooterDiagram(footer)
        }
      }
    }
    AboutSettings()
  }
}

@Composable
private fun AboutSettings() {
  val context = LocalContext.current

  fun openPage(url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
      context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
      Toast.makeText(context, R.string.home_link_unavailable, Toast.LENGTH_LONG).show()
    } catch (_: SecurityException) {
      Toast.makeText(context, R.string.home_link_unavailable, Toast.LENGTH_LONG).show()
    }
  }

  SettingsGroup(stringResource(R.string.home_about)) {
    HomeRow(
      Icons.Outlined.OpenInNew, stringResource(R.string.home_website),
      onClick = { openPage("https://miraclescroll.app") }
    )
    GroupDivider()
    HomeRow(
      Icons.Outlined.VerifiedUser, stringResource(R.string.home_privacy_policy),
      onClick = { openPage("https://miraclescroll.app/privacy/") }
    )
  }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
  HomePanel {
    Text(
      title, Modifier.padding(horizontal = 18.dp).padding(top = 16.dp, bottom = 10.dp).semantics { heading() },
      color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall,
      fontWeight = FontWeight.SemiBold
    )
    GroupDivider()
    content()
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NumberSetting(
  title: String, summary: String, value: Int, range: IntRange, step: Int, editable: Boolean,
  detail: String? = null, percentage: Boolean = false, onChange: (Int) -> Unit
) {
  val compact = if (percentage) "$value%" else stringResource(R.string.home_seconds_short, value)
  Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val dragged by source.collectIsDraggedAsState()
    val reveal by animateFloatAsState(if (pressed || dragged) 1f else 0f, tween(130), label = "Slider value")
    FlowRow(modifier = Modifier.graphicsLayer { alpha = 1f - reveal }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      Text(compact, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
    }
    if (editable) {
      val fraction = (value - range.first).toFloat() / (range.last - range.first)
      Box(Modifier.fillMaxWidth()) {
        Slider(
          value = value.coerceIn(range).toFloat(), valueRange = range.first.toFloat()..range.last.toFloat(),
          steps = (range.last - range.first) / step - 1,
          interactionSource = source,
          colors = SliderDefaults.colors(
            inactiveTrackColor = MaterialTheme.colorScheme.primary.copy(.14f),
            inactiveTickColor = MaterialTheme.colorScheme.primary.copy(.55f)
          ),
          onValueChange = { selected ->
            val result = range.first + ((selected - range.first) / step).roundToInt() * step
            if (result != value) onChange(result)
          },
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            contentDescription = title
            stateDescription = summary
          }
        )
        if (reveal > 0f) {
          Text(compact,
            Modifier.clearAndSetSemantics { }.layout { measurable, constraints ->
              val bubble = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
              val width = constraints.maxWidth
              val x = (width * fraction - bubble.width / 2f).roundToInt().coerceIn(0, width - bubble.width)
              layout(width, 0) { bubble.placeRelative(x, -bubble.height + 4.dp.roundToPx()) }
            }.graphicsLayer {
              alpha = reveal
              translationY = (1f - reveal) * 6.dp.toPx()
              scaleX = .92f + reveal * .08f
              scaleY = scaleX
            }.background(MaterialTheme.colorScheme.primary, CircleShape).padding(horizontal = 13.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary)
        }
      }
    }
    if (detail != null) DetailText(detail)
  }
}

@Composable
private fun FooterDiagram(percent: Int) {
  val colors = MaterialTheme.colorScheme
  Column(
    Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 16.dp)
      .background(colors.surfaceContainer, RoundedCornerShape(12.dp)).padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Canvas(Modifier.fillMaxWidth().height(76.dp)) {
      val w = minOf(size.width - 4.dp.toPx(), 136.dp.toPx())
      val h = size.height - 2.dp.toPx()
      val left = (size.width - w) / 2
      val top = 1.dp.toPx()
      val inset = 3.dp.toPx()
      val bottom = top + h - inset
      val right = left + w - inset
      val fold = bottom - (h - 2 * inset) * (percent.coerceIn(0, 100) / 100f)
      drawRoundRect(colors.outline, Offset(left, top), Size(w, h), CornerRadius(5.dp.toPx()))
      drawRoundRect(colors.surface, Offset(left + inset, top + inset), Size(w - 2 * inset, h - 2 * inset), CornerRadius(3.dp.toPx()))
      clipRect(left + inset, top + inset, right, fold) {
        for (index in 0..4) {
          val y = top + (12 + 10 * index).dp.toPx()
          val end = if (index % 2 == 0) right - w * .2f else right - w * .38f
          drawLine(colors.outlineVariant, Offset(left + 12.dp.toPx(), y), Offset(end, y), 3.dp.toPx(), StrokeCap.Round)
        }
      }
      clipRect(left + inset, fold, right, bottom) {
        drawRect(colors.primaryContainer, Offset(left + inset, fold), Size(w - 2 * inset, bottom - fold))
        val gap = 9.dp.toPx()
        var x = left - h
        while (x < right) {
          drawLine(colors.primary, Offset(x, bottom), Offset(x + bottom - fold, fold), 1.dp.toPx())
          x += gap
        }
      }
      drawLine(colors.primary, Offset(left + inset, fold), Offset(right, fold), 2.dp.toPx())
    }
    DetailText(stringResource(R.string.home_footer_detail))
  }
}
