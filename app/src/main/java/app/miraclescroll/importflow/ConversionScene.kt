package app.miraclescroll.importflow

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.miraclescroll.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

internal val MoonInk = Color(0xff05092b)
internal val MoonMint = Color(0xff98f8e1)
internal const val JOIN_MS = 580L
internal const val FADE_MS = 160L

internal val ImportState.conversionProgress: Float get() = when {
  phase == ImportPhase.Saved && published != null -> 1f
  phase == ImportPhase.Committing -> .99f
  progress.isFinite() -> progress.coerceIn(0f, .99f)
  else -> 0f
}

private fun ImportState.caption() = when {
  phase == ImportPhase.Saved && published != null -> R.string.conversion_saved
  phase == ImportPhase.Committing || conversionProgress >= .95f -> R.string.conversion_finishing
  conversionProgress >= (if (recording) .58f else .55f) -> R.string.conversion_joining
  conversionProgress >= (if (recording) .48f else .35f) -> R.string.conversion_matching
  recording -> R.string.conversion_following
  else -> R.string.conversion_finding
}

@Composable
internal fun ConversionScene(
  state: ImportState, cancel: () -> Unit, open: () -> Unit,
  panels: List<Bitmap> = state.posters()
) {
  val published = state.published.takeIf { state.phase == ImportPhase.Saved }
  val preview = rememberPublishedPreview(published)
  val view = LocalView.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val accessibility = remember(view) { view.context.getSystemService(AccessibilityManager::class.java) }
  var exploring by remember(accessibility) { mutableStateOf(accessibility.isTouchExplorationEnabled) }
  DisposableEffect(view, accessibility) {
    val listener = AccessibilityManager.TouchExplorationStateChangeListener { exploring = it }
    accessibility.addTouchExplorationStateChangeListener(listener)
    val bars = (view.context as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }
    val lightStatus = bars?.isAppearanceLightStatusBars
    val lightNavigation = bars?.isAppearanceLightNavigationBars
    bars?.isAppearanceLightStatusBars = false
    bars?.isAppearanceLightNavigationBars = false
    onDispose {
      accessibility.removeTouchExplorationStateChangeListener(listener)
      if (lightStatus != null) bars.isAppearanceLightStatusBars = lightStatus
      if (lightNavigation != null) bars.isAppearanceLightNavigationBars = lightNavigation
    }
  }

  val elapsed = rememberSaveable { mutableLongStateOf(0L) }
  val age = rememberSaveable(published) { mutableLongStateOf(0L) }
  var reduced by remember { mutableStateOf(!ValueAnimator.areAnimatorsEnabled()) }
  var confirmed by rememberSaveable(published) { mutableStateOf(false) }
  var opened by remember(published) { mutableStateOf(false) }
  fun confirm() {
    if (!confirmed && published != null) {
      confirmed = true
      view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }
  }
  val openNow by rememberUpdatedState {
    if (!opened && published != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
      opened = true
      confirm()
      open()
    }
  }
  BackHandler(enabled = published != null) { openNow() }
  val manager = LocalAccessibilityManager.current
  // Only publication starts the reveal. Header and thumbnail reads can finish
  // in either part of the animation, or never, without affecting navigation.
  LaunchedEffect(lifecycle, published, exploring) {
    val scale = coroutineContext[MotionDurationScale]
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      snapshotFlow { (scale?.scaleFactor ?: 1f) == 0f }.collectLatest { disabled ->
        reduced = disabled || !ValueAnimator.areAnimatorsEnabled()
        if (reduced && published == null) return@collectLatest
        var last = SystemClock.uptimeMillis()
        while (true) {
          val now = SystemClock.uptimeMillis()
          val delta = now - last
          last = now
          if (!reduced) elapsed.longValue += delta
          if (published != null && (reduced || elapsed.longValue >= 380L)) {
            age.longValue += delta
            if (reduced || age.longValue >= JOIN_MS) confirm()
            val settled = if (reduced) FADE_MS else 1310L
            if (age.longValue >= settled) {
              if (!exploring) {
                val base = if (reduced) 720L else 1480L
                val timeout = manager?.calculateRecommendedTimeoutMillis(
                  base, containsIcons = true, containsText = true, containsControls = true
                ) ?: base
                delay((timeout - age.longValue).coerceAtLeast(0L))
                if (!accessibility.isTouchExplorationEnabled) openNow()
              }
              return@collectLatest
            }
          }
          delay(32L)
        }
      }
    }
  }

  val tap = if (published == null) Modifier else Modifier.pointerInput(published) {
    detectTapGestures { openNow() }
  }
  Box(Modifier.fillMaxSize().testTag("conversion_scene").background(MoonInk).then(tap)) {
    Image(painterResource(R.drawable.miracle_moonrise), null, Modifier.matchParentSize(),
      alignment = Alignment.BottomEnd, contentScale = ContentScale.Crop, alpha = .54f)
    Box(Modifier.matchParentSize().background(Brush.verticalGradient(
      listOf(MoonInk.copy(.75f), MoonInk.copy(.04f), MoonInk.copy(.94f)))))
    Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).widthIn(max = 920.dp)
      .fillMaxSize().align(Alignment.Center)) {
      Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(if (state.recording) Icons.Outlined.VideoLibrary else Icons.Outlined.PhotoLibrary,
          null, tint = MoonMint)
        Text(if (state.recording) stringResource(R.string.conversion_recording)
          else stringResource(R.string.import_count, state.sources.size),
          Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleMedium,
          maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (published != null || state.phase == ImportPhase.Creating) {
          Button(onClick = if (published != null) openNow else cancel,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            modifier = Modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.buttonColors(
              containerColor = if (published != null) MoonMint else Color.White.copy(.16f),
              contentColor = if (published != null) MoonInk else Color.White)) {
            Text(stringResource(if (published != null) R.string.gallery_open else android.R.string.cancel))
          }
        }
      }
      BoxWithConstraints(Modifier.fillMaxSize()) {
        @Composable fun stage(modifier: Modifier) {
          ConversionStage(modifier, panels, preview, state.conversionProgress, reduced, elapsed, age)
        }
        if (maxWidth > maxHeight && maxWidth >= 480.dp) {
          Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            stage(Modifier.weight(1f).fillMaxHeight())
            Caption(state, preview, Modifier.weight(1f))
          }
        } else {
          Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            stage(Modifier.weight(1f).fillMaxWidth())
            Caption(state, preview, Modifier.heightIn(max = this@BoxWithConstraints.maxHeight * .55f))
          }
        }
      }
    }
  }
}

@Composable
private fun Caption(state: ImportState, preview: PublishedPreview?, modifier: Modifier) {
  val progress = state.conversionProgress
  Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 20.dp)
    .widthIn(max = 360.dp).fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Row(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (progress == 1f) Icon(Icons.Filled.CheckCircle, null, tint = MoonMint)
      Text(stringResource(state.caption()), color = if (progress == 1f) MoonMint else Color.White,
        style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
    }
    if (progress < 1f) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.weight(1f),
          color = MoonMint, trackColor = Color.White.copy(.24f))
        Text(stringResource(R.string.conversion_percent, (progress * 100).roundToInt()),
          Modifier.clearAndSetSemantics {}, color = Color.White, style = MaterialTheme.typography.titleMedium)
      }
    } else if (preview != null && preview.width > 0) {
      Text(stringResource(R.string.conversion_dimensions, preview.width, preview.height),
        color = Color.White, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    } else Spacer(Modifier.height(24.dp))
  }
}
