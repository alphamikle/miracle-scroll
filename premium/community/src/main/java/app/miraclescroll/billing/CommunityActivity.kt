package app.miraclescroll.billing

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.miraclescroll.ui.theme.*

class CommunityActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent { MiracleScrollTheme { CommunityScreen { finish() } } }
  }
}

@Composable
private fun CommunityScreen(close: () -> Unit) {
  GlassBackdrop {
    Column(
      Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing)
        .widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
      verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
      Moonrise {
        Column(Modifier.padding(horizontal = 22.dp, vertical = 30.dp)) {
          Text("Miracle Scroll", color = Color.White, style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold)
          Text("Community edition", color = Color(0xffc9fff6), style = MaterialTheme.typography.titleMedium)
        }
      }
      Text("All features included", style = MaterialTheme.typography.headlineSmall)
      Text("You can use every Premium tool for free, even offline. No sign-in or purchase is required.")
      GlassPanel {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
          Text("Capture as many sections as your device can handle.")
          Text("Adjust the scroll distance and capture timing.")
          Text("Edit text, crop precisely and cut out up to five sections.")
          Text("Turn screenshots into scrolling videos.")
          Text("Watermarks are off by default. You can add your own in Settings.")
        }
      }
      Button(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Done") }
    }
  }
}
