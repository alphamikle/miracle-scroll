package app.miraclescroll.gallery

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.miraclescroll.R
import kotlinx.coroutines.delay

@Composable
internal fun GalleryPlayer(item: GalleryItem, active: Boolean, chrome: Boolean, onTap: () -> Unit) {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
  var position by rememberSaveable(item.key) { mutableIntStateOf(0) }
  var duration by remember(item.key) { mutableIntStateOf(item.duration.toInt()) }
  var playing by rememberSaveable(item.key) { mutableStateOf(true) }
  var seeking by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  var ratio by remember { mutableFloatStateOf(item.width.toFloat().coerceAtLeast(1f) / item.height.coerceAtLeast(1)) }
  var ready by remember { mutableStateOf<MediaPlayer?>(null) }
  val player = remember { MediaPlayer() }
  val play = active && resumed && playing && !seeking
  DisposableEffect(lifecycle, player) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) resumed = true
      if (event == Lifecycle.Event.ON_PAUSE) resumed = false
    }
    lifecycle.addObserver(observer)
    onDispose {
      lifecycle.removeObserver(observer)
      player.release()
    }
  }
  LaunchedEffect(ready, play) {
    val engine = ready ?: return@LaunchedEffect
    if (play) {
      engine.start()
      while (true) {
        position = engine.currentPosition
        delay(150)
      }
    } else if (engine.isPlaying) engine.pause()
  }

  Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
    Box(Modifier.fillMaxWidth().weight(1f).clickable(onClick = onTap), contentAlignment = Alignment.Center) {
      if (failed) {
        Text(stringResource(R.string.gallery_play_error), color = Color.White)
      } else {
        AndroidView(
          modifier = Modifier.aspectRatio(ratio),
          factory = { context ->
            TextureView(context).apply {
              surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                  val surface = Surface(texture)
                  try {
                    player.setSurface(surface)
                    if (ready == null) {
                      player.setOnPreparedListener {
                        duration = it.duration
                        if (it.videoHeight > 0 && it.videoWidth > 0) ratio = it.videoWidth.toFloat() / it.videoHeight
                        if (position > 0) it.seekTo(position)
                        ready = it
                      }
                      player.setOnCompletionListener {
                        playing = false
                        position = duration
                      }
                      player.setOnErrorListener { _, _, _ ->
                        failed = true
                        ready = null
                        true
                      }
                      player.setDataSource(context, item.uri)
                      player.prepareAsync()
                    }
                  } catch (_: Exception) {
                    failed = true
                  } finally { surface.release() }
                }
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                  runCatching { player.setSurface(null) }
                  return true
                }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
              }
            }
          },
          update = { it.keepScreenOn = play }
        )
        if (ready == null) CircularProgressIndicator()
      }
    }
    if (chrome) Row(Modifier.fillMaxWidth().background(Color(0xff0b0f16)).padding(horizontal = 8.dp),
      verticalAlignment = Alignment.CenterVertically) {
      IconButton(onClick = {
        if (position >= duration) {
          position = 0
          player.seekTo(0)
        }
        playing = !playing
      }, enabled = ready != null) {
        if (playing) Icon(Icons.Filled.Pause, stringResource(R.string.gallery_pause), tint = Color.White)
        else Icon(Icons.Filled.PlayArrow, stringResource(R.string.gallery_play), tint = Color.White)
      }
      val seek = stringResource(R.string.gallery_seek)
      Slider(
        value = position.toFloat(), valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
        enabled = ready != null, onValueChange = { seeking = true; position = it.toInt() },
        onValueChangeFinished = {
          ready?.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
          seeking = false
        }, modifier = Modifier.weight(1f).semantics { contentDescription = seek }
      )
      Text("${clock(position.toLong())} / ${clock(duration.toLong())}", Modifier.padding(horizontal = 8.dp),
        color = Color.White, style = MaterialTheme.typography.labelSmall)
    }
  }
}
