package com.example.cinema

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.BlackLevelPattern
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

/**
 * Dual-Path Camera2 Manager supporting both:
 *  1) Direct RAW_SENSOR Pipeline (zero ISP, TEMPLATE_MANUAL) on FULL / LEVEL_3 + RAW devices.
 *  2) OpenGL SurfaceTexture OES Pipeline + JPEG ImageReader on Front cameras, LIMITED devices,
 *     and Android Emulators so live preview, Photo capture, and Video recording ALWAYS work.
 */
class RawCamera2Manager(
  context: Context,
  private val renderer: RawDebayerSLog3Renderer,
  private val encoder: TenBitVideoEncoder,
) {
  companion object {
    private const val TAG = "RawCamera2Manager"
    private const val RAW_IMAGE_READER_MAX_IMAGES = 6

    private val M_BRADFORD_D50_TO_D65 =
      floatArrayOf(
        0.9555766f, -0.0230393f, 0.0631636f,
        -0.0282895f, 1.0099416f, 0.0210077f,
        0.0122982f, -0.0204830f, 1.3299098f,
      )

    private val M_XYZ_D65_TO_SGAMUT3_CINE =
      floatArrayOf(
        1.84677897f, -0.52598612f, -0.21054521f,
        -0.44415326f, 1.25944290f, 0.14939997f,
        0.04085542f, 0.01564089f, 0.86820725f,
      )
  }

  private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
  private val cameraThread = HandlerThread("Camera2RawPipelineThread").apply { start() }
  private val cameraHandler = Handler(cameraThread.looper)
  private val cameraExecutor = Executor { runnable -> cameraHandler.post(runnable) }

  // RAW frames are processed on their own thread so that heavy copies / GPU uploads never delay
  // Camera2 state callbacks, and so images and capture results can be paired deterministically.
  private val rawThread = HandlerThread("Camera2RawFrameThread").apply { start() }
  private val rawHandler = Handler(rawThread.looper)
  private val pendingLock = Any()
  private val pendingImages = LinkedHashMap<Long, Image>()
  private val pendingResults = LinkedHashMap<Long, TotalCaptureResult>()
  @Volatile private var activeCaps: CameraRawCapabilities? = null
  @Volatile private var jpegInSession = false

  private val _capabilities = MutableStateFlow<CameraRawCapabilities?>(null)
  val capabilities: StateFlow<CameraRawCapabilities?> = _capabilities.asStateFlow()

  private val _hardwareStatusMessage = MutableStateFlow<String?>(null)
  val hardwareStatusMessage: StateFlow<String?> = _hardwareStatusMessage.asStateFlow()

  private val _availableLenses = MutableStateFlow(Pair(false, false)) // (hasBack, hasFront)
  val availableLenses: StateFlow<Pair<Boolean, Boolean>> = _availableLenses.asStateFlow()

  private var backCameraId: String? = null
  private var frontCameraId: String? = null
  private var activeCameraId: String? = null
  private var activeCharacteristics: CameraCharacteristics? = null
  private var cameraDevice: CameraDevice? = null
  private var captureSession: CameraCaptureSession? = null
  private var rawImageReader: ImageReader? = null
  private var jpegImageReader: ImageReader? = null
  private var oesPreviewSurface: Surface? = null

  private val isOpen = AtomicBoolean(false)
  private val isUsingRawStream = AtomicBoolean(false)
  private val isRecordingRawDng = AtomicBoolean(false)
  private val isRecordingHevc = AtomicBoolean(false)
  private val pendingRawPhotoSave = AtomicBoolean(false)

  private var onPhotoSavedCallback: ((String) -> Unit)? = null
  @Volatile private var latestCaptureResult: TotalCaptureResult? = null
  @Volatile private var currentControlState = CinemaControlState()
  private var onPipelineSelectedCallback: ((Boolean) -> Unit)? = null
  private var rawWatchdogRunnable: Runnable? = null

  fun inspectCapabilities(requestedLens: CameraLens = currentControlState.cameraLens): CameraRawCapabilities? {
    val camIds = runCatching { cameraManager.cameraIdList }.getOrDefault(emptyArray())
    if (camIds.isEmpty()) {
      _hardwareStatusMessage.value = "No Camera2 devices reported on this device."
      return null
    }

    var bestBack: Pair<CameraRawCapabilities, CameraCharacteristics>? = null
    var bestFront: Pair<CameraRawCapabilities, CameraCharacteristics>? = null

    for (id in camIds) {
      val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
      val capsArray =
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
      if (capsArray.isNotEmpty() &&
        !capsArray.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
      ) {
        continue
      }
      val parsed = parseCapabilities(id, chars)
      if (parsed.lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
        if (bestBack == null || (!bestBack.first.isFullySupported && parsed.isFullySupported)) {
          bestBack = parsed to chars
        }
      } else if (parsed.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
        if (bestFront == null || (!bestFront.first.isFullySupported && parsed.isFullySupported)) {
          bestFront = parsed to chars
        }
      }
    }

    backCameraId = bestBack?.first?.cameraId
    frontCameraId = bestFront?.first?.cameraId
    _availableLenses.value = Pair(backCameraId != null, frontCameraId != null)

    val chosen =
      when (requestedLens) {
        CameraLens.FRONT -> bestFront ?: bestBack
        CameraLens.BACK -> bestBack ?: bestFront
      } ?: return null

    val caps = chosen.first
    activeCharacteristics = chosen.second
    activeCameraId = caps.cameraId
    _capabilities.value = caps

    _hardwareStatusMessage.value =
      if (caps.isFullySupported && renderer.isCompute31Supported()) {
        null
      } else {
        "Camera #${caps.cameraId} (${if (caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) "Front" else "Rear"} / ${caps.hardwareLevelName}): " +
          "Using GPU OES->S-Log3 live stream."
      }

    return caps
  }

  private fun parseCapabilities(id: String, chars: CameraCharacteristics): CameraRawCapabilities {
    val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
    val hwLevel =
      chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    val hwName =
      when (hwLevel) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        else -> "EXTERNAL"
      }

    val capsArray =
      chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
    val hasRaw = capsArray.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    val hasManualSensor =
      capsArray.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val hasManualPost =
      capsArray.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)

    val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    val rawSizes = streamMap?.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()
    val rawSize = pickRawSize(streamMap, rawSizes)
    val rawMinFrameDuration =
      runCatching { streamMap?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize) ?: 0L }
        .getOrDefault(0L)
    val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
    val hasOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)
    val tsRealtime =
      chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

    val stSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
    val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    val targetAspect =
      if (activeArray != null && activeArray.height() > 0) {
        activeArray.width().toFloat() / activeArray.height().toFloat()
      } else {
        16f / 9f
      }
    val previewSize =
      stSizes
        .filter { it.width in 640..1920 && it.height in 480..1440 }
        .minWithOrNull(
          compareBy<Size>(
            {
              val a = it.width.toFloat() / it.height.coerceAtLeast(1).toFloat()
              if (kotlin.math.abs(a - targetAspect) < 0.08f) 0 else 1
            },
            { -it.width.toLong() * it.height.toLong() },
          )
        )
        ?: stSizes
          .filter { it.width <= 1920 && it.height <= 1440 }
          .maxByOrNull { it.width.toLong() * it.height.toLong() }
        ?: stSizes.minByOrNull { it.width.toLong() * it.height.toLong() }
        ?: Size(1280, 720)

    val jpegSizes = streamMap?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
    val jpegSize =
      jpegSizes
        .filter { it.width <= 4096 && it.height <= 3072 }
        .maxByOrNull { it.width.toLong() * it.height.toLong() }
        ?: jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
        ?: previewSize

    val cfa =
      chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
    val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023

    val blPatternObj: BlackLevelPattern? =
      chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
    val blPattern = FloatArray(4) { idx -> blPatternObj?.getOffsetForIndex(idx % 2, idx / 2)?.toFloat() ?: 64f }

    val isoRange =
      chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
    val expRange =
      chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        ?: Range(100_000L, 250_000_000L)
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0.0f
    val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-12, 12)
    val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)

    val aeModes =
      chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
    val afModes =
      chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
    val awbModes =
      chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
    val fpsRanges =
      (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()).toList()

    val colorTransform =
      transformToFloatArray(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    val forwardMatrix = transformToFloatArray(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
    val calMatrix = transformToFloatArray(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    val isFullOrLevel3 =
      hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
        hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3

    val supported = isFullOrLevel3 && hasRaw && hasManualSensor && rawSizes.isNotEmpty()

    return CameraRawCapabilities(
      cameraId = id,
      lensFacing = facing,
      hardwareLevel = hwLevel,
      hardwareLevelName = hwName,
      hasRawCapability = hasRaw,
      hasManualSensorCapability = hasManualSensor,
      hasManualPostProcessing = hasManualPost,
      rawSize = rawSize,
      previewSize = previewSize,
      jpegSize = jpegSize,
      colorFilterArrangement = cfa,
      whiteLevel = whiteLevel,
      blackLevelPattern = blPattern,
      sensitivityRange = isoRange,
      exposureTimeRangeNs = expRange,
      minFocusDistanceDiopters = minFocus,
      aeCompRange = aeRange,
      aeCompStep = aeStep,
      colorTransform1 = colorTransform,
      forwardMatrix1 = forwardMatrix,
      calibrationTransform1 = calMatrix,
      sensorOrientation = sensorOrientation,
      isFullySupported = supported,
      aeAvailableModes = aeModes,
      afAvailableModes = afModes,
      awbAvailableModes = awbModes,
      supportedFpsRanges = fpsRanges,
      rawSizes = rawSizes.toList(),
      rawMinFrameDurationNs = rawMinFrameDuration,
      hasOis = hasOis,
      timestampSourceRealtime = tsRealtime,
      colorTransform2 = transformToFloatArray(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
      forwardMatrix2 = transformToFloatArray(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)),
      illuminant1Kelvin =
        illuminantToKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt(), 2856),
      illuminant2Kelvin =
        illuminantToKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt(), 6504),
    )
  }

  private fun illuminantToKelvin(value: Int?, default: Int): Int =
    when (value) {
      1, 4, 9 -> 5500 // daylight, flash, fine weather
      2 -> 4150 // fluorescent
      3, 17, 24 -> if (value == 24) 3200 else 2856 // tungsten, standard A, ISO studio tungsten
      10, 21 -> 6504 // cloudy, D65
      11, 22 -> 7504 // shade, D75
      12 -> 6430
      13 -> 5000
      14 -> 4200
      15 -> 3450
      18 -> 4874
      19 -> 6774
      20 -> 5503
      23 -> 5003
      else -> default
    }

  /** Blend the two DNG calibration matrices by inverse colour temperature (as the DNG spec does). */
  private fun interpolateMatrix(
    m1: FloatArray?,
    m2: FloatArray?,
    caps: CameraRawCapabilities,
    kelvin: Int,
  ): FloatArray? {
    if (m1 == null) return m2
    if (m2 == null || caps.illuminant1Kelvin == caps.illuminant2Kelvin) return m1
    val inv = 1.0 / kelvin.coerceIn(2000, 10000)
    val inv1 = 1.0 / caps.illuminant1Kelvin
    val inv2 = 1.0 / caps.illuminant2Kelvin
    val w = ((inv - inv2) / (inv1 - inv2)).coerceIn(0.0, 1.0).toFloat() // weight of matrix 1
    return FloatArray(9) { w * m1[it] + (1f - w) * m2[it] }
  }

  /**
   * Picking the *largest* RAW size (the old behaviour) can select a 50 MP / 100 MB-per-frame
   * mode on high-resolution sensors. That cannot be demosaiced, previewed and encoded in real
   * time, the first-frame watchdog expires and the app silently drops to the fake-log OES path.
   * We pick the largest size up to ~12.5 MP whose HAL min frame duration still allows >= 24 fps.
   */
  private fun pickRawSize(map: StreamConfigurationMap?, sizes: Array<Size>): Size {
    if (sizes.isEmpty()) return Size(4000, 3000)
    fun area(s: Size) = s.width.toLong() * s.height.toLong()
    val budget = 13_500_000L
    val viable = sizes.filter { area(it) <= budget }
    val pool = if (viable.isNotEmpty()) viable else listOf(sizes.minByOrNull { area(it) }!!)
    val fast =
      pool.filter {
        val d = runCatching { map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it) ?: 0L }.getOrDefault(0L)
        d <= 41_700_000L
      }
    return (if (fast.isNotEmpty()) fast else pool).maxByOrNull { area(it) }!!
  }

  @SuppressLint("MissingPermission")
  fun openCamera(initialState: CinemaControlState, onPipelineSelected: (isRaw: Boolean) -> Unit) {
    currentControlState = initialState
    onPipelineSelectedCallback = onPipelineSelected
    val caps = inspectCapabilities(initialState.cameraLens) ?: return
    if (!isOpen.compareAndSet(false, true)) return

    cameraHandler.post {
      try {
        // EGL/shader init runs asynchronously; deciding RAW-vs-OES before it finishes would
        // wrongly pick the OES (fake log) path because compute support is still "false".
        renderer.awaitReady(3000L)
        cameraManager.openCamera(
          caps.cameraId,
          object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
              if (!isOpen.get()) {
                camera.close()
                return
              }
              cameraDevice = camera
              activeCaps = caps
              val useRaw = caps.isFullySupported && renderer.isCompute31Supported()
              if (useRaw) {
                isUsingRawStream.set(true)
                onPipelineSelected(true)
                createRawOnlySession(camera, caps)
              } else {
                isUsingRawStream.set(false)
                onPipelineSelected(false)
                createOesPreviewSession(camera, caps)
              }
            }

            override fun onDisconnected(camera: CameraDevice) {
              camera.close()
              cameraDevice = null
              isOpen.set(false)
            }

            override fun onError(camera: CameraDevice, error: Int) {
              camera.close()
              cameraDevice = null
              isOpen.set(false)
              _hardwareStatusMessage.value = "Camera2 device error ($error)"
            }
          },
          cameraHandler,
        )
      } catch (t: Throwable) {
        isOpen.set(false)
        Log.e(TAG, "openCamera failed", t)
        _hardwareStatusMessage.value = "Failed to open camera: ${t.message}"
      }
    }
  }

  fun switchCamera(newState: CinemaControlState, onPipelineSelected: (isRaw: Boolean) -> Unit) {
    closeCameraSync()
    openCamera(newState, onPipelineSelected)
  }

  private fun createRawOnlySession(device: CameraDevice, caps: CameraRawCapabilities) {
    rawImageReader?.close()
    jpegImageReader?.close()

    val rawReader =
      ImageReader.newInstance(
        caps.rawSize.width,
        caps.rawSize.height,
        ImageFormat.RAW_SENSOR,
        RAW_IMAGE_READER_MAX_IMAGES,
      )
    rawImageReader = rawReader

    val jpegReader =
      ImageReader.newInstance(caps.jpegSize.width, caps.jpegSize.height, ImageFormat.JPEG, 2)
    jpegImageReader = jpegReader
    setupJpegListener(jpegReader)

    rawReader.setOnImageAvailableListener(
      { imageReader -> onRawReaderAvailable(imageReader, caps) },
      rawHandler,
    )

    val targets = listOf(rawReader.surface, jpegReader.surface)
    val stateCallback =
      object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
          captureSession = session
          jpegInSession = true
          scheduleRawWatchdog(device, caps)
          updateRepeatingRequest()
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
          Log.w(TAG, "RAW+JPEG session failed; retrying RAW-only then OES fallback")
          createRawStrictFallbackOrOes(device, caps, rawReader)
        }
      }

    createSessionInternal(device, targets, stateCallback)
  }

  private fun scheduleRawWatchdog(device: CameraDevice, caps: CameraRawCapabilities) {
    cancelRawWatchdog()
    renderer.resetFirstFrameFlag()
    val rawFrameRendered = AtomicBoolean(false)
    renderer.onFirstFrameRendered = { rawFrameRendered.set(true) }

    val watchdog =
      Runnable {
        if (!isOpen.get() || !isUsingRawStream.get() || rawFrameRendered.get()) return@Runnable
        if (cameraDevice !== device) return@Runnable
        Log.w(TAG, "RAW_SENSOR watchdog expired without rendered frame; falling back to OES live stream")
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { rawImageReader?.close() }
        rawImageReader = null
        isUsingRawStream.set(false)
        onPipelineSelectedCallback?.invoke(false)
        _hardwareStatusMessage.value =
          "Camera #${caps.cameraId}: RAW stream timed out; switched to GPU OES->S-Log3 live stream."
        createOesPreviewSession(device, caps)
      }
    rawWatchdogRunnable = watchdog
    cameraHandler.postDelayed(watchdog, 5000L)
  }

  private fun cancelRawWatchdog() {
    rawWatchdogRunnable?.let { cameraHandler.removeCallbacks(it) }
    rawWatchdogRunnable = null
    renderer.onFirstFrameRendered = null
  }

  private fun createRawStrictFallbackOrOes(
    device: CameraDevice,
    caps: CameraRawCapabilities,
    rawReader: ImageReader,
  ) {
    createSessionInternal(
      device,
      listOf(rawReader.surface),
      object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
          captureSession = session
          jpegInSession = false
          scheduleRawWatchdog(device, caps)
          updateRepeatingRequest()
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
          cancelRawWatchdog()
          isUsingRawStream.set(false)
          onPipelineSelectedCallback?.invoke(false)
          createOesPreviewSession(device, caps)
        }
      },
    )
  }

  private fun createOesPreviewSession(device: CameraDevice, caps: CameraRawCapabilities) {
    rawImageReader?.close()
    rawImageReader = null
    jpegImageReader?.close()

    val jpegReader =
      ImageReader.newInstance(caps.jpegSize.width, caps.jpegSize.height, ImageFormat.JPEG, 2)
    jpegImageReader = jpegReader
    setupJpegListener(jpegReader)

    renderer.createOesInputSurface(caps.previewSize.width, caps.previewSize.height) { surface ->
      oesPreviewSurface = surface
      cameraHandler.post {
        if (cameraDevice == null) return@post
        val targets = listOf(surface, jpegReader.surface)
        createSessionInternal(
          device,
          targets,
          object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
              captureSession = session
              jpegInSession = true
              updateRepeatingRequest()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
              // Retry preview surface alone if JPEG+OES combo failed on constrained hardware
              createSessionInternal(
                device,
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                  override fun onConfigured(s: CameraCaptureSession) {
                    captureSession = s
                    jpegInSession = false
                    updateRepeatingRequest()
                  }

                  override fun onConfigureFailed(s: CameraCaptureSession) {
                    _hardwareStatusMessage.value = "Camera2 preview session failed to configure."
                  }
                },
              )
            }
          },
        )
      }
    }
  }

  private fun createSessionInternal(
    device: CameraDevice,
    targets: List<Surface>,
    callback: CameraCaptureSession.StateCallback,
  ) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val outputConfigs = targets.map { OutputConfiguration(it) }
        val sessionConfig =
          SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputConfigs,
            cameraExecutor,
            callback,
          )
        device.createCaptureSession(sessionConfig)
      } else {
        @Suppress("DEPRECATION")
        device.createCaptureSession(targets, callback, cameraHandler)
      }
    } catch (t: Throwable) {
      Log.e(TAG, "createCaptureSession threw", t)
    }
  }

  private fun setupJpegListener(reader: ImageReader) {
    reader.setOnImageAvailableListener(
      { imageReader ->
        val img = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
        try {
          val buffer = img.planes[0].buffer
          val bytes = ByteArray(buffer.remaining())
          buffer.get(bytes)
          val savedPath = encoder.saveJpegPhoto(bytes)
          if (savedPath.isNotEmpty()) {
            onPhotoSavedCallback?.invoke(savedPath)
          }
        } catch (t: Throwable) {
          Log.e(TAG, "JPEG photo save failed", t)
        } finally {
          img.close()
        }
      },
      cameraHandler,
    )
  }

  /** Runs on [rawHandler]. Pairs each RAW image with the capture result of the same frame. */
  private fun onRawReaderAvailable(reader: ImageReader, caps: CameraRawCapabilities) {
    while (true) {
      val img = try { reader.acquireNextImage() } catch (_: Throwable) { null } ?: break
      val ts = img.timestamp
      val result = synchronized(pendingLock) { pendingResults.remove(ts) }
      if (result != null) {
        handleRawImageAvailable(img, caps, result)
      } else {
        val evicted = ArrayList<Image>()
        synchronized(pendingLock) {
          pendingImages[ts] = img
          while (pendingImages.size > 3) {
            val k = pendingImages.keys.first()
            pendingImages.remove(k)?.let { evicted.add(it) }
          }
        }
        evicted.forEach { runCatching { it.close() } }
      }
    }
  }

  /** Runs on [rawHandler]. */
  private fun onRawCaptureResult(result: TotalCaptureResult) {
    latestCaptureResult = result
    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
    val img = synchronized(pendingLock) { pendingImages.remove(ts) }
    val caps = activeCaps
    if (img != null && caps != null) {
      handleRawImageAvailable(img, caps, result)
    } else {
      img?.let { runCatching { it.close() } }
      synchronized(pendingLock) {
        pendingResults[ts] = result
        while (pendingResults.size > 8) {
          pendingResults.remove(pendingResults.keys.first())
        }
      }
    }
  }

  private fun clearPendingRaw() {
    val imgs: List<Image>
    synchronized(pendingLock) {
      imgs = pendingImages.values.toList()
      pendingImages.clear()
      pendingResults.clear()
    }
    imgs.forEach { runCatching { it.close() } }
  }

  private fun handleRawImageAvailable(
    image: Image,
    caps: CameraRawCapabilities,
    matchedResult: TotalCaptureResult,
  ) {
    try {
      val plane = image.planes[0]
      val buffer = plane.buffer
      val timestamp = image.timestamp

      val dynBlack = matchedResult.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
      val blackLevels =
        if (dynBlack != null && dynBlack.size >= 4) {
          floatArrayOf(dynBlack[0], dynBlack[1], dynBlack[2], dynBlack[3])
        } else {
          caps.blackLevelPattern
        }

      val state = currentControlState
      val wbGains =
        if (state.wbAuto) {
          val neutral = matchedResult.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
          if (neutral != null && neutral.size == 3) {
            val r = neutral[0].toFloat().coerceAtLeast(0.01f)
            val g = neutral[1].toFloat().coerceAtLeast(0.01f)
            val b = neutral[2].toFloat().coerceAtLeast(0.01f)
            floatArrayOf(g / r, 1.0f, g / b)
          } else {
            kelvinToSensorWbGains(state.wbKelvin, caps)
          }
        } else {
          kelvinToSensorWbGains(state.wbKelvin, caps)
        }

      val evGain = 2.0f.pow(state.exposureCompEv)
      val camToSGamut3Cine = computeCamToSGamut3CineMatrix(caps, if (state.wbAuto) 5000 else state.wbKelvin)

      renderer.updateColorPipelineParams(
        cfaArrangement = caps.colorFilterArrangement,
        sensorWhiteLevel = caps.whiteLevel.toFloat(),
        sensorBlackLevel = blackLevels,
        channelWbGains = wbGains,
        evGain = evGain,
        camToSGamut3Cine3x3 = camToSGamut3Cine,
      )

      if (pendingRawPhotoSave.compareAndSet(true, false) && activeCharacteristics != null) {
        val savedDng =
          encoder.saveSingleDngPhoto(
            rawBuffer = buffer,
            width = image.width,
            height = image.height,
            rowStrideBytes = plane.rowStride,
            characteristics = activeCharacteristics!!,
            captureResult = matchedResult,
          )
        if (savedDng.isNotEmpty()) {
          onPhotoSavedCallback?.invoke(savedDng)
        }
      }

      val hevcRec = isRecordingHevc.get()
      val dngRec = isRecordingRawDng.get()
      if (hevcRec || dngRec) {
        encoder.onRawFrameCaptured()
      }

      if (dngRec && activeCharacteristics != null) {
        encoder.enqueueDngFrame(
          rawBuffer = buffer,
          width = image.width,
          height = image.height,
          rowStrideBytes = plane.rowStride,
          characteristics = activeCharacteristics!!,
          captureResult = matchedResult,
        )
      }

      renderer.submitRawFrame(
        rawBuffer = buffer,
        width = image.width,
        height = image.height,
        rowStrideBytes = plane.rowStride,
        timestampNs = timestamp,
        isRecordingEncoderActive = hevcRec,
      )
    } catch (t: Throwable) {
      Log.e(TAG, "handleRawImageAvailable failed", t)
    } finally {
      image.close()
    }
  }

  fun capturePhoto(captureMode: CaptureMode, onSaved: (String) -> Unit) {
    onPhotoSavedCallback = onSaved
    if (isUsingRawStream.get() && captureMode == CaptureMode.RAW_CINEMA_DNG) {
      pendingRawPhotoSave.set(true)
      return
    }

    val device = cameraDevice ?: return
    val session = captureSession ?: return
    if (!jpegInSession) {
      _hardwareStatusMessage.value =
        "JPEG capture is not available together with the RAW stream on this device; use RAW DNG."
      return
    }
    val jpegTarget = jpegImageReader?.surface ?: return
    val caps = _capabilities.value ?: return
    val state = currentControlState

    cameraHandler.post {
      try {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(jpegTarget)
        val jpegOrientation =
          if (caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) (caps.sensorOrientation) % 360
          else caps.sensorOrientation
        builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)

        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if ((isUsingRawStream.get() && caps.hasManualSensorCapability) ||
          (state.manualExposure && caps.hasAeOff)
        ) {
          builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
          builder.set(
            CaptureRequest.SENSOR_SENSITIVITY,
            state.iso.coerceIn(caps.sensitivityRange.lower, caps.sensitivityRange.upper),
          )
          builder.set(
            CaptureRequest.SENSOR_EXPOSURE_TIME,
            state.shutterTimeNs.coerceIn(
              caps.exposureTimeRangeNs.lower,
              caps.exposureTimeRangeNs.upper,
            ),
          )
        } else {
          builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        if (state.manualFocus &&
          caps.hasAfOff &&
          caps.minFocusDistanceDiopters > 0f
        ) {
          builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
          builder.set(
            CaptureRequest.LENS_FOCUS_DISTANCE,
            state.focusDistanceDiopters.coerceIn(0f, caps.minFocusDistanceDiopters),
          )
        } else {
          builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        session.capture(builder.build(), null, cameraHandler)
      } catch (t: Throwable) {
        Log.e(TAG, "Still photo capture failed", t)
      }
    }
  }

  fun updateControlState(newState: CinemaControlState) {
    currentControlState = newState
    val caps = _capabilities.value
    val baseEvGain = 2.0f.pow(newState.exposureCompEv)
    val effectiveEvGain =
      if (caps != null && !caps.hasAeOff && newState.manualExposure && !isUsingRawStream.get()) {
        val isoFactor = newState.iso.toFloat() / 400f
        val shutterFactor = newState.shutterTimeNs.toFloat() / 20_833_333f
        (baseEvGain * isoFactor * shutterFactor).coerceIn(0.12f, 8.0f)
      } else {
        baseEvGain
      }
    renderer.updateOesAdjustments(effectiveEvGain, newState.wbKelvin, newState.wbAuto)
    updateRepeatingRequest()
  }

  fun setRecordingFlags(hevcActive: Boolean, dngActive: Boolean) {
    isRecordingHevc.set(hevcActive)
    isRecordingRawDng.set(dngActive)
    renderer.setOesRecordingActive(hevcActive && !isUsingRawStream.get())
  }

  private fun pickAutoFocusMode(caps: CameraRawCapabilities, state: CinemaControlState): Int {
    val preferred =
      if (state.captureType == CaptureType.VIDEO) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
      else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
    return when {
      caps.afAvailableModes.contains(preferred) -> preferred
      caps.afAvailableModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
      caps.afAvailableModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
        CaptureRequest.CONTROL_AF_MODE_AUTO
      else -> CaptureRequest.CONTROL_AF_MODE_OFF
    }
  }

  private fun applyOis(
    builder: CaptureRequest.Builder,
    caps: CameraRawCapabilities,
    state: CinemaControlState,
  ) {
    if (!caps.hasOis) return
    builder.set(
      CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
      if (state.opticalStabilization) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
      else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
    )
  }

  /** True when camera timestamps are in the elapsedRealtime clock (needed to sync audio). */
  fun timestampsAreRealtime(): Boolean = _capabilities.value?.timestampSourceRealtime ?: true

  private fun pickSupportedFpsRange(ranges: List<Range<Int>>, targetFps: Int): Range<Int>? {
    if (ranges.isEmpty()) return null
    return ranges
      .filter { it.lower <= targetFps && it.upper >= targetFps }
      .minByOrNull { (it.upper - it.lower) * 100 + kotlin.math.abs(it.upper - targetFps) }
      ?: ranges.minByOrNull { kotlin.math.abs(it.upper - targetFps) }
  }

  private fun updateRepeatingRequest() {
    val device = cameraDevice ?: return
    val session = captureSession ?: return
    val caps = _capabilities.value ?: return
    val state = currentControlState

    cameraHandler.post {
      try {
        val fps = state.frameRate.fps
        val frameDurationNs = 1_000_000_000L / fps
        val clampedIso =
          state.iso.coerceIn(caps.sensitivityRange.lower, caps.sensitivityRange.upper)
        val clampedShutter =
          state.shutterTimeNs.coerceIn(
            caps.exposureTimeRangeNs.lower,
            caps.exposureTimeRangeNs.upper,
          )
        val clampedFocus =
          state.focusDistanceDiopters.coerceIn(0f, caps.minFocusDistanceDiopters)

        if (isUsingRawStream.get()) {
          val reader = rawImageReader ?: return@post
          val template =
            if (caps.hasManualSensorCapability) CameraDevice.TEMPLATE_MANUAL
            else CameraDevice.TEMPLATE_STILL_CAPTURE

          val builder = device.createCaptureRequest(template)
          builder.addTarget(reader.surface)

          builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
          builder.set(
            CaptureRequest.CONTROL_AWB_MODE,
            if (state.wbAuto || !caps.hasAwbOff) CaptureRequest.CONTROL_AWB_MODE_AUTO
            else CaptureRequest.CONTROL_AWB_MODE_OFF,
          )
          builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
          // Focus: manual when the user touched the focus slider, otherwise continuous AF
          // (the old code forced AF_MODE_OFF at 0 diopters = permanently focused at infinity).
          if (state.manualFocus && caps.hasAfOff && caps.minFocusDistanceDiopters > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedFocus)
          } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, pickAutoFocusMode(caps, state))
          }
          applyOis(builder, caps, state)
          builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
          builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)

          builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
          builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
          builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
          builder.set(
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF,
          )
          builder.set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_OFF)
          builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
          val linearCurve = floatArrayOf(0f, 0f, 1f, 1f)
          builder.set(
            CaptureRequest.TONEMAP_CURVE,
            TonemapCurve(linearCurve, linearCurve, linearCurve),
          )

          builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
          builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedShutter)
          // Never request a frame duration below what the HAL allows for this RAW size.
          builder.set(
            CaptureRequest.SENSOR_FRAME_DURATION,
            maxOf(frameDurationNs, clampedShutter, caps.rawMinFrameDurationNs),
          )
          pickSupportedFpsRange(caps.supportedFpsRanges, fps)?.let { fpsRange ->
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
          }

          session.setRepeatingRequest(
            builder.build(),
            object : CameraCaptureSession.CaptureCallback() {
              override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
              ) {
                onRawCaptureResult(result)
              }
            },
            rawHandler,
          )
        } else {
          // OES SurfaceTexture Pipeline (supports manual Shutter, ISO & Focus when hardware allows)
          val previewSurface = oesPreviewSurface ?: return@post
          val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
          builder.addTarget(previewSurface)
          applyOis(builder, caps, state)
          builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
          builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)

          if (state.manualExposure && caps.hasAeOff) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedShutter)
            builder.set(
              CaptureRequest.SENSOR_FRAME_DURATION,
              maxOf(frameDurationNs, clampedShutter),
            )
          } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val stepFloat = caps.aeCompStep.toFloat()
            if (stepFloat > 0f) {
              val aeSteps =
                (state.exposureCompEv / stepFloat)
                  .toInt()
                  .coerceIn(caps.aeCompRange.lower, caps.aeCompRange.upper)
              builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeSteps)
            }
            pickSupportedFpsRange(caps.supportedFpsRanges, fps)?.let { fpsRange ->
              builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }
          }

          if (state.manualFocus && caps.hasAfOff && caps.minFocusDistanceDiopters > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedFocus)
          } else {
            val preferredAf =
              if (state.captureType == CaptureType.VIDEO)
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
              else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            val afMode =
              if (caps.afAvailableModes.contains(preferredAf)) preferredAf
              else CaptureRequest.CONTROL_AF_MODE_AUTO
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
          }

          session.setRepeatingRequest(builder.build(), null, cameraHandler)
        }
      } catch (t: Throwable) {
        Log.e(TAG, "Failed to update repeating request", t)
      }
    }
  }

  private fun closeCameraSync() {
    isOpen.set(false)
    val latch = java.util.concurrent.CountDownLatch(1)
    cameraHandler.post {
      cancelRawWatchdog()
      runCatching { captureSession?.stopRepeating() }
      runCatching { captureSession?.close() }
      captureSession = null
      runCatching { cameraDevice?.close() }
      cameraDevice = null
      runCatching { rawImageReader?.close() }
      rawImageReader = null
      runCatching { jpegImageReader?.close() }
      jpegImageReader = null
      oesPreviewSurface = null
      clearPendingRaw()
      latch.countDown()
    }
    runCatching { latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS) }
    renderer.releaseOesInputSurface()
  }

  fun closeCamera() {
    isOpen.set(false)
    cameraHandler.post {
      cancelRawWatchdog()
      runCatching { captureSession?.stopRepeating() }
      runCatching { captureSession?.close() }
      captureSession = null
      runCatching { cameraDevice?.close() }
      cameraDevice = null
      runCatching { rawImageReader?.close() }
      rawImageReader = null
      runCatching { jpegImageReader?.close() }
      jpegImageReader = null
      oesPreviewSurface = null
      clearPendingRaw()
    }
    renderer.releaseOesInputSurface()
  }

  fun release() {
    closeCamera()
    cameraThread.quitSafely()
    rawThread.quitSafely()
  }

  private fun computeCamToSGamut3CineMatrix(caps: CameraRawCapabilities, kelvin: Int): FloatArray {
    val camToXyzD50 =
      interpolateMatrix(caps.forwardMatrix1, caps.forwardMatrix2, caps, kelvin)
        ?: invert3x3(interpolateMatrix(caps.colorTransform1, caps.colorTransform2, caps, kelvin) ?: caps.colorTransform1)
        ?: floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f,
      )
    val camToXyzD65 = multiply3x3(M_BRADFORD_D50_TO_D65, camToXyzD50)
    return multiply3x3(M_XYZ_D65_TO_SGAMUT3_CINE, camToXyzD65)
  }

  private fun kelvinToSensorWbGains(kelvin: Int, caps: CameraRawCapabilities): FloatArray {
    val t = kelvin.coerceIn(2500, 8500).toDouble()
    val x =
      if (t <= 4000.0) {
        -0.2661239e9 / t.pow(3.0) - 0.2343589e6 / t.pow(2.0) + 0.8776956e3 / t + 0.179910
      } else {
        -3.0258469e9 / t.pow(3.0) + 2.1070379e6 / t.pow(2.0) + 0.2226347e3 / t + 0.240390
      }
    val y =
      when {
        t <= 2222.0 -> -1.1063814 * x.pow(3.0) - 1.34811020 * x.pow(2.0) + 2.18555832 * x - 0.20219683
        t <= 4000.0 -> -0.9549476 * x.pow(3.0) - 1.37418593 * x.pow(2.0) + 2.09137015 * x - 0.16748867
        else -> 3.0817580 * x.pow(3.0) - 5.87338670 * x.pow(2.0) + 3.75112997 * x - 0.37001483
      }
    val xyz = floatArrayOf((x / y).toFloat(), 1.0f, ((1.0 - x - y) / y).toFloat())
    val m = interpolateMatrix(caps.colorTransform1, caps.colorTransform2, caps, kelvin) ?: caps.colorTransform1
    val sr = (m[0] * xyz[0] + m[1] * xyz[1] + m[2] * xyz[2]).coerceAtLeast(0.05f)
    val sg = (m[3] * xyz[0] + m[4] * xyz[1] + m[5] * xyz[2]).coerceAtLeast(0.05f)
    val sb = (m[6] * xyz[0] + m[7] * xyz[1] + m[8] * xyz[2]).coerceAtLeast(0.05f)
    return floatArrayOf(sg / sr, 1.0f, sg / sb)
  }

  private fun transformToFloatArray(transform: ColorSpaceTransform?): FloatArray? {
    if (transform == null) return null
    val out = FloatArray(9)
    for (row in 0 until 3) {
      for (col in 0 until 3) {
        out[row * 3 + col] = transform.getElement(col, row).toFloat()
      }
    }
    return out
  }

  private fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
    val res = FloatArray(9)
    for (r in 0 until 3) {
      for (c in 0 until 3) {
        res[r * 3 + c] =
          a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
      }
    }
    return res
  }

  private fun invert3x3(m: FloatArray): FloatArray? {
    val a00 = m[0]; val a01 = m[1]; val a02 = m[2]
    val a10 = m[3]; val a11 = m[4]; val a12 = m[5]
    val a20 = m[6]; val a21 = m[7]; val a22 = m[8]

    val c00 = a11 * a22 - a12 * a21
    val c01 = -(a10 * a22 - a12 * a20)
    val c02 = a10 * a21 - a11 * a20
    val det = a00 * c00 + a01 * c01 + a02 * c02
    if (kotlin.math.abs(det) < 1e-6f) return null
    val invDet = 1f / det

    val c10 = -(a01 * a22 - a02 * a21)
    val c11 = a00 * a22 - a02 * a20
    val c12 = -(a00 * a21 - a01 * a20)
    val c20 = a01 * a12 - a02 * a11
    val c21 = -(a00 * a12 - a02 * a10)
    val c22 = a00 * a11 - a01 * a10

    return floatArrayOf(
      c00 * invDet, c10 * invDet, c20 * invDet,
      c01 * invDet, c11 * invDet, c21 * invDet,
      c02 * invDet, c12 * invDet, c22 * invDet,
    )
  }
}
