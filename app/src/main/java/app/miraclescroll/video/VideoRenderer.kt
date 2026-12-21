package app.miraclescroll.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES20.*
import android.opengl.GLUtils
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor

/** A private EGL context on the encoder thread. No display capture or playback clock. */
internal class VideoRenderer(private val plan: ScrollPlan) : Closeable {
  private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
  private var context = EGL14.EGL_NO_CONTEXT
  private var surface = EGL14.EGL_NO_SURFACE
  private var program = 0
  private val texture = IntArray(1)
  private var origin = 0
  private var end = 0
  private var maxRows = 0
  private val options = BitmapFactory.Options().apply {
    inSampleSize = 1
    inPreferredConfig = Bitmap.Config.ARGB_8888
  }
  private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
    .asFloatBuffer().apply {
      put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
      position(0)
    }
  private var range = 0

  fun start(input: Surface) {
    check(EGL14.eglGetCurrentContext() == EGL14.EGL_NO_CONTEXT)
    check(EGL14.eglInitialize(display, null, 0, null, 0))
    val attributes = intArrayOf(
      EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
      EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
      EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
      0x3142, 1, // EGL_RECORDABLE_ANDROID
      EGL14.EGL_NONE
    )
    val configs = arrayOfNulls<EGLConfig>(1)
    check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, IntArray(1), 0))
    val config = checkNotNull(configs[0])
    context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
      intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
    check(context != EGL14.EGL_NO_CONTEXT)
    surface = EGL14.eglCreateWindowSurface(display, config, input, intArrayOf(EGL14.EGL_NONE), 0)
    check(surface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, surface, surface, context))

    program = glCreateProgram()
    attach(GL_VERTEX_SHADER, """
      attribute vec2 position;
      uniform vec2 rows;
      varying highp vec2 uv;
      void main() {
        gl_Position = vec4(position, 0.0, 1.0);
        uv = vec2(0.5 * (position.x + 1.0), rows.x + 0.5 * (1.0 - position.y) * rows.y);
      }
    """)
    attach(GL_FRAGMENT_SHADER, """
      precision highp float;
      varying highp vec2 uv;
      uniform sampler2D image;
      void main() { gl_FragColor = vec4(texture2D(image, uv).rgb, 1.0); }
    """)
    glLinkProgram(program)
    val status = IntArray(1)
    glGetProgramiv(program, GL_LINK_STATUS, status, 0)
    check(status[0] != 0) { glGetProgramInfoLog(program) }
    glUseProgram(program)
    range = glGetUniformLocation(program, "rows")
    val position = glGetAttribLocation(program, "position")
    glEnableVertexAttribArray(position)
    glVertexAttribPointer(position, 2, GL_FLOAT, false, 0, quad)
    glGenTextures(1, texture, 0)
    glBindTexture(GL_TEXTURE_2D, texture[0])
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, status, 0)
    val limit = minOf(status[0], 4096)
    while (plan.image.width / options.inSampleSize >= plan.frame.width * 2 ||
      ceil(plan.image.width.toDouble() / options.inSampleSize) > limit ||
      plan.image.width.toDouble() / options.inSampleSize * plan.frame.height / plan.frame.width > limit - 8) {
      options.inSampleSize *= 2
    }
    maxRows = limit * options.inSampleSize
    val h = minOf(plan.frame.height, ceil(plan.scaledHeight).toInt())
    glViewport(0, (plan.frame.height - h) / 2, plan.frame.width, h)
    glClearColor(0f, 0f, 0f, 1f)
    check(glGetError() == GL_NO_ERROR)
  }

  fun draw(decoder: BitmapRegionDecoder, index: Int) {
    val scale = plan.image.width.toDouble() / plan.frame.width
    val top = plan.offset(index) * scale
    val visible = minOf(plan.image.height.toDouble(), plan.frame.height * scale)
    val sample = options.inSampleSize
    // Refill ahead of the next frame. Sample-aligned origins and a filter margin
    // preserve fractional motion when crossing a texture boundary.
    if (end < plan.image.height && top + visible + sample > end) {
      origin = maxOf(0, floor(top / sample).toInt() - 1) * sample
      end = minOf(plan.image.height, origin + maxRows)
      val bitmap = checkNotNull(decoder.decodeRegion(Rect(0, origin, plan.image.width, end), options))
      try {
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
      } finally {
        bitmap.recycle()
      }
    }
    val span = (end - origin).toDouble()
    glClear(GL_COLOR_BUFFER_BIT)
    glUniform2f(range, ((top - origin) / span).toFloat(), (visible / span).toFloat())
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    check(glGetError() == GL_NO_ERROR)
    check(EGLExt.eglPresentationTimeANDROID(display, surface, plan.timestampNs(index)))
    check(EGL14.eglSwapBuffers(display, surface))
  }

  private fun attach(kind: Int, code: String) {
    val shader = glCreateShader(kind)
    try {
      glShaderSource(shader, code)
      glCompileShader(shader)
      val status = IntArray(1)
      glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
      check(status[0] != 0) { glGetShaderInfoLog(shader) }
      glAttachShader(program, shader)
    } finally {
      glDeleteShader(shader)
    }
  }

  override fun close() {
    if (context != EGL14.EGL_NO_CONTEXT && EGL14.eglGetCurrentContext() == context) {
      glDeleteTextures(1, texture, 0)
      glDeleteProgram(program)
      EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    }
    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
    if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
  }
}
