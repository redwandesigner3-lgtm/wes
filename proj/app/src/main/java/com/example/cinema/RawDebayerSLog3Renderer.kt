package com.example.cinema

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dual-Path OpenGL ES 3.0 / 3.1 Real-Time Cinema GPU Pipeline:
 *
 * 1) Direct RAW_SENSOR Path (OpenGL ES 3.1 Compute Shader):
 *    - Uploads 10/12/14/16-bit Bayer pixels into GL_R16UI.
 *    - 5x5 Malvar-He-Cutler demosaicing -> black/white level -> Kelvin WB -> S-Gamut3.Cine -> Sony S-Log3.
 *
 * 2) Camera2 SurfaceTexture OES Path (OpenGL ES 3.0+ Fragment Shader):
 *    - Guarantees live viewfinder + Photo + Video on ALL Camera2 devices (LIMITED, Front cameras,
 *      secondary lenses, and Android Emulators lacking RAW_SENSOR).
 *    - Converts camera OES frames into S-Log3 / S-Gamut3.Cine FBO so monitoring LUT, Focus Peaking,
 *      Zebras, Histogram, and 10-bit/8-bit MediaCodec recording work uniformly across both pipelines!
 */
class RawDebayerSLog3Renderer(
  private val onHistogramUpdated: (IntArray) -> Unit,
  private val onFrameEncoded: () -> Unit,
  private val onFrameDropped: () -> Unit,
  private val onRendererError: (String) -> Unit,
) {
  companion object {
    private const val TAG = "RawDebayerSLog3Renderer"
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    private const val HIST_WIDTH = 64
    private const val HIST_HEIGHT = 36
  }

  private val glThread = HandlerThread("RawGLDebayerThread").apply { start() }
  private val glHandler = Handler(glThread.looper)

  private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
  private var viewfinderContext: EGLContext = EGL14.EGL_NO_CONTEXT
  private var encoderContext: EGLContext = EGL14.EGL_NO_CONTEXT
  private var viewfinderConfig: EGLConfig? = null
  private var encoderConfig: EGLConfig? = null
  private var encoderConfigIs10Bit = false
  private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var viewfinderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

  private var glMajorVersion = 3
  private var glMinorVersion = 0
  @Volatile private var supportsCompute31 = false
  private val readyLatch = CountDownLatch(1)

  /** Time base (ns) subtracted from camera timestamps before they reach MediaCodec. */
  @Volatile private var recordingTimeBaseNs = 0L

  /** True when the last encoder surface was created from a 10-bit (RGBA1010102) EGL config. */
  @Volatile var encoderSurfaceIs10Bit = false
    private set

  private var viewfinderWidth = 1080
  private var viewfinderHeight = 1920
  private var encoderWidth = 1920
  private var encoderHeight = 1080

  private var rawWidth = 0
  private var rawHeight = 0

  // Shader programs
  private var computeProgram = 0
  private var oesToSLog3Program = 0
  private var renderProgram = 0

  // Textures, FBOs, Geometry
  private var rawTexId = 0
  private var slog3TexId = 0
  private var slog3FboId = 0
  private var oesTexId = 0
  private var histFboId = 0
  private var histTexId = 0
  private var histogramSsboId = 0
  private var quadVboId = 0

  // OES SurfaceTexture for non-RAW / Front / Emulator cameras
  private var oesSurfaceTexture: SurfaceTexture? = null
  private var oesSurface: Surface? = null
  private val oesMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
  private var oesWidth = 1280
  private var oesHeight = 720

  // Compute uniform locations
  private var uRawSizeLoc = -1
  private var uCfaPatternLoc = -1
  private var uBlackLevelLoc = -1
  private var uWhiteLevelLoc = -1
  private var uWbGainsLoc = -1
  private var uExposureGainLoc = -1
  private var uCamToSGamutLoc = -1

  // OES -> S-Log3 uniform locations
  private var uOesTexLoc = -1
  private var uOesMatrixLoc = -1
  private var uOesExpGainLoc = -1
  private var uOesWbTintLoc = -1

  // Monitor / Encoder fragment uniform locations
  private var uSLog3TexLoc = -1
  private var uTexelSizeLoc = -1
  private var uCropScaleLoc = -1
  private var uRotationModeLoc = -1
  private var uMirrorXLoc = -1
  private var uEnableRec709LutLoc = -1
  private var uEnableFocusPeakingLoc = -1
  private var uEnableZebrasLoc = -1
  private var uZebraPhaseLoc = -1

  private val isReleased = AtomicBoolean(false)
  private val isFrameInFlight = AtomicBoolean(false)
  private val isOesRecordingActive = AtomicBoolean(false)
  private val frameCounter = AtomicInteger(0)

  private val zeroHistogramBuffer: IntBuffer =
    ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply {
      for (i in 0 until 256) put(0)
      position(0)
    }

  private val histogramReadback = IntArray(256)
  private val histPixelBuffer: ByteBuffer =
    ByteBuffer.allocateDirect(HIST_WIDTH * HIST_HEIGHT * 4).order(ByteOrder.nativeOrder())

  // Live shader parameters
  @Volatile private var enableRec709Lut = true
  @Volatile private var encodeRec709Mp4 = false
  @Volatile private var enableFocusPeaking = false
  @Volatile private var enableZebras = false
  @Volatile private var viewfinderRotationDeg = 90
  @Volatile private var viewfinderMirrorX = false
  @Volatile private var cfaPattern = 0
  @Volatile private var whiteLevel = 1023f
  @Volatile private var blackLevel = floatArrayOf(64f, 64f, 64f, 64f)
  @Volatile private var wbGains = floatArrayOf(1.8f, 1.0f, 1.5f)
  @Volatile private var exposureGain = 1.0f
  @Volatile private var oesWbTint = floatArrayOf(1.0f, 1.0f, 1.0f)
  @Volatile private var camToSGamutMatrix =
    floatArrayOf(
      1f, 0f, 0f,
      0f, 1f, 0f,
      0f, 0f, 1f,
    )
  @Volatile var onFirstFrameRendered: (() -> Unit)? = null
  private val firstFrameNotified = AtomicBoolean(false)

  fun isCompute31Supported(): Boolean = supportsCompute31

  /** Blocks (max [timeoutMs]) until EGL / shader initialisation finished. */
  fun awaitReady(timeoutMs: Long): Boolean =
    runCatching { readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)

  fun setRecordingTimeBase(baseNs: Long) {
    recordingTimeBaseNs = baseNs
  }

  fun resetFirstFrameFlag() {
    firstFrameNotified.set(false)
  }

  fun setEncodeRec709Mp4(rec709: Boolean) {
    encodeRec709Mp4 = rec709
  }

  fun initialize() {
    glHandler.post {
      if (isReleased.get()) return@post
      try {
        initEgl()
        initPrograms()
        initQuadGeometry()
        initHistogramResources()
      } catch (t: Throwable) {
        Log.e(TAG, "OpenGL ES initialization failed", t)
        onRendererError("OpenGL ES init failed: ${t.message}")
      } finally {
        readyLatch.countDown()
      }
    }
  }

  fun setViewfinderSurface(surface: Surface?, width: Int, height: Int) {
    glHandler.post {
      if (isReleased.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
      if (viewfinderSurface != EGL14.EGL_NO_SURFACE) {
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
        EGL14.eglDestroySurface(eglDisplay, viewfinderSurface)
        viewfinderSurface = EGL14.EGL_NO_SURFACE
      }
      if (surface != null && surface.isValid && viewfinderConfig != null) {
        val attribs = intArrayOf(EGL14.EGL_NONE)
        val created = EGL14.eglCreateWindowSurface(eglDisplay, viewfinderConfig, surface, attribs, 0)
        if (created != null && created != EGL14.EGL_NO_SURFACE) {
          viewfinderSurface = created
          viewfinderWidth = width.coerceAtLeast(1)
          viewfinderHeight = height.coerceAtLeast(1)
        } else {
          Log.e(TAG, "eglCreateWindowSurface failed for viewfinder: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
      }
    }
  }

  fun setEncoderSurface(
    surface: Surface?,
    width: Int,
    height: Int,
    onCreated: ((is10Bit: Boolean) -> Unit)? = null,
  ) {
    glHandler.post {
      if (isReleased.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
      if (encoderSurface != EGL14.EGL_NO_SURFACE) {
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
        EGL14.eglDestroySurface(eglDisplay, encoderSurface)
        encoderSurface = EGL14.EGL_NO_SURFACE
      }
      if (surface != null && surface.isValid) {
        val cfg = encoderConfig ?: viewfinderConfig
        if (cfg != null) {
          val attribs = intArrayOf(EGL14.EGL_NONE)
          var created = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attribs, 0)
          var is10 = cfg !== viewfinderConfig && created != null && created != EGL14.EGL_NO_SURFACE
          if (created == null || created == EGL14.EGL_NO_SURFACE) {
            is10 = false
            // Fallback to 8-bit config if MediaCodec surface rejected 10-bit EGL config
            if (encoderContext != EGL14.EGL_NO_CONTEXT && encoderContext != viewfinderContext) {
              EGL14.eglDestroyContext(eglDisplay, encoderContext)
            }
            encoderConfig = viewfinderConfig
            encoderConfigIs10Bit = false
            encoderContext = viewfinderContext
            created = EGL14.eglCreateWindowSurface(eglDisplay, viewfinderConfig, surface, attribs, 0)
          }
          if (created != null && created != EGL14.EGL_NO_SURFACE) {
            encoderSurface = created
            encoderWidth = width.coerceAtLeast(1)
            encoderHeight = height.coerceAtLeast(1)
            encoderSurfaceIs10Bit = is10 && encoderConfigIs10Bit
            onCreated?.invoke(encoderSurfaceIs10Bit)
          } else {
            Log.e(TAG, "eglCreateWindowSurface failed for encoder: 0x${Integer.toHexString(EGL14.eglGetError())}")
            onRendererError("Encoder EGL surface creation failed")
          }
        }
      }
    }
  }

  fun setOesRecordingActive(active: Boolean) {
    isOesRecordingActive.set(active)
  }

  fun createOesInputSurface(width: Int, height: Int, onSurfaceCreated: (Surface) -> Unit) {
    glHandler.post {
      if (isReleased.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
      EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)

      releaseOesSurfaceInternal()
      oesWidth = width.coerceAtLeast(1)
      oesHeight = height.coerceAtLeast(1)

      val tex = IntArray(1)
      GLES20.glGenTextures(1, tex, 0)
      oesTexId = tex[0]
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
      GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_MIN_FILTER,
        GLES20.GL_LINEAR,
      )
      GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_MAG_FILTER,
        GLES20.GL_LINEAR,
      )
      GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_WRAP_S,
        GLES20.GL_CLAMP_TO_EDGE,
      )
      GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_WRAP_T,
        GLES20.GL_CLAMP_TO_EDGE,
      )

      val st =
        SurfaceTexture(oesTexId).apply {
          setDefaultBufferSize(oesWidth, oesHeight)
          setOnFrameAvailableListener(
            { surfaceTexture -> renderOesFrame(surfaceTexture) },
            glHandler,
          )
        }
      oesSurfaceTexture = st
      val surface = Surface(st)
      oesSurface = surface
      onSurfaceCreated(surface)
    }
  }

  fun releaseOesInputSurface() {
    glHandler.post { releaseOesSurfaceInternal() }
  }

  private fun releaseOesSurfaceInternal() {
    runCatching { oesSurface?.release() }
    oesSurface = null
    runCatching { oesSurfaceTexture?.release() }
    oesSurfaceTexture = null
    if (oesTexId != 0) {
      GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
      oesTexId = 0
    }
  }

  fun updateMonitoringFlags(
    rec709Lut: Boolean,
    focusPeaking: Boolean,
    zebras: Boolean,
    rotationDegrees: Int,
    mirrorHorizontal: Boolean,
  ) {
    enableRec709Lut = rec709Lut
    enableFocusPeaking = focusPeaking
    enableZebras = zebras
    viewfinderRotationDeg = ((rotationDegrees % 360) + 360) % 360
    viewfinderMirrorX = mirrorHorizontal
  }

  fun updateOesAdjustments(evGain: Float, wbKelvin: Int, wbAuto: Boolean) {
    exposureGain = evGain
    if (wbAuto) {
      oesWbTint = floatArrayOf(1.0f, 1.0f, 1.0f)
    } else {
      // Subtle relative Kelvin warmth/coolness balance around 5600K daylight neutral
      val shift = ((wbKelvin - 5600) / 3000f).coerceIn(-1f, 1f)
      oesWbTint = floatArrayOf(1.0f + shift * 0.18f, 1.0f, 1.0f - shift * 0.18f)
    }
  }

  fun updateColorPipelineParams(
    cfaArrangement: Int,
    sensorWhiteLevel: Float,
    sensorBlackLevel: FloatArray,
    channelWbGains: FloatArray,
    evGain: Float,
    camToSGamut3Cine3x3: FloatArray,
  ) {
    cfaPattern = cfaArrangement
    whiteLevel = sensorWhiteLevel
    if (sensorBlackLevel.size == 4) blackLevel = sensorBlackLevel.copyOf()
    if (channelWbGains.size == 3) wbGains = channelWbGains.copyOf()
    exposureGain = evGain
    if (camToSGamut3Cine3x3.size == 9) camToSGamutMatrix = camToSGamut3Cine3x3.copyOf()
  }

  private fun renderOesFrame(st: SurfaceTexture) {
    if (isReleased.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return
    try {
      EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
      st.updateTexImage()
      st.getTransformMatrix(oesMatrix)

      val oesSwapsAxes =
        kotlin.math.abs(oesMatrix[0]) < 0.1f && kotlin.math.abs(oesMatrix[1]) > 0.5f
      val targetFboW = if (oesSwapsAxes) oesHeight else oesWidth
      val targetFboH = if (oesSwapsAxes) oesWidth else oesHeight

      ensureSLog3OutputTexture(targetFboW, targetFboH, attachFbo = true)

      // 1. Render Camera2 OES frame into S-Log3 FBO
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slog3FboId)
      GLES20.glViewport(0, 0, targetFboW, targetFboH)
      GLES20.glUseProgram(oesToSLog3Program)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
      GLES20.glUniform1i(uOesTexLoc, 0)
      GLES20.glUniformMatrix4fv(uOesMatrixLoc, 1, false, oesMatrix, 0)
      GLES20.glUniform1f(uOesExpGainLoc, exposureGain)
      GLES20.glUniform3fv(uOesWbTintLoc, 1, oesWbTint, 0)

      bindQuad()
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
      unbindQuad()
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

      val count = frameCounter.incrementAndGet()
      val recActive = isOesRecordingActive.get()

      if (encoderContext != viewfinderContext) {
        GLES20.glFinish()
      }

      // 2. Render to Encoder Surface when recording
      if (recActive && encoderSurface != EGL14.EGL_NO_SURFACE) {
        if (EGL14.eglMakeCurrent(eglDisplay, encoderSurface, encoderSurface, encoderContext)) {
          val (encW, encH) = queryEglSurfaceSize(encoderSurface, encoderWidth, encoderHeight)
          drawSLog3Quad(
            targetWidth = encW,
            targetHeight = encH,
            rotationDeg = 0,
            mirrorX = false,
            rec709Lut = encodeRec709Mp4,
            focusPeaking = false,
            zebras = false,
            zebraPhase = 0f,
          )
          val ptsNs = st.timestamp - recordingTimeBaseNs
          if (ptsNs >= 0L) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderSurface)
            onFrameEncoded()
          }
        }
      }

      // 3. Render Monitoring Viewfinder Surface using live EGLSurface dimensions
      if (viewfinderSurface != EGL14.EGL_NO_SURFACE) {
        if (EGL14.eglMakeCurrent(eglDisplay, viewfinderSurface, viewfinderSurface, viewfinderContext)) {
          val (vfW, vfH) = queryEglSurfaceSize(viewfinderSurface, viewfinderWidth, viewfinderHeight)
          val effectiveRotDeg = if (oesSwapsAxes) 0 else viewfinderRotationDeg
          drawSLog3Quad(
            targetWidth = vfW,
            targetHeight = vfH,
            rotationDeg = effectiveRotDeg,
            mirrorX = viewfinderMirrorX,
            rec709Lut = enableRec709Lut,
            focusPeaking = enableFocusPeaking,
            zebras = enableZebras,
            zebraPhase = (count % 60) / 60f,
          )
          EGL14.eglSwapBuffers(eglDisplay, viewfinderSurface)
          if (firstFrameNotified.compareAndSet(false, true)) {
            onFirstFrameRendered?.invoke()
          }
        }
      }

      // 4. Lightweight 64x36 FBO histogram readback (~10 Hz)
      if (count % 3 == 0) {
        computeHistogramViaFbo()
      }
    } catch (t: Throwable) {
      Log.e(TAG, "OES frame render failed", t)
    }
  }

  /**
   * Direct RAW_SENSOR path using OpenGL ES 3.1 Compute Shader.
   */
  fun submitRawFrame(
    rawBuffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStrideBytes: Int,
    timestampNs: Long,
    isRecordingEncoderActive: Boolean,
  ) {
    if (isReleased.get() || viewfinderContext == EGL14.EGL_NO_CONTEXT || !supportsCompute31) return
    if (!isFrameInFlight.compareAndSet(false, true)) {
      if (isRecordingEncoderActive) {
        onFrameDropped()
      }
      return
    }

    val expectedRowBytes = width * 2
    val copied = ByteBuffer.allocateDirect(expectedRowBytes * height).order(ByteOrder.nativeOrder())
    val dup = rawBuffer.duplicate()
    if (rowStrideBytes == expectedRowBytes && dup.remaining() >= expectedRowBytes * height) {
      dup.limit(dup.position() + expectedRowBytes * height)
      copied.put(dup)
    } else {
      val rowScratch = ByteArray(expectedRowBytes)
      val basePos = dup.position()
      for (row in 0 until height) {
        val offset = basePos + row * rowStrideBytes
        if (offset + expectedRowBytes <= dup.limit()) {
          dup.position(offset)
          dup.get(rowScratch, 0, expectedRowBytes)
          copied.put(rowScratch)
        }
      }
    }
    copied.flip()

    glHandler.post {
      try {
        if (isReleased.get()) return@post
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
        ensureRawTexture(width, height)
        ensureSLog3OutputTexture(width, height, attachFbo = false)

        GLES30.glBindTexture(GLES20.GL_TEXTURE_2D, rawTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glTexSubImage2D(
          GLES20.GL_TEXTURE_2D,
          0,
          0,
          0,
          width,
          height,
          GLES30.GL_RED_INTEGER,
          GLES30.GL_UNSIGNED_SHORT,
          copied,
        )

        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histogramSsboId)
        zeroHistogramBuffer.position(0)
        GLES30.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 256 * 4, zeroHistogramBuffer)
        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, histogramSsboId)

        GLES20.glUseProgram(computeProgram)
        GLES31.glBindImageTexture(0, rawTexId, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_R16UI)
        GLES31.glBindImageTexture(1, slog3TexId, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)

        GLES20.glUniform2i(uRawSizeLoc, width, height)
        GLES20.glUniform1i(uCfaPatternLoc, cfaPattern)
        GLES20.glUniform4fv(uBlackLevelLoc, 1, blackLevel, 0)
        GLES20.glUniform1f(uWhiteLevelLoc, whiteLevel)
        GLES20.glUniform3fv(uWbGainsLoc, 1, wbGains, 0)
        GLES20.glUniform1f(uExposureGainLoc, exposureGain)
        GLES20.glUniformMatrix3fv(uCamToSGamutLoc, 1, false, transpose3x3(camToSGamutMatrix), 0)

        GLES31.glDispatchCompute((width + 15) / 16, (height + 15) / 16, 1)
        GLES31.glMemoryBarrier(
          GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or
            GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or
            GLES31.GL_SHADER_STORAGE_BARRIER_BIT
        )

        val count = frameCounter.incrementAndGet()
        if (firstFrameNotified.compareAndSet(false, true)) {
          onFirstFrameRendered?.invoke()
        }

        if (encoderContext != viewfinderContext) {
          GLES20.glFinish()
        }

        if (isRecordingEncoderActive && encoderSurface != EGL14.EGL_NO_SURFACE) {
          if (EGL14.eglMakeCurrent(eglDisplay, encoderSurface, encoderSurface, encoderContext)) {
            val (encW, encH) = queryEglSurfaceSize(encoderSurface, encoderWidth, encoderHeight)
            drawSLog3Quad(
              targetWidth = encW,
              targetHeight = encH,
              rotationDeg = 0,
              mirrorX = false,
              rec709Lut = encodeRec709Mp4,
              focusPeaking = false,
              zebras = false,
              zebraPhase = 0f,
            )
            val ptsNs = timestampNs - recordingTimeBaseNs
            if (ptsNs >= 0L) {
              EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, ptsNs)
              EGL14.eglSwapBuffers(eglDisplay, encoderSurface)
              onFrameEncoded()
            }
          }
        }

        if (viewfinderSurface != EGL14.EGL_NO_SURFACE) {
          if (EGL14.eglMakeCurrent(eglDisplay, viewfinderSurface, viewfinderSurface, viewfinderContext)) {
            val (vfW, vfH) = queryEglSurfaceSize(viewfinderSurface, viewfinderWidth, viewfinderHeight)
            drawSLog3Quad(
              targetWidth = vfW,
              targetHeight = vfH,
              rotationDeg = viewfinderRotationDeg,
              mirrorX = viewfinderMirrorX,
              rec709Lut = enableRec709Lut,
              focusPeaking = enableFocusPeaking,
              zebras = enableZebras,
              zebraPhase = (count % 60) / 60f,
            )
            EGL14.eglSwapBuffers(eglDisplay, viewfinderSurface)
            if (firstFrameNotified.compareAndSet(false, true)) {
              onFirstFrameRendered?.invoke()
            }
          }
        }

        if (count % 2 == 0) {
          EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
          GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histogramSsboId)
          val mapped =
            GLES30.glMapBufferRange(
              GLES31.GL_SHADER_STORAGE_BUFFER,
              0,
              256 * 4,
              GLES30.GL_MAP_READ_BIT,
            ) as? ByteBuffer
          if (mapped != null) {
            mapped.order(ByteOrder.nativeOrder()).asIntBuffer().get(histogramReadback)
            GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
            onHistogramUpdated(histogramReadback.copyOf())
          }
        }
      } catch (t: Throwable) {
        Log.e(TAG, "RAW frame processing failed", t)
      } finally {
        isFrameInFlight.set(false)
      }
    }
  }

  private fun computeHistogramViaFbo() {
    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFboId)
    drawSLog3Quad(
      targetWidth = HIST_WIDTH,
      targetHeight = HIST_HEIGHT,
      rotationDeg = 0,
      mirrorX = false,
      rec709Lut = false,
      focusPeaking = false,
      zebras = false,
      zebraPhase = 0f,
    )
    histPixelBuffer.clear()
    GLES20.glReadPixels(
      0,
      0,
      HIST_WIDTH,
      HIST_HEIGHT,
      GLES20.GL_RGBA,
      GLES20.GL_UNSIGNED_BYTE,
      histPixelBuffer,
    )
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

    histogramReadback.fill(0)
    histPixelBuffer.rewind()
    val totalPixels = HIST_WIDTH * HIST_HEIGHT
    for (i in 0 until totalPixels) {
      val r = histPixelBuffer.get().toInt() and 0xFF
      val g = histPixelBuffer.get().toInt() and 0xFF
      val b = histPixelBuffer.get().toInt() and 0xFF
      histPixelBuffer.get() // alpha
      val luma = ((0.2126f * r + 0.7152f * g + 0.0722f * b).toInt()).coerceIn(0, 255)
      histogramReadback[luma]++
    }
    onHistogramUpdated(histogramReadback.copyOf())
  }

  private val surfaceSizeScratch = IntArray(1)

  private fun queryEglSurfaceSize(surface: EGLSurface, fallbackW: Int, fallbackH: Int): Pair<Int, Int> {
    EGL14.eglQuerySurface(eglDisplay, surface, EGL14.EGL_WIDTH, surfaceSizeScratch, 0)
    val w = surfaceSizeScratch[0].takeIf { it > 0 } ?: fallbackW
    EGL14.eglQuerySurface(eglDisplay, surface, EGL14.EGL_HEIGHT, surfaceSizeScratch, 0)
    val h = surfaceSizeScratch[0].takeIf { it > 0 } ?: fallbackH
    return w to h
  }

  private fun drawSLog3Quad(
    targetWidth: Int,
    targetHeight: Int,
    rotationDeg: Int,
    mirrorX: Boolean,
    rec709Lut: Boolean,
    focusPeaking: Boolean,
    zebras: Boolean,
    zebraPhase: Float,
  ) {
    GLES20.glViewport(0, 0, targetWidth, targetHeight)
    GLES20.glClearColor(0f, 0f, 0f, 1f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

    GLES20.glUseProgram(renderProgram)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slog3TexId)
    GLES20.glUniform1i(uSLog3TexLoc, 0)
    GLES20.glUniform2f(uTexelSizeLoc, 1f / rawWidth.coerceAtLeast(1), 1f / rawHeight.coerceAtLeast(1))

    val rotMode =
      when (rotationDeg) {
        90 -> 1
        180 -> 2
        270 -> 3
        else -> 0
      }
    val orientedSrcW = if (rotMode == 1 || rotMode == 3) rawHeight.toFloat() else rawWidth.toFloat()
    val orientedSrcH = if (rotMode == 1 || rotMode == 3) rawWidth.toFloat() else rawHeight.toFloat()
    val srcAspect = orientedSrcW / orientedSrcH.coerceAtLeast(1f)
    val dstAspect = targetWidth.toFloat() / targetHeight.coerceAtLeast(1).toFloat()

    val scaleX: Float
    val scaleY: Float
    if (srcAspect > dstAspect) {
      scaleX = dstAspect / srcAspect
      scaleY = 1f
    } else {
      scaleX = 1f
      scaleY = srcAspect / dstAspect
    }

    GLES20.glUniform2f(uCropScaleLoc, scaleX, scaleY)
    GLES20.glUniform1i(uRotationModeLoc, rotMode)
    GLES20.glUniform1i(uMirrorXLoc, if (mirrorX) 1 else 0)
    GLES20.glUniform1i(uEnableRec709LutLoc, if (rec709Lut) 1 else 0)
    GLES20.glUniform1i(uEnableFocusPeakingLoc, if (focusPeaking) 1 else 0)
    GLES20.glUniform1i(uEnableZebrasLoc, if (zebras) 1 else 0)
    GLES20.glUniform1f(uZebraPhaseLoc, zebraPhase)

    bindQuad()
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    unbindQuad()
  }

  /**
   * Vertex array objects are NOT shared between EGL contexts, and this renderer draws from two
   * contexts (viewfinder + 10-bit encoder). Using a VAO created in one context from the other
   * silently draws nothing (black video). The VBO *is* shared, so bind it explicitly every draw.
   */
  private fun bindQuad() {
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVboId)
    GLES20.glEnableVertexAttribArray(0)
    GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, 0)
    GLES20.glEnableVertexAttribArray(1)
    GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, 8)
  }

  private fun unbindQuad() {
    GLES20.glDisableVertexAttribArray(0)
    GLES20.glDisableVertexAttribArray(1)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
  }

  private fun ensureRawTexture(width: Int, height: Int) {
    if (rawWidth == width && rawHeight == height && rawTexId != 0) return
    if (rawTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(rawTexId), 0)

    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    rawTexId = ids[0]

    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rawTexId)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_R16UI, width, height)
  }

  private fun ensureSLog3OutputTexture(width: Int, height: Int, attachFbo: Boolean) {
    if (rawWidth == width && rawHeight == height && slog3TexId != 0 && (!attachFbo || slog3FboId != 0)) {
      return
    }
    if (slog3FboId != 0) {
      GLES20.glDeleteFramebuffers(1, intArrayOf(slog3FboId), 0)
      slog3FboId = 0
    }
    if (slog3TexId != 0) {
      GLES20.glDeleteTextures(1, intArrayOf(slog3TexId), 0)
      slog3TexId = 0
    }

    rawWidth = width
    rawHeight = height

    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    slog3TexId = ids[0]

    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slog3TexId)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    // Use GL_RGBA8 when attaching to an FBO (100% color-renderable across all ES 3.0/3.1 GPUs & Emulators),
    // and GL_RGBA16F when writing via ES 3.1 Compute imageStore.
    val internalFormat = if (attachFbo) GLES30.GL_RGBA8 else GLES30.GL_RGBA16F
    GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, internalFormat, width, height)

    if (attachFbo) {
      val fbos = IntArray(1)
      GLES20.glGenFramebuffers(1, fbos, 0)
      slog3FboId = fbos[0]
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slog3FboId)
      GLES20.glFramebufferTexture2D(
        GLES20.GL_FRAMEBUFFER,
        GLES20.GL_COLOR_ATTACHMENT0,
        GLES20.GL_TEXTURE_2D,
        slog3TexId,
        0,
      )
      val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
      if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
        Log.e(TAG, "slog3FboId incomplete: 0x${Integer.toHexString(status)}")
      }
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }
  }

  private fun initEgl() {
    eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val version = IntArray(2)
    if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
      throw IllegalStateException("eglInitialize failed")
    }

    // Use standard EGL_OPENGL_ES2_BIT without EGL_RECORDABLE_ANDROID for TextureView compatibility
    viewfinderConfig = chooseEglConfig(8, 8, 8, 8, recordable = false)
      ?: throw IllegalStateException("No valid OpenGL ES RGBA8888 EGLConfig found")

    val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
    viewfinderContext =
      EGL14.eglCreateContext(eglDisplay, viewfinderConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
    if (viewfinderContext == EGL14.EGL_NO_CONTEXT) {
      throw IllegalStateException("eglCreateContext failed")
    }

    // Shared 10-bit EGLContext for MediaCodec Surface (falls back to 8-bit config seamlessly)
    encoderConfig = chooseEglConfig(10, 10, 10, 2, recordable = true)
    encoderConfigIs10Bit = encoderConfig != null
    encoderContext =
      if (encoderConfig != null) {
        EGL14.eglCreateContext(eglDisplay, encoderConfig, viewfinderContext, contextAttribs, 0)
          .takeIf { it != EGL14.EGL_NO_CONTEXT } ?: run {
          encoderConfig = chooseEglConfig(8, 8, 8, 8, recordable = true) ?: viewfinderConfig
          encoderConfigIs10Bit = false
          viewfinderContext
        }
      } else {
        encoderConfig = chooseEglConfig(8, 8, 8, 8, recordable = true) ?: viewfinderConfig
        viewfinderContext
      }

    val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
    pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, viewfinderConfig, pbufferAttribs, 0)
    if (pbufferSurface == EGL14.EGL_NO_SURFACE) {
      throw IllegalStateException("eglCreatePbufferSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
    }
    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)

    val major = IntArray(1)
    val minor = IntArray(1)
    GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
    GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
    glMajorVersion = major[0]
    glMinorVersion = minor[0]
    supportsCompute31 = glMajorVersion > 3 || (glMajorVersion == 3 && glMinorVersion >= 1)
    Log.i(TAG, "Initialized OpenGL ES $glMajorVersion.$glMinorVersion (compute31=$supportsCompute31)")
  }

  private fun chooseEglConfig(r: Int, g: Int, b: Int, a: Int, recordable: Boolean): EGLConfig? =
    chooseEglConfigForApi(r, g, b, a, recordable, EGL_OPENGL_ES3_BIT_KHR)
      ?: chooseEglConfigForApi(r, g, b, a, recordable, EGL14.EGL_OPENGL_ES2_BIT)

  private fun chooseEglConfigForApi(
    r: Int,
    g: Int,
    b: Int,
    a: Int,
    recordable: Boolean,
    renderableBit: Int,
  ): EGLConfig? {
    val surfaceType =
      if (recordable) EGL14.EGL_WINDOW_BIT
      else (EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT)
    val attribList =
      if (recordable) {
        intArrayOf(
          EGL14.EGL_RED_SIZE, r,
          EGL14.EGL_GREEN_SIZE, g,
          EGL14.EGL_BLUE_SIZE, b,
          EGL14.EGL_ALPHA_SIZE, a,
          EGL14.EGL_SURFACE_TYPE, surfaceType,
          EGL14.EGL_RENDERABLE_TYPE, renderableBit,
          EGL_RECORDABLE_ANDROID, 1,
          EGL14.EGL_NONE,
        )
      } else {
        intArrayOf(
          EGL14.EGL_RED_SIZE, r,
          EGL14.EGL_GREEN_SIZE, g,
          EGL14.EGL_BLUE_SIZE, b,
          EGL14.EGL_ALPHA_SIZE, a,
          EGL14.EGL_SURFACE_TYPE, surfaceType,
          EGL14.EGL_RENDERABLE_TYPE, renderableBit,
          EGL14.EGL_NONE,
        )
      }
    val configs = arrayOfNulls<EGLConfig>(1)
    val numConfigs = IntArray(1)
    val ok = EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
    return if (ok && numConfigs[0] > 0) configs[0] else null
  }

  private fun initPrograms() {
    // 1. Compute Shader (OpenGL ES 3.1 only)
    if (supportsCompute31) {
      runCatching {
        val cs = compileShader(GLES31.GL_COMPUTE_SHADER, COMPUTE_BAYER_TO_SLOG3_SHADER)
        computeProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(computeProgram, cs)
        GLES20.glLinkProgram(computeProgram)
        checkProgramLink(computeProgram, "Compute")
        GLES20.glDeleteShader(cs)

        uRawSizeLoc = GLES20.glGetUniformLocation(computeProgram, "uRawSize")
        uCfaPatternLoc = GLES20.glGetUniformLocation(computeProgram, "uCfaPattern")
        uBlackLevelLoc = GLES20.glGetUniformLocation(computeProgram, "uBlackLevel")
        uWhiteLevelLoc = GLES20.glGetUniformLocation(computeProgram, "uWhiteLevel")
        uWbGainsLoc = GLES20.glGetUniformLocation(computeProgram, "uWbGains")
        uExposureGainLoc = GLES20.glGetUniformLocation(computeProgram, "uExposureGain")
        uCamToSGamutLoc = GLES20.glGetUniformLocation(computeProgram, "uCamToSGamut3Cine")
      }.onFailure {
        Log.w(TAG, "Compute shader unavailable on this GPU driver", it)
        supportsCompute31 = false
        computeProgram = 0
      }
    }

    // 2. OES SurfaceTexture -> S-Log3 RGBA16F Program (ESSL 3.00 with ESSL 1.00 driver fallback)
    oesToSLog3Program =
      runCatching {
        val oesVs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_OES_SHADER)
        val oesFs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_OES_TO_SLOG3_SHADER)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, oesVs)
        GLES20.glAttachShader(prog, oesFs)
        GLES20.glLinkProgram(prog)
        checkProgramLink(prog, "OesToSLog3")
        GLES20.glDeleteShader(oesVs)
        GLES20.glDeleteShader(oesFs)
        prog
      }.getOrElse {
        Log.w(TAG, "ESSL 3.0 OES shader unsupported, falling back to ESSL 1.0 OES", it)
        val oesVs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_OES_SHADER_ES1)
        val oesFs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_OES_TO_SLOG3_SHADER_ES1)
        val prog = GLES20.glCreateProgram()
        GLES20.glBindAttribLocation(prog, 0, "aPos")
        GLES20.glBindAttribLocation(prog, 1, "aTexCoord")
        GLES20.glAttachShader(prog, oesVs)
        GLES20.glAttachShader(prog, oesFs)
        GLES20.glLinkProgram(prog)
        checkProgramLink(prog, "OesToSLog3_ES1")
        GLES20.glDeleteShader(oesVs)
        GLES20.glDeleteShader(oesFs)
        prog
      }

    uOesTexLoc = GLES20.glGetUniformLocation(oesToSLog3Program, "uOesTex")
    uOesMatrixLoc = GLES20.glGetUniformLocation(oesToSLog3Program, "uOesMatrix")
    uOesExpGainLoc = GLES20.glGetUniformLocation(oesToSLog3Program, "uOesExpGain")
    uOesWbTintLoc = GLES20.glGetUniformLocation(oesToSLog3Program, "uOesWbTint")

    // 3. Shared Monitor & Encoder Quad Render Program (OpenGL ES 3.0+)
    val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_QUAD_SHADER)
    val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_MONITOR_SHADER)
    renderProgram = GLES20.glCreateProgram()
    GLES20.glAttachShader(renderProgram, vs)
    GLES20.glAttachShader(renderProgram, fs)
    GLES20.glLinkProgram(renderProgram)
    checkProgramLink(renderProgram, "Render")
    GLES20.glDeleteShader(vs)
    GLES20.glDeleteShader(fs)

    uSLog3TexLoc = GLES20.glGetUniformLocation(renderProgram, "uSLog3Tex")
    uTexelSizeLoc = GLES20.glGetUniformLocation(renderProgram, "uTexelSize")
    uCropScaleLoc = GLES20.glGetUniformLocation(renderProgram, "uCropScale")
    uRotationModeLoc = GLES20.glGetUniformLocation(renderProgram, "uRotationMode")
    uMirrorXLoc = GLES20.glGetUniformLocation(renderProgram, "uMirrorX")
    uEnableRec709LutLoc = GLES20.glGetUniformLocation(renderProgram, "uEnableRec709Lut")
    uEnableFocusPeakingLoc = GLES20.glGetUniformLocation(renderProgram, "uEnableFocusPeaking")
    uEnableZebrasLoc = GLES20.glGetUniformLocation(renderProgram, "uEnableZebras")
    uZebraPhaseLoc = GLES20.glGetUniformLocation(renderProgram, "uZebraPhase")
  }

  private fun initQuadGeometry() {
    val quadVertices =
      floatArrayOf(
        // posX, posY, texU, texV
        -1f, -1f, 0f, 1f,
        1f, -1f, 1f, 1f,
        -1f, 1f, 0f, 0f,
        1f, 1f, 1f, 0f,
      )
    val buf: FloatBuffer =
      ByteBuffer.allocateDirect(quadVertices.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(quadVertices)
    buf.position(0)

    val vbo = IntArray(1)
    GLES20.glGenBuffers(1, vbo, 0)
    quadVboId = vbo[0]
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVboId)
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, quadVertices.size * 4, buf, GLES20.GL_STATIC_DRAW)
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
  }

  private fun initHistogramResources() {
    if (supportsCompute31) {
      val ssbo = IntArray(1)
      GLES20.glGenBuffers(1, ssbo, 0)
      histogramSsboId = ssbo[0]
      GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histogramSsboId)
      zeroHistogramBuffer.position(0)
      GLES20.glBufferData(
        GLES31.GL_SHADER_STORAGE_BUFFER,
        256 * 4,
        zeroHistogramBuffer,
        GLES30.GL_DYNAMIC_READ,
      )
      GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
    }

    // Lightweight 64x36 RGBA8 FBO for ES 3.0 / OES histogram readback
    val tex = IntArray(1)
    val fbo = IntArray(1)
    GLES20.glGenTextures(1, tex, 0)
    GLES20.glGenFramebuffers(1, fbo, 0)
    histTexId = tex[0]
    histFboId = fbo[0]
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, histTexId)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D,
      0,
      GLES20.GL_RGBA,
      HIST_WIDTH,
      HIST_HEIGHT,
      0,
      GLES20.GL_RGBA,
      GLES20.GL_UNSIGNED_BYTE,
      null,
    )
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFboId)
    GLES20.glFramebufferTexture2D(
      GLES20.GL_FRAMEBUFFER,
      GLES20.GL_COLOR_ATTACHMENT0,
      GLES20.GL_TEXTURE_2D,
      histTexId,
      0,
    )
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
  }

  private fun compileShader(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == 0) {
      val log = GLES20.glGetShaderInfoLog(shader)
      GLES20.glDeleteShader(shader)
      throw IllegalStateException("Shader compile failed: $log")
    }
    return shader
  }

  private fun checkProgramLink(program: Int, label: String) {
    val status = IntArray(1)
    GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
    if (status[0] == 0) {
      val log = GLES20.glGetProgramInfoLog(program)
      throw IllegalStateException("$label program link failed: $log")
    }
  }

  private fun transpose3x3(m: FloatArray): FloatArray =
    floatArrayOf(
      m[0], m[3], m[6],
      m[1], m[4], m[7],
      m[2], m[5], m[8],
    )

  fun release() {
    if (!isReleased.compareAndSet(false, true)) return
    glHandler.post {
      if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, viewfinderContext)
        releaseOesSurfaceInternal()
        if (rawTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(rawTexId), 0)
        if (slog3TexId != 0) GLES20.glDeleteTextures(1, intArrayOf(slog3TexId), 0)
        if (histTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(histTexId), 0)
        if (slog3FboId != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(slog3FboId), 0)
        if (histFboId != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(histFboId), 0)
        if (histogramSsboId != 0) GLES20.glDeleteBuffers(1, intArrayOf(histogramSsboId), 0)
        if (quadVboId != 0) GLES20.glDeleteBuffers(1, intArrayOf(quadVboId), 0)
            if (computeProgram != 0) GLES20.glDeleteProgram(computeProgram)
        if (oesToSLog3Program != 0) GLES20.glDeleteProgram(oesToSLog3Program)
        if (renderProgram != 0) GLES20.glDeleteProgram(renderProgram)

        EGL14.eglMakeCurrent(
          eglDisplay,
          EGL14.EGL_NO_SURFACE,
          EGL14.EGL_NO_SURFACE,
          EGL14.EGL_NO_CONTEXT,
        )
        if (viewfinderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, viewfinderSurface)
        if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, encoderSurface)
        if (pbufferSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
        if (encoderContext != EGL14.EGL_NO_CONTEXT && encoderContext != viewfinderContext) {
          EGL14.eglDestroyContext(eglDisplay, encoderContext)
        }
        if (viewfinderContext != EGL14.EGL_NO_CONTEXT) {
          EGL14.eglDestroyContext(eglDisplay, viewfinderContext)
        }
        EGL14.eglTerminate(eglDisplay)
      }
      eglDisplay = EGL14.EGL_NO_DISPLAY
      viewfinderContext = EGL14.EGL_NO_CONTEXT
      encoderContext = EGL14.EGL_NO_CONTEXT
      glThread.quitSafely()
    }
  }

  private val COMPUTE_BAYER_TO_SLOG3_SHADER =
    """
    #version 310 es
    layout(local_size_x = 16, local_size_y = 16) in;

    layout(r16ui, binding = 0) uniform readonly highp uimage2D uRawInput;
    layout(rgba16f, binding = 1) uniform writeonly highp image2D uSLog3Output;
    layout(std430, binding = 2) buffer HistogramBuffer {
        uint bins[256];
    } uHistogram;

    uniform ivec2 uRawSize;
    uniform int uCfaPattern;
    uniform vec4 uBlackLevel;
    uniform float uWhiteLevel;
    uniform vec3 uWbGains;
    uniform float uExposureGain;
    uniform mat3 uCamToSGamut3Cine;

    int getChannelType(ivec2 pos) {
        int px = pos.x & 1;
        int py = pos.y & 1;
        int quadIdx = (py << 1) | px;
        if (uCfaPattern == 0) {
            return quadIdx;
        } else if (uCfaPattern == 1) {
            int map1[4] = int[4](1, 0, 3, 2);
            return map1[quadIdx];
        } else if (uCfaPattern == 2) {
            int map2[4] = int[4](2, 3, 0, 1);
            return map2[quadIdx];
        } else {
            int map3[4] = int[4](3, 2, 1, 0);
            return map3[quadIdx];
        }
    }

    float fetchNormalizedRaw(ivec2 pos) {
        ivec2 p = clamp(pos, ivec2(0), uRawSize - ivec2(1));
        uint rawVal = imageLoad(uRawInput, p).r;
        int quadIdx = ((p.y & 1) << 1) | (p.x & 1);
        float bl = uBlackLevel[quadIdx];
        float denom = max(1.0, uWhiteLevel - bl);
        return max(0.0, (float(rawVal) - bl) / denom);
    }

    vec3 demosaicMalvarHeCutler(ivec2 p) {
        float c  = fetchNormalizedRaw(p);
        float n1 = fetchNormalizedRaw(p + ivec2(0, -1));
        float s1 = fetchNormalizedRaw(p + ivec2(0,  1));
        float w1 = fetchNormalizedRaw(p + ivec2(-1, 0));
        float e1 = fetchNormalizedRaw(p + ivec2( 1, 0));

        float n2 = fetchNormalizedRaw(p + ivec2(0, -2));
        float s2 = fetchNormalizedRaw(p + ivec2(0,  2));
        float w2 = fetchNormalizedRaw(p + ivec2(-2, 0));
        float e2 = fetchNormalizedRaw(p + ivec2( 2, 0));

        float nw = fetchNormalizedRaw(p + ivec2(-1, -1));
        float ne = fetchNormalizedRaw(p + ivec2( 1, -1));
        float sw = fetchNormalizedRaw(p + ivec2(-1,  1));
        float se = fetchNormalizedRaw(p + ivec2( 1,  1));

        int ch = getChannelType(p);
        vec3 rgb;

        if (ch == 0) {
            float g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
            float b = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
            rgb = vec3(c, g, b);
        } else if (ch == 3) {
            float g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
            float r = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
            rgb = vec3(r, g, c);
        } else if (ch == 1) {
            float r = (5.0 * c + 4.0 * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5 * (n2 + s2)) * 0.125;
            float b = (5.0 * c + 4.0 * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5 * (w2 + e2)) * 0.125;
            rgb = vec3(r, c, b);
        } else {
            float r = (5.0 * c + 4.0 * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5 * (w2 + e2)) * 0.125;
            float b = (5.0 * c + 4.0 * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5 * (n2 + s2)) * 0.125;
            rgb = vec3(r, c, b);
        }

        return max(vec3(0.0), rgb);
    }

    float channelToSLog3(float x) {
        float xc = max(0.0, x);
        if (xc >= 0.01125000) {
            float logTerm = log((xc + 0.01) / (0.18 + 0.01)) / log(10.0);
            return clamp((420.0 + logTerm * 261.5) / 1023.0, 0.0, 1.0);
        } else {
            float slope = (171.2102946929 - 95.0) / 0.01125000;
            return clamp((xc * slope + 95.0) / 1023.0, 0.0, 1.0);
        }
    }

    vec3 linearToSLog3(vec3 rgb) {
        return vec3(
            channelToSLog3(rgb.r),
            channelToSLog3(rgb.g),
            channelToSLog3(rgb.b)
        );
    }

    void main() {
        ivec2 p = ivec2(gl_GlobalInvocationID.xy);
        if (p.x >= uRawSize.x || p.y >= uRawSize.y) return;

        vec3 camRgb = demosaicMalvarHeCutler(p);
        vec3 balancedRgb = camRgb * uWbGains * uExposureGain;
        vec3 sGamut3CineLinear = max(vec3(0.0), uCamToSGamut3Cine * balancedRgb);
        vec3 slog3 = linearToSLog3(sGamut3CineLinear);

        imageStore(uSLog3Output, p, vec4(slog3, 1.0));

        if ((p.x & 3) == 0 && (p.y & 3) == 0) {
            float luma = dot(slog3, vec3(0.2126, 0.7152, 0.0722));
            uint bin = uint(clamp(luma * 255.0, 0.0, 255.0));
            atomicAdd(uHistogram.bins[bin], 1u);
        }
    }
    """.trimIndent()

  private val VERTEX_OES_SHADER =
    """
    #version 300 es
    layout(location = 0) in vec2 aPos;
    layout(location = 1) in vec2 aTexCoord;

    uniform mat4 uOesMatrix;
    out vec2 vTexCoord;

    void main() {
        gl_Position = vec4(aPos.x, -aPos.y, 0.0, 1.0);
        // Flip Y from top-down quad UV to GL bottom-up UV before applying SurfaceTexture stMatrix
        vec4 glUv = vec4(aTexCoord.x, 1.0 - aTexCoord.y, 0.0, 1.0);
        vTexCoord = (uOesMatrix * glUv).xy;
    }
    """.trimIndent()

  private val FRAGMENT_OES_TO_SLOG3_SHADER =
    """
    #version 300 es
    #extension GL_OES_EGL_image_external_essl3 : require
    precision highp float;

    in vec2 vTexCoord;
    out vec4 fragColor;

    uniform samplerExternalOES uOesTex;
    uniform float uOesExpGain;
    uniform vec3 uOesWbTint;

    const mat3 M_REC709_TO_XYZ = mat3(
        0.4124564, 0.2126729, 0.0193339,
        0.3575761, 0.7151522, 0.1191920,
        0.1804375, 0.0721750, 0.9503041
    );

    const mat3 M_XYZ_TO_SGAMUT3CINE = mat3(
         1.84677897, -0.44415326,  0.04085542,
        -0.52598612,  1.25944290,  0.01564089,
        -0.21054521,  0.14939997,  0.86820725
    );

    float srgbToLinear(float c) {
        return (c <= 0.04045) ? (c / 12.92) : pow((c + 0.055) / 1.055, 2.4);
    }

    float channelToSLog3(float x) {
        float xc = max(0.0, x);
        if (xc >= 0.01125000) {
            float logTerm = log((xc + 0.01) / (0.18 + 0.01)) / log(10.0);
            return clamp((420.0 + logTerm * 261.5) / 1023.0, 0.0, 1.0);
        } else {
            float slope = (171.2102946929 - 95.0) / 0.01125000;
            return clamp((xc * slope + 95.0) / 1023.0, 0.0, 1.0);
        }
    }

    void main() {
        vec3 srgb = texture(uOesTex, vTexCoord).rgb;
        vec3 lin709 = vec3(srgbToLinear(srgb.r), srgbToLinear(srgb.g), srgbToLinear(srgb.b));
        vec3 graded = max(vec3(0.0), lin709 * uOesWbTint * uOesExpGain);
        vec3 linSGamut = max(vec3(0.0), M_XYZ_TO_SGAMUT3CINE * (M_REC709_TO_XYZ * graded));
        vec3 slog3 = vec3(
            channelToSLog3(linSGamut.r),
            channelToSLog3(linSGamut.g),
            channelToSLog3(linSGamut.b)
        );
        fragColor = vec4(slog3, 1.0);
    }
    """.trimIndent()

  private val VERTEX_OES_SHADER_ES1 =
    """
    attribute vec2 aPos;
    attribute vec2 aTexCoord;

    uniform mat4 uOesMatrix;
    varying vec2 vTexCoord;

    void main() {
        gl_Position = vec4(aPos.x, -aPos.y, 0.0, 1.0);
        vec4 glUv = vec4(aTexCoord.x, 1.0 - aTexCoord.y, 0.0, 1.0);
        vTexCoord = (uOesMatrix * glUv).xy;
    }
    """.trimIndent()

  private val FRAGMENT_OES_TO_SLOG3_SHADER_ES1 =
    """
    #extension GL_OES_EGL_image_external : require
    precision highp float;

    varying vec2 vTexCoord;

    uniform samplerExternalOES uOesTex;
    uniform float uOesExpGain;
    uniform vec3 uOesWbTint;

    float srgbToLinear(float c) {
        return (c <= 0.04045) ? (c / 12.92) : pow((c + 0.055) / 1.055, 2.4);
    }

    float channelToSLog3(float x) {
        float xc = max(0.0, x);
        if (xc >= 0.01125000) {
            float logTerm = log((xc + 0.01) / (0.18 + 0.01)) / log(10.0);
            return clamp((420.0 + logTerm * 261.5) / 1023.0, 0.0, 1.0);
        } else {
            float slope = (171.2102946929 - 95.0) / 0.01125000;
            return clamp((xc * slope + 95.0) / 1023.0, 0.0, 1.0);
        }
    }

    void main() {
        vec3 srgb = texture2D(uOesTex, vTexCoord).rgb;
        vec3 lin709 = vec3(srgbToLinear(srgb.r), srgbToLinear(srgb.g), srgbToLinear(srgb.b));
        vec3 graded = max(vec3(0.0), lin709 * uOesWbTint * uOesExpGain);
        mat3 rec709ToXyz = mat3(
            0.4124564, 0.2126729, 0.0193339,
            0.3575761, 0.7151522, 0.1191920,
            0.1804375, 0.0721750, 0.9503041
        );
        mat3 xyzToSGamut = mat3(
             1.84677897, -0.44415326,  0.04085542,
            -0.52598612,  1.25944290,  0.01564089,
            -0.21054521,  0.14939997,  0.86820725
        );
        vec3 linSGamut = max(vec3(0.0), xyzToSGamut * (rec709ToXyz * graded));
        gl_FragColor = vec4(
            channelToSLog3(linSGamut.r),
            channelToSLog3(linSGamut.g),
            channelToSLog3(linSGamut.b),
            1.0
        );
    }
    """.trimIndent()

  private val VERTEX_QUAD_SHADER =
    """
    #version 300 es
    layout(location = 0) in vec2 aPos;
    layout(location = 1) in vec2 aTexCoord;

    uniform vec2 uCropScale;
    uniform int uRotationMode;
    uniform int uMirrorX;

    out vec2 vTexCoord;

    void main() {
        gl_Position = vec4(aPos, 0.0, 1.0);
        vec2 tc = aTexCoord;
        if (uMirrorX == 1) {
            tc.x = 1.0 - tc.x;
        }
        vec2 centered = (tc - 0.5) * uCropScale + 0.5;
        if (uRotationMode == 1) {
            vTexCoord = vec2(centered.y, 1.0 - centered.x);
        } else if (uRotationMode == 2) {
            vTexCoord = vec2(1.0 - centered.x, 1.0 - centered.y);
        } else if (uRotationMode == 3) {
            vTexCoord = vec2(1.0 - centered.y, centered.x);
        } else {
            vTexCoord = centered;
        }
    }
    """.trimIndent()

  private val FRAGMENT_MONITOR_SHADER =
    """
    #version 300 es
    precision highp float;

    in vec2 vTexCoord;
    out vec4 fragColor;

    uniform sampler2D uSLog3Tex;
    uniform vec2 uTexelSize;
    uniform int uEnableRec709Lut;
    uniform int uEnableFocusPeaking;
    uniform int uEnableZebras;
    uniform float uZebraPhase;

    float sLog3ToLinear(float y) {
        float code = y * 1023.0;
        if (code >= 171.2102946929) {
            return pow(10.0, (code - 420.0) / 261.5) * (0.18 + 0.01) - 0.01;
        } else {
            return (code - 95.0) * (0.01125000 / (171.2102946929 - 95.0));
        }
    }

    vec3 sLog3VecToLinear(vec3 c) {
        return vec3(sLog3ToLinear(c.r), sLog3ToLinear(c.g), sLog3ToLinear(c.b));
    }

    const mat3 M_SGAMUT3CINE_TO_XYZ = mat3(
         0.59908392,  0.21507582, -0.03885896,
         0.24892552,  0.88506850, -0.03853335,
         0.10244649, -0.10014432,  1.16644558
    );

    const mat3 M_XYZ_TO_REC709 = mat3(
         3.2404542, -0.9692660,  0.0556434,
        -1.5371385,  1.8760108, -0.2040259,
        -0.4985314,  0.0415560,  1.0572252
    );

    vec3 filmicToneMap(vec3 x) {
        vec3 v = max(vec3(0.0), x * 1.35);
        return (v * (2.51 * v + 0.03)) / (v * (2.43 * v + 0.59) + 0.14);
    }

    float rec709Oetf(float l) {
        float c = clamp(l, 0.0, 1.0);
        return (c < 0.018) ? (4.5 * c) : (1.099 * pow(c, 0.45) - 0.099);
    }

    vec3 applyRec709MonitoringLut(vec3 slog3) {
        vec3 linSGamut = sLog3VecToLinear(slog3);
        vec3 linXyz = M_SGAMUT3CINE_TO_XYZ * linSGamut;
        vec3 linRec709 = M_XYZ_TO_REC709 * linXyz;
        vec3 mapped = filmicToneMap(linRec709);
        return vec3(rec709Oetf(mapped.r), rec709Oetf(mapped.g), rec709Oetf(mapped.b));
    }

    float sampleLuma(vec2 uv) {
        vec3 s = texture(uSLog3Tex, uv).rgb;
        return dot(s, vec3(0.2126, 0.7152, 0.0722));
    }

    void main() {
        vec3 slog3 = texture(uSLog3Tex, vTexCoord).rgb;
        vec3 outColor = (uEnableRec709Lut == 1) ? applyRec709MonitoringLut(slog3) : slog3;

        if (uEnableFocusPeaking == 1) {
            float tl = sampleLuma(vTexCoord + vec2(-uTexelSize.x, -uTexelSize.y));
            float tc = sampleLuma(vTexCoord + vec2(          0.0, -uTexelSize.y));
            float tr = sampleLuma(vTexCoord + vec2( uTexelSize.x, -uTexelSize.y));
            float ml = sampleLuma(vTexCoord + vec2(-uTexelSize.x,           0.0));
            float mr = sampleLuma(vTexCoord + vec2( uTexelSize.x,           0.0));
            float bl = sampleLuma(vTexCoord + vec2(-uTexelSize.x,  uTexelSize.y));
            float bc = sampleLuma(vTexCoord + vec2(          0.0,  uTexelSize.y));
            float br = sampleLuma(vTexCoord + vec2( uTexelSize.x,  uTexelSize.y));

            float gx = (tr + 2.0 * mr + br) - (tl + 2.0 * ml + bl);
            float gy = (bl + 2.0 * bc + br) - (tl + 2.0 * tc + tr);
            float grad = sqrt(gx * gx + gy * gy);
            if (grad > 0.14) {
                outColor = mix(outColor, vec3(0.15, 0.92, 0.90), clamp((grad - 0.14) * 5.0, 0.4, 0.95));
            }
        }

        if (uEnableZebras == 1) {
            float slogLuma = dot(slog3, vec3(0.2126, 0.7152, 0.0722));
            if (slogLuma >= 0.90) {
                float stripe = fract((gl_FragCoord.x + gl_FragCoord.y) * 0.06 + uZebraPhase);
                if (stripe < 0.45) {
                    outColor = mix(outColor, vec3(1.0, 0.25, 0.15), 0.78);
                }
            }
        }

        fragColor = vec4(outColor, 1.0);
    }
    """.trimIndent()
}
