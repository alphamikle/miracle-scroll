package app.miraclescroll.billing

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.miraclescroll.R
import app.miraclescroll.ui.theme.MiracleScrollTheme
import app.miraclescroll.ui.theme.Moonrise
import app.miraclescroll.ui.theme.GlassBackdrop
import app.miraclescroll.ui.theme.GlassPanel

class CommunityActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      MiracleScrollTheme {
        val service = PremiumProvider.billing
        val isPremium by service.isPremium.collectAsStateWithLifecycle()
        val price by service.price.collectAsStateWithLifecycle()
        val loading by service.isLoadingOffers.collectAsStateWithLifecycle()
        val action by service.paywallAction.collectAsStateWithLifecycle()
        val pending by service.hasPendingPurchase.collectAsStateWithLifecycle()
        val dark = isSystemInDarkTheme()
        SideEffect {
          WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
          }
        }
        var closing by remember { mutableStateOf(false) }
        val exit = remember { Animatable(0f) }
        BackHandler { closing = true }
        LaunchedEffect(closing) {
          if (closing) {
            exit.animateTo(1f, tween(180, easing = FastOutLinearInEasing))
            finish()
          }
        }

        GlassBackdrop(Modifier.fillMaxSize()) {
          Column(
            Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing)
              .widthIn(max = 600.dp).fillMaxSize().graphicsLayer {
                alpha = 1f - exit.value
                translationY = 32.dp.toPx() * exit.value
              }
          ) {
            val back = remember { MutableInteractionSource() }
            Row(
              Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              FilledTonalIconButton(
                onClick = { closing = true }, interactionSource = back,
                modifier = Modifier.pressScale(back),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                  containerColor = MaterialTheme.colorScheme.surface.copy(alpha = .74f),
                  contentColor = MaterialTheme.colorScheme.onSurface
                )
              ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.paywall_back))
              }
              Text(
                stringResource(R.string.paywall_title),
                modifier = Modifier.semantics { heading() }.padding(horizontal = 8.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleLarge
              )
            }
            LifetimePaywall(
              price = price,
              premium = isPremium,
              loading = loading,
              pending = pending,
              action = action,
              modifier = Modifier.weight(1f),
              onRetry = { if (!closing) service.refreshPrice() },
              onRestore = { if (!closing) service.restorePurchases() },
              onPurchase = { displayedPrice ->
                if (!closing) service.launchPurchase(this@CommunityActivity, displayedPrice)
              }
            )
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    PremiumProvider.billing.refreshPrice()
  }

  @Composable
  private fun LifetimePaywall(
    price: String?,
    premium: Boolean,
    loading: Boolean,
    pending: Boolean,
    action: PaywallAction,
    modifier: Modifier,
    onRetry: () -> Unit,
    onRestore: () -> Unit,
    onPurchase: (String) -> Unit
  ) {
    val colors = MaterialTheme.colorScheme
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(reveal) { reveal.animateTo(1f, tween(540, easing = LinearEasing)) }

    Column(
      modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(horizontal = 18.dp).padding(top = 8.dp, bottom = 20.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Moonrise(Modifier.reveal(reveal, 0f), centered = true) {
        Column(Modifier.fillMaxWidth().padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
          PremiumMark(premium, reveal)
          Text(
            stringResource(if (premium) R.string.paywall_active else R.string.paywall_lifetime),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            color = Color.White, textAlign = TextAlign.Center
          )
          if (!premium) {
            Text(
              stringResource(R.string.paywall_once),
              modifier = Modifier.padding(top = 4.dp),
              style = MaterialTheme.typography.bodyMedium,
              color = Color(0xFFDEF9FF), textAlign = TextAlign.Center
            )
          }
        }
      }

      GlassPanel(Modifier.fillMaxWidth().reveal(reveal, .12f)) {
        Column(
          Modifier.fillMaxWidth().padding(16.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          if (!premium && !pending) {
            if (price != null) {
              val interaction = remember { MutableInteractionSource() }
              Button(
                onClick = { onPurchase(price) }, enabled = !loading && !action.isBusy,
                interactionSource = interaction,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).pressScale(interaction),
                shape = RoundedCornerShape(24.dp)
              ) {
                Text(
                  stringResource(R.string.paywall_buy, price),
                  style = MaterialTheme.typography.titleMedium,
                  textAlign = TextAlign.Center
                )
              }
            } else {
              Text(
                stringResource(if (loading) R.string.paywall_loading else R.string.paywall_offline),
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                color = colors.onSurfaceVariant
              )
              if (!loading) {
                OutlinedButton(onClick = onRetry, enabled = !action.isBusy, modifier = Modifier.heightIn(min = 48.dp)) {
                  Text(stringResource(R.string.paywall_retry), textAlign = TextAlign.Center)
                }
              }
            }
          }

          val status = when (action) {
            PaywallAction.BUYING -> R.string.paywall_checkout
            PaywallAction.RESTORING -> R.string.paywall_restoring
            PaywallAction.RESTORED -> R.string.paywall_restored.takeIf { premium }
            PaywallAction.NO_PURCHASE -> R.string.paywall_no_purchase.takeUnless { premium || pending }
            PaywallAction.RESTORE_FAILED -> R.string.paywall_restore_failed
            PaywallAction.PURCHASE_FAILED -> R.string.paywall_purchase_failed.takeUnless { premium || pending }
            PaywallAction.PRICE_CHANGED -> R.string.paywall_price_changed.takeUnless { premium || pending }
            PaywallAction.IDLE -> null
          } ?: R.string.paywall_pending.takeIf { pending }
          if (status != null) {
            Text(
              stringResource(status),
              modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
              style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
              color = colors.onSurfaceVariant
            )
          }
          TextButton(onClick = onRestore, enabled = !action.isBusy, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.paywall_restore), textAlign = TextAlign.Center)
          }
        }
      }

      GlassPanel(Modifier.fillMaxWidth().reveal(reveal, .24f)) {
        Column(
          Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Benefit(Icons.Outlined.Edit, R.string.paywall_text_edits)
          Benefit(Icons.Outlined.ContentCut, R.string.paywall_cutouts)
          Benefit(Icons.Outlined.VideoFile, R.string.paywall_video)
          Benefit(Icons.Outlined.Layers, R.string.paywall_unlimited)
          Benefit(Icons.Outlined.Collections, R.string.paywall_imports)
          Benefit(Icons.Outlined.SwapVert, R.string.paywall_scroll)
          Benefit(Icons.Outlined.Image, R.string.paywall_export)
        }
      }
    }
  }

  @Composable
  private fun Benefit(icon: ImageVector, label: Int) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
      Box(Modifier.size(34.dp).background(colors.primaryContainer.copy(alpha = .78f), CircleShape),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = colors.primary)
      }
      Text(stringResource(label), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
    }
  }

  @Composable
  private fun Modifier.pressScale(interaction: MutableInteractionSource): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
      if (pressed) .965f else 1f,
      spring(dampingRatio = .72f, stiffness = Spring.StiffnessMedium), label = "Press"
    )
    return graphicsLayer {
      scaleX = scale
      scaleY = scale
    }
  }

  private fun Modifier.reveal(progress: Animatable<Float, AnimationVector1D>, start: Float) =
    graphicsLayer {
      val amount = FastOutSlowInEasing.transform(((progress.value - start) / .68f).coerceIn(0f, 1f))
      alpha = amount
      translationY = 22.dp.toPx() * (1f - amount)
    }

  @Composable
  private fun PremiumMark(active: Boolean, progress: Animatable<Float, AnimationVector1D>) {
    val colors = MaterialTheme.colorScheme
    val markSize = if (active) 144.dp else 104.dp
    Box(Modifier.size(markSize, markSize * .86f), contentAlignment = Alignment.Center) {
      Canvas(Modifier.fillMaxSize()) {
        // Three rounded glass sheets fan apart as the screen settles.
        val unit = this.size.width / 100f
        val spread = FastOutSlowInEasing.transform(progress.value) * 14f
        val sheet = Path().apply {
          moveTo(-9f, -24f)
          quadraticTo(0f, -29f, 9f, -24f)
          lineTo(41f, -6f)
          quadraticTo(51f, 0f, 41f, 6f)
          lineTo(9f, 24f)
          quadraticTo(0f, 29f, -9f, 24f)
          lineTo(-41f, 6f)
          quadraticTo(-51f, 0f, -41f, -6f)
          close()
        }
        val edge = Brush.linearGradient(
          listOf(Color.White, Color.White.copy(alpha = .28f), Color.White.copy(alpha = .82f)),
          Offset(-28f, -20f), Offset(24f, 23f)
        )
        fun layer(offset: Float, from: Color, to: Color) {
          translate(top = offset) {
            drawPath(sheet, Brush.linearGradient(listOf(from, to), Offset(-32f, -18f), Offset(26f, 20f)))
            drawPath(sheet, edge, style = Stroke(1.2f))
          }
        }
        translate(center.x, center.y) {
          scale(unit, pivot = Offset.Zero) {
            layer(spread, colors.secondaryContainer, colors.secondary.copy(alpha = .68f))
            layer(0f, colors.surface.copy(alpha = .94f), colors.primary.copy(alpha = .62f))
            layer(-spread, colors.primary.copy(alpha = .78f), colors.primary)
          }
        }
      }
      Icon(
        if (active) Icons.Outlined.Check else Icons.Outlined.AutoAwesome, null,
        modifier = Modifier.size(markSize * .3f).graphicsLayer {
          translationY = -markSize.toPx() * .14f * FastOutSlowInEasing.transform(progress.value)
        },
        tint = colors.onPrimary
      )
    }
  }
}
