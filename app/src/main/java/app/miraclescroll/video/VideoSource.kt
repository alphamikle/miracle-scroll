package app.miraclescroll.video

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Rect
import app.miraclescroll.gallery.GalleryPng
import app.miraclescroll.gallery.sampleFor
import android.net.Uri
import app.miraclescroll.gallery.withPng

internal data class VideoSource(val uri: Uri, val size: FrameSize, val preview: Bitmap) {
  companion object {
    fun read(resolver: ContentResolver, uri: Uri): VideoSource = resolver.withPng(uri) { file, header ->
      require(header.supportsTools)
      val area = Rect(0, 0, header.width, header.height)
      val preview = GalleryPng(file, header, thumbnail = true).use {
        it.decode(area, sampleFor(area, 720, 4096)) {}
      }
      VideoSource(uri, FrameSize(header.width, header.height), preview)
    }
  }

  fun withDecoder(resolver: ContentResolver, draw: (GalleryPng) -> Unit) {
    resolver.withPng(uri) { file, header ->
      require(header.supportsTools && header.width == size.width && header.height == size.height)
      GalleryPng(file, header, video = true).use(draw)
    }
  }
}
