package app.miraclescroll

import android.app.Application
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.video.VideoActions
import java.io.File

class MiracleScrollApplication : Application() {
  override fun onCreate() {
    super.onCreate()
    PremiumManager.initialize(this)
    VideoActions.cleanup(this)
    // A process death can leave a private editor draft.
    Thread({
      val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
      File(cacheDir, "editor").listFiles()?.forEach {
        if ((it.name.startsWith("gallery-") || it.name.startsWith("editable_")) &&
          it.extension == "png" && it.lastModified() in 1 until cutoff) it.delete()
      }
    }, "Miracle Scroll cache cleanup").start()
  }
}
