package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.example.cinema.AudioLevelMeterView
import com.example.cinema.CameraLens
import com.example.cinema.CameraRawCapabilities
import com.example.cinema.CaptureMode
import com.example.cinema.CaptureType
import com.example.cinema.CinemaControlState
import com.example.cinema.FrameRate
import com.example.cinema.RawCamera2Manager
import com.example.cinema.RawDebayerSLog3Renderer
import com.example.cinema.RuleOfThirdsOverlayView
import com.example.cinema.TenBitVideoEncoder
import com.example.cinema.VideoResolution
import com.example.cinema.WaveformHistogramView
import com.example.ui.theme.CineCyan
import com.example.ui.theme.CineOrange
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

  private enum class ContextualMode {
    NONE,
    WB_KELVIN,
    EV_COMP,
  }

  private val controlState = MutableStateFlow(CinemaControlState())
  private val hasCameraPermission = MutableStateFlow(false)
  private val hasAudioPermission = MutableStateFlow(false)
  private val showSettingsSheet = MutableStateFlow(false)

  private var contextualMode = ContextualMode.NONE
  private var manualSlidersVisible = true
  private var recordStartElapsedMs = 0L

  private lateinit var renderer: RawDebayerSLog3Renderer
  private lateinit var encoder: TenBitVideoEncoder
  private lateinit var cameraManager: RawCamera2Manager

  private lateinit var viewfinderTexture: TextureView
  private var viewfinderInputSurface: Surface? = null
  private lateinit var shutterFlashOverlay: View
  private lateinit var gridOverlay: RuleOfThirdsOverlayView
  private lateinit var histogramView: WaveformHistogramView
  private lateinit var audioMeter: AudioLevelMeterView
  private lateinit var audioMeterContainer: View
  private lateinit var tvAudioDb: TextView
  private lateinit var tvStorageMonitor: TextView
  private lateinit var tvTimecode: TextView
  private lateinit var tvPipelineBadge: TextView
  private lateinit var recIndicatorDot: View
  private lateinit var hardwareBanner: LinearLayout
  private lateinit var tvHardwareBanner: TextView

  private lateinit var btnModeSlog3: Button
  private lateinit var btnModeRawDng: Button
  private lateinit var btnTypePhoto: Button
  private lateinit var btnTypeVideo: Button
  private lateinit var btnSwitchCamera: ImageButton
  private lateinit var btnResolution: Button
  private lateinit var btnFps: Button
  private lateinit var btnWb: Button
  private lateinit var btnEv: Button
  private lateinit var btnLut: Button
  private lateinit var btnGrid: ImageButton
  private lateinit var btnHistogram: ImageButton
  private lateinit var btnZebra: ImageButton
  private lateinit var btnFocusPeak: ImageButton
  private lateinit var btnSettings: ImageButton
  private lateinit var btnBannerDetails: Button

  private lateinit var contextualPanel: LinearLayout
  private lateinit var tvContextualLabel: TextView
  private lateinit var seekContextual: SeekBar
  private lateinit var btnContextualAuto: Button

  private lateinit var manualSlidersPanel: LinearLayout
  private lateinit var btnToggleSliders: ImageButton
  private lateinit var seekIso: SeekBar
  private lateinit var seekShutter: SeekBar
  private lateinit var seekFocus: SeekBar
  private lateinit var tvIsoValue: TextView
  private lateinit var tvShutterValue: TextView
  private lateinit var tvFocusValue: TextView
  private lateinit var tvExposureSummary: TextView
  private lateinit var btnRecord: ImageButton
  private lateinit var composeOverlay: ComposeView

  private val permissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
      val camGranted =
        results[Manifest.permission.CAMERA]
          ?: (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED)
      val micGranted =
        results[Manifest.permission.RECORD_AUDIO]
          ?: (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED)
      hasCameraPermission.value = camGranted
      hasAudioPermission.value = micGranted
      if (camGranted) {
        startCameraAndAudioPipeline()
      }
    }

  private var pipelineInitialized = false

  /** Saves any uncaught exception so the next launch can show / share it (no adb needed). */
  private fun installCrashReporter() {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
      runCatching {
        val sw = java.io.StringWriter()
        error.printStackTrace(java.io.PrintWriter(sw))
        java.io.File(filesDir, "last_crash.txt")
          .writeText("Thread: ${thread.name}\nDevice: ${Build.MODEL} / SDK ${Build.VERSION.SDK_INT}\n\n$sw")
      }
      previous?.uncaughtException(thread, error)
    }
  }

  /** Returns true (and shows the report instead of the camera UI) if the last run crashed. */
  private fun showPreviousCrashIfAny(): Boolean {
    val file = java.io.File(filesDir, "last_crash.txt")
    if (!file.exists()) return false
    val text = runCatching { file.readText() }.getOrNull() ?: return false
    val tv =
      TextView(this).apply {
        this.text = text.take(8000)
        setTextIsSelectable(true)
        textSize = 11f
        setTextColor(android.graphics.Color.WHITE)
        setPadding(32, 32, 32, 32)
      }
    val scroll = android.widget.ScrollView(this).apply { addView(tv) }
    val share =
      Button(this).apply {
        this.text = "Share crash report"
        setOnClickListener {
          val send =
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
              type = "text/plain"
              putExtra(android.content.Intent.EXTRA_TEXT, text)
            }
          startActivity(android.content.Intent.createChooser(send, "Share crash report"))
        }
      }
    val retry =
      Button(this).apply {
        this.text = "Dismiss and try again"
        setOnClickListener {
          file.delete()
          recreate()
        }
      }
    val root =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(android.graphics.Color.BLACK)
        setPadding(0, 96, 0, 0)
        addView(share)
        addView(retry)
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
      }
    setContentView(root)
    return true
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    installCrashReporter()
    if (showPreviousCrashIfAny()) return
    pipelineInitialized = true
    enableEdgeToEdge()
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    configureImmersiveSystemBars()

    setContentView(R.layout.activity_main)
    bindViews()
    initMultimediaPipeline()
    setupUiListeners()
    setupComposeOverlay()
    observeStateChanges()
    startStorageAndTimerLoop()

    refreshPermissions()
    if (!hasCameraPermission.value) {
      requestCameraAndAudioPermissions()
    }
  }

  private fun configureImmersiveSystemBars() {
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.systemBarsBehavior =
      WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller.hide(WindowInsetsCompat.Type.statusBars())
  }

  private fun bindViews() {
    val hudContainer = findViewById<View>(R.id.hud_container)
    ViewCompat.setOnApplyWindowInsetsListener(hudContainer) { view, insets ->
      val bars =
        insets.getInsets(
          WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }

    viewfinderTexture = findViewById(R.id.viewfinder_texture)
    shutterFlashOverlay = findViewById(R.id.shutter_flash_overlay)
    gridOverlay = findViewById(R.id.grid_overlay)
    histogramView = findViewById(R.id.histogram_view)
    audioMeter = findViewById(R.id.audio_meter)
    audioMeterContainer = findViewById(R.id.audio_meter_container)
    tvAudioDb = findViewById(R.id.tv_audio_db)
    tvStorageMonitor = findViewById(R.id.tv_storage_monitor)
    tvTimecode = findViewById(R.id.tv_timecode)
    tvPipelineBadge = findViewById(R.id.tv_pipeline_badge)
    recIndicatorDot = findViewById(R.id.rec_indicator_dot)
    hardwareBanner = findViewById(R.id.hardware_banner)
    tvHardwareBanner = findViewById(R.id.tv_hardware_banner)

    btnModeSlog3 = findViewById(R.id.btn_mode_slog3)
    btnModeRawDng = findViewById(R.id.btn_mode_rawdng)
    btnTypePhoto = findViewById(R.id.btn_type_photo)
    btnTypeVideo = findViewById(R.id.btn_type_video)
    btnSwitchCamera = findViewById(R.id.btn_switch_camera)
    btnResolution = findViewById(R.id.btn_resolution)
    btnFps = findViewById(R.id.btn_fps)
    btnWb = findViewById(R.id.btn_wb)
    btnEv = findViewById(R.id.btn_ev)
    btnLut = findViewById(R.id.btn_lut)
    btnGrid = findViewById(R.id.btn_grid)
    btnHistogram = findViewById(R.id.btn_histogram)
    btnZebra = findViewById(R.id.btn_zebra)
    btnFocusPeak = findViewById(R.id.btn_focus_peak)
    btnSettings = findViewById(R.id.btn_settings)
    btnBannerDetails = findViewById(R.id.btn_banner_details)

    contextualPanel = findViewById(R.id.contextual_slider_panel)
    tvContextualLabel = findViewById(R.id.tv_contextual_label)
    seekContextual = findViewById(R.id.seek_contextual)
    btnContextualAuto = findViewById(R.id.btn_contextual_auto)

    manualSlidersPanel = findViewById(R.id.manual_sliders_panel)
    btnToggleSliders = findViewById(R.id.btn_toggle_sliders)
    seekIso = findViewById(R.id.seek_iso)
    seekShutter = findViewById(R.id.seek_shutter)
    seekFocus = findViewById(R.id.seek_focus)
    tvIsoValue = findViewById(R.id.tv_iso_value)
    tvShutterValue = findViewById(R.id.tv_shutter_value)
    tvFocusValue = findViewById(R.id.tv_focus_value)
    tvExposureSummary = findViewById(R.id.tv_exposure_summary)
    btnRecord = findViewById(R.id.btn_record)
    composeOverlay = findViewById(R.id.compose_overlay)
  }

  private fun initMultimediaPipeline() {
    encoder =
      TenBitVideoEncoder(
        context = applicationContext,
        onAudioLevels = { leftDb, rightDb ->
          runOnUiThread {
            audioMeter.setLevels(leftDb, rightDb)
            tvAudioDb.text = String.format(Locale.US, "48k %.0fdB", maxOf(leftDb, rightDb))
          }
        },
        onStatsUpdated = { stats ->
          controlState.update {
            it.copy(
              capturedFrames = stats.capturedFrames,
              encodedFrames = stats.encodedFrames,
              droppedFrames = stats.droppedFrames,
              recordingElapsedMs = stats.elapsedMs,
              activeEncoderProfile = stats.activeProfileLabel,
              lastSavedMediaLabel = stats.savedOutputLabel,
            )
          }
        },
        onEncoderError = { msg ->
          runOnUiThread {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
          }
        },
      )

    renderer =
      RawDebayerSLog3Renderer(
        onHistogramUpdated = { bins -> histogramView.updateHistogram(bins) },
        onFrameEncoded = { encoder.onHevcFrameEncoded() },
        onFrameDropped = { encoder.onFrameDropped() },
        onRendererError = { msg ->
          controlState.update { it.copy(pipelineError = msg) }
        },
      )
    renderer.initialize()

    cameraManager = RawCamera2Manager(applicationContext, renderer, encoder)
    val (_, profileLabel) = encoder.queryHevc10BitSupport()
    controlState.update { it.copy(activeEncoderProfile = profileLabel) }

    viewfinderTexture.surfaceTextureListener =
      object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
          viewfinderInputSurface?.release()
          val surface = Surface(st)
          viewfinderInputSurface = surface
          renderer.setViewfinderSurface(surface, width, height)
          syncRendererMonitoringFlags()
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
          val surface = viewfinderInputSurface ?: Surface(st).also { viewfinderInputSurface = it }
          renderer.setViewfinderSurface(surface, width, height)
          syncRendererMonitoringFlags()
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
          renderer.setViewfinderSurface(null, 0, 0)
          viewfinderInputSurface?.release()
          viewfinderInputSurface = null
          return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
      }
  }

  private fun setupUiListeners() {
    btnTypePhoto.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      controlState.update { it.copy(captureType = CaptureType.PHOTO) }
      cameraManager.updateControlState(controlState.value)
    }

    btnTypeVideo.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      controlState.update {
        it.copy(captureType = CaptureType.VIDEO, captureMode = CaptureMode.SLOG3_HEVC_10BIT)
      }
      cameraManager.updateControlState(controlState.value)
    }

    btnSwitchCamera.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      val nextLens =
        if (controlState.value.cameraLens == CameraLens.BACK) CameraLens.FRONT
        else CameraLens.BACK
      controlState.update { it.copy(cameraLens = nextLens) }
      cameraManager.switchCamera(controlState.value) { isRaw ->
        runOnUiThread {
          controlState.update {
            it.copy(
              isUsingRawPipeline = isRaw,
              recordCinemaDngSequence = if (isRaw) it.recordCinemaDngSequence else false,
              captureMode =
                if (!isRaw && it.captureMode == CaptureMode.RAW_CINEMA_DNG)
                  CaptureMode.SLOG3_HEVC_10BIT
                else it.captureMode,
            )
          }
          cameraManager.capabilities.value?.let { syncManualSliderPositions(it) }
          syncRendererMonitoringFlags()
        }
      }
    }

    btnModeSlog3.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      if (controlState.value.captureType == CaptureType.PHOTO) {
        controlState.update { it.copy(captureMode = CaptureMode.SLOG3_HEVC_10BIT) }
      } else {
        renderer.setEncodeRec709Mp4(false)
        controlState.update {
          it.copy(
            captureMode = CaptureMode.SLOG3_HEVC_10BIT,
            recordRec709Mp4 = false,
            recordCinemaDngSequence = false,
          )
        }
      }
    }

    btnModeRawDng.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      if (controlState.value.captureType == CaptureType.PHOTO) {
        val isRawCapable =
          cameraManager.capabilities.value?.isFullySupported == true &&
            renderer.isCompute31Supported()
        if (!isRawCapable) {
          Toast.makeText(
              this,
              "RAW DNG requires a lens with FULL + RAW_SENSOR support; using JPEG.",
              Toast.LENGTH_SHORT,
            )
            .show()
          return@setOnClickListener
        }
        controlState.update { it.copy(captureMode = CaptureMode.RAW_CINEMA_DNG) }
      } else {
        renderer.setEncodeRec709Mp4(true)
        controlState.update {
          it.copy(
            captureMode = CaptureMode.SLOG3_HEVC_10BIT,
            recordRec709Mp4 = true,
            recordCinemaDngSequence = false,
          )
        }
      }
    }

    btnResolution.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      controlState.update {
        val next =
          if (it.resolution == VideoResolution.UHD_4K) VideoResolution.FHD_1080P
          else VideoResolution.UHD_4K
        it.copy(resolution = next)
      }
    }

    btnFps.setOnClickListener {
      if (controlState.value.isRecording) return@setOnClickListener
      val maxRawFps =
        if (controlState.value.isUsingRawPipeline) cameraManager.capabilities.value?.maxRawFps ?: 30
        else 30
      controlState.update {
        val all = FrameRate.values().filter { fr -> fr.fps <= maxRawFps }
        val candidates = if (all.isEmpty()) listOf(FrameRate.FPS_24) else all
        val idx = candidates.indexOf(it.frameRate)
        val next = candidates[(idx + 1) % candidates.size]
        val clampedShutter = it.shutterTimeNs.coerceAtMost(1_000_000_000L / next.fps)
        it.copy(frameRate = next, shutterTimeNs = clampedShutter)
      }
      cameraManager.updateControlState(controlState.value)
    }

    btnWb.setOnClickListener {
      contextualMode =
        if (contextualMode == ContextualMode.WB_KELVIN) ContextualMode.NONE
        else ContextualMode.WB_KELVIN
      renderContextualPanel()
    }

    btnEv.setOnClickListener {
      contextualMode =
        if (contextualMode == ContextualMode.EV_COMP) ContextualMode.NONE
        else ContextualMode.EV_COMP
      renderContextualPanel()
    }

    btnContextualAuto.setOnClickListener {
      when (contextualMode) {
        ContextualMode.WB_KELVIN -> {
          controlState.update { it.copy(wbAuto = !it.wbAuto) }
          cameraManager.updateControlState(controlState.value)
          renderContextualPanel()
        }
        ContextualMode.EV_COMP -> {
          controlState.update { it.copy(exposureCompEv = 0f) }
          cameraManager.updateControlState(controlState.value)
          renderContextualPanel()
        }
        ContextualMode.NONE -> Unit
      }
    }

    seekContextual.setOnSeekBarChangeListener(
      object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
          if (!fromUser) return
          when (contextualMode) {
            ContextualMode.WB_KELVIN -> {
              val kelvin = 2500 + (progress * 60)
              controlState.update { it.copy(wbAuto = false, wbKelvin = kelvin) }
              tvContextualLabel.text = "WB ${kelvin}K"
              btnContextualAuto.text = "AWB"
              cameraManager.updateControlState(controlState.value)
            }
            ContextualMode.EV_COMP -> {
              val ev = ((progress - 50) / 50f) * 3.0f
              controlState.update { it.copy(exposureCompEv = ev) }
              tvContextualLabel.text = String.format(Locale.US, "EV %+.1f", ev)
              cameraManager.updateControlState(controlState.value)
            }
            ContextualMode.NONE -> Unit
          }
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
      }
    )

    btnLut.setOnClickListener {
      controlState.update { it.copy(enableRec709MonitoringLut = !it.enableRec709MonitoringLut) }
      syncRendererMonitoringFlags()
    }

    btnGrid.setOnClickListener {
      controlState.update { it.copy(showGrid = !it.showGrid) }
    }

    btnHistogram.setOnClickListener {
      controlState.update { it.copy(showHistogram = !it.showHistogram) }
    }

    btnZebra.setOnClickListener {
      controlState.update { it.copy(showZebras = !it.showZebras) }
      syncRendererMonitoringFlags()
    }

    btnFocusPeak.setOnClickListener {
      controlState.update { it.copy(enableFocusPeaking = !it.enableFocusPeaking) }
      syncRendererMonitoringFlags()
    }

    btnSettings.setOnClickListener { showSettingsSheet.value = true }
    btnBannerDetails.setOnClickListener { showSettingsSheet.value = true }

    btnToggleSliders.setOnClickListener {
      manualSlidersVisible = !manualSlidersVisible
      manualSlidersPanel.visibility = if (manualSlidersVisible) View.VISIBLE else View.GONE
      btnToggleSliders.setBackgroundResource(
        if (manualSlidersVisible) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
      )
    }

    seekIso.setOnSeekBarChangeListener(
      object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
          if (!fromUser) return
          val caps = cameraManager.capabilities.value
          val minIso = (caps?.sensitivityRange?.lower ?: 50).coerceAtLeast(25)
          val maxIso = (caps?.sensitivityRange?.upper ?: 6400).coerceAtLeast(minIso + 100)
          val t = progress / 1000.0
          val iso = (minIso * (maxIso.toDouble() / minIso).pow(t)).roundToInt()
          controlState.update { it.copy(manualExposure = true, iso = iso) }
          cameraManager.updateControlState(controlState.value)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
      }
    )

    seekShutter.setOnSeekBarChangeListener(
      object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
          if (!fromUser) return
          val fps = controlState.value.frameRate.fps
          val caps = cameraManager.capabilities.value
          val minExp = (caps?.exposureTimeRangeNs?.lower ?: 125_000L).coerceAtLeast(100_000L)
          val maxExp =
            minOf(caps?.exposureTimeRangeNs?.upper ?: 41_666_666L, 1_000_000_000L / fps)
              .coerceAtLeast(minExp + 1)
          val t = progress / 1000.0
          val expNs = (minExp * (maxExp.toDouble() / minExp).pow(t)).toLong()
          controlState.update { it.copy(manualExposure = true, shutterTimeNs = expNs) }
          cameraManager.updateControlState(controlState.value)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
      }
    )

    seekFocus.setOnSeekBarChangeListener(
      object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
          if (!fromUser) return
          val maxDiopters = cameraManager.capabilities.value?.minFocusDistanceDiopters ?: 0f
          if (maxDiopters <= 0f) return
          val diopters = (progress / 1000f) * maxDiopters
          controlState.update { it.copy(manualFocus = true, focusDistanceDiopters = diopters) }
          cameraManager.updateControlState(controlState.value)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
      }
    )

    tvExposureSummary.setOnClickListener {
      if (controlState.value.isUsingRawPipeline) return@setOnClickListener
      controlState.update { it.copy(manualExposure = !it.manualExposure) }
      cameraManager.updateControlState(controlState.value)
    }

    tvFocusValue.setOnClickListener {
      val maxDiopters = cameraManager.capabilities.value?.minFocusDistanceDiopters ?: 0f
      if (maxDiopters <= 0f) return@setOnClickListener
      controlState.update { it.copy(manualFocus = !it.manualFocus) }
      cameraManager.updateControlState(controlState.value)
    }

    btnRecord.setOnClickListener { handlePrimaryCaptureAction() }
  }

  private fun handlePrimaryCaptureAction() {
    val state = controlState.value
    if (state.captureType == CaptureType.PHOTO) {
      triggerShutterFlash()
      cameraManager.capturePhoto(state.captureMode) { savedPath ->
        runOnUiThread {
          controlState.update { it.copy(lastSavedMediaLabel = savedPath) }
          Toast.makeText(this, "Photo saved: $savedPath", Toast.LENGTH_SHORT).show()
        }
      }
      return
    }

    if (state.isRecording) {
      cameraManager.setRecordingFlags(hevcActive = false, dngActive = false)
      renderer.setEncoderSurface(null, 0, 0)
      val saved = encoder.stopRecording()
      recordStartElapsedMs = 0L
      controlState.update {
        it.copy(isRecording = false, recordingElapsedMs = 0L, lastSavedMediaLabel = saved)
      }
      if (saved.isNotEmpty()) {
        Toast.makeText(this, "Saved: $saved", Toast.LENGTH_SHORT).show()
      }
      return
    }

    if (state.recordCinemaDngSequence && state.isUsingRawPipeline) {
      encoder.startCinemaDngRecording(hasMicPermission = hasAudioPermission.value)
      cameraManager.setRecordingFlags(hevcActive = false, dngActive = true)
      recordStartElapsedMs = android.os.SystemClock.elapsedRealtime()
      controlState.update { it.copy(isRecording = true) }
    } else {
      renderer.setEncodeRec709Mp4(state.recordRec709Mp4)
      val started =
        encoder.startHevc10BitRecording(
          resolution = state.resolution,
          fps = state.frameRate.fps,
          bitrateMbps = state.bitrateMbps,
          orientationHintDeg = computeRelativeCameraRotation(),
          hasMicPermission = hasAudioPermission.value,
          rec709Tagging = state.recordRec709Mp4,
          realtimeClock = cameraManager.timestampsAreRealtime(),
        )
      if (started != null) {
        val (surface, actualRes) = started
        // Camera timestamps are rebased to 0 at record start (shared clock with the audio track).
        renderer.setRecordingTimeBase(encoder.recordingTimeBaseNs())
        renderer.setEncoderSurface(surface, actualRes.width, actualRes.height) { is10Bit ->
          encoder.noteEglBitDepth(is10Bit)
        }
        cameraManager.setRecordingFlags(hevcActive = true, dngActive = false)
        recordStartElapsedMs = android.os.SystemClock.elapsedRealtime()
        controlState.update { it.copy(isRecording = true) }
      }
    }
  }

  private fun triggerShutterFlash() {
    shutterFlashOverlay.visibility = View.VISIBLE
    shutterFlashOverlay.alpha = 0.75f
    shutterFlashOverlay
      .animate()
      .alpha(0f)
      .setDuration(180L)
      .withEndAction { shutterFlashOverlay.visibility = View.GONE }
      .start()
  }

  private fun observeStateChanges() {
    lifecycleScope.launch {
      controlState.collect { state ->
        val isPhoto = state.captureType == CaptureType.PHOTO
        val leftSelected =
          if (isPhoto) state.captureMode == CaptureMode.SLOG3_HEVC_10BIT
          else !state.recordRec709Mp4 && !state.recordCinemaDngSequence
        val rightSelected =
          if (isPhoto) state.captureMode == CaptureMode.RAW_CINEMA_DNG
          else state.recordRec709Mp4 && !state.recordCinemaDngSequence

        btnTypePhoto.setBackgroundResource(
          if (isPhoto) R.drawable.bg_hud_pill_active else android.R.color.transparent
        )
        btnTypePhoto.setTextColor(
          ContextCompat.getColor(
            this@MainActivity,
            if (isPhoto) R.color.cine_text_primary else R.color.cine_text_secondary,
          )
        )
        btnTypeVideo.setBackgroundResource(
          if (!isPhoto) R.drawable.bg_hud_pill_active else android.R.color.transparent
        )
        btnTypeVideo.setTextColor(
          ContextCompat.getColor(
            this@MainActivity,
            if (!isPhoto) R.color.cine_text_primary else R.color.cine_text_secondary,
          )
        )

        btnModeSlog3.text =
          if (isPhoto) getString(R.string.mode_jpeg) else getString(R.string.mode_slog3)
        btnModeRawDng.text =
          if (isPhoto) getString(R.string.mode_raw_dng) else getString(R.string.mode_rec709_mp4)
        btnModeSlog3.setBackgroundResource(
          if (leftSelected) R.drawable.bg_hud_pill_active else android.R.color.transparent
        )
        btnModeSlog3.setTextColor(
          ContextCompat.getColor(
            this@MainActivity,
            if (leftSelected) R.color.cine_text_primary else R.color.cine_text_secondary,
          )
        )
        btnModeRawDng.setBackgroundResource(
          if (rightSelected) R.drawable.bg_hud_pill_active else android.R.color.transparent
        )
        btnModeRawDng.setTextColor(
          ContextCompat.getColor(
            this@MainActivity,
            if (rightSelected) R.color.cine_text_primary else R.color.cine_text_secondary,
          )
        )

        btnResolution.text = state.resolution.label
        btnFps.text = state.frameRate.label
        btnWb.text = if (state.wbAuto) "AWB" else "${state.wbKelvin}K"
        btnEv.text = String.format(Locale.US, "EV %+.1f", state.exposureCompEv)

        btnLut.text =
          if (state.enableRec709MonitoringLut) getString(R.string.lut_rec709)
          else getString(R.string.lut_slog3)
        btnLut.setBackgroundResource(
          if (state.enableRec709MonitoringLut) R.drawable.bg_hud_pill_active
          else R.drawable.bg_hud_pill
        )

        gridOverlay.visibility = if (state.showGrid) View.VISIBLE else View.GONE
        btnGrid.setBackgroundResource(
          if (state.showGrid) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
        )

        histogramView.visibility = if (state.showHistogram) View.VISIBLE else View.GONE
        btnHistogram.setBackgroundResource(
          if (state.showHistogram) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
        )

        btnZebra.setBackgroundResource(
          if (state.showZebras) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
        )
        btnFocusPeak.setBackgroundResource(
          if (state.enableFocusPeaking) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill
        )

        val isManualExp = state.isUsingRawPipeline || state.manualExposure
        tvIsoValue.text = if (isManualExp) "${state.iso}" else "AUTO"
        val denom = (1_000_000_000.0 / state.shutterTimeNs.coerceAtLeast(1L)).roundToInt()
        val angle =
          ((state.shutterTimeNs / 1_000_000_000.0) * state.frameRate.fps * 360.0).roundToInt()
        val shutterLabel = "1/$denom"
        tvShutterValue.text = if (isManualExp) "$shutterLabel • ${angle}°" else "AUTO"

        val maxFocusDiopters = cameraManager.capabilities.value?.minFocusDistanceDiopters ?: 0f
        val focusLabel =
          when {
            maxFocusDiopters <= 0f -> "FIXED"
            !state.manualFocus -> "AF"
            state.focusDistanceDiopters < 0.05f -> "MF ∞"
            else -> String.format(Locale.US, "MF %.2fm", 1.0f / state.focusDistanceDiopters)
          }
        tvFocusValue.text = focusLabel
        tvExposureSummary.text =
          if (isManualExp) "M ${state.iso}\n$shutterLabel" else "AUTO AE\nTAP"

        val pipeText = if (state.isUsingRawPipeline) "RAW" else "OES"
        val lutText = if (state.enableRec709MonitoringLut) "709" else "LOG"
        tvPipelineBadge.text = "${state.cameraLens.label} • $pipeText • $lutText"

        // Primary Shutter / Record Button Appearance
        btnRecord.setBackgroundResource(
          when {
            isPhoto -> R.drawable.bg_shutter_photo
            state.isRecording -> R.drawable.bg_record_active
            else -> R.drawable.bg_record_idle
          }
        )
        btnSwitchCamera.isEnabled = !state.isRecording && (state.hasFrontCamera && state.hasBackCamera)
        btnSwitchCamera.alpha = if (btnSwitchCamera.isEnabled) 1.0f else 0.4f

        audioMeterContainer.visibility = if (isPhoto) View.INVISIBLE else View.VISIBLE
        recIndicatorDot.visibility = if (state.isRecording) View.VISIBLE else View.GONE
        tvTimecode.text =
          if (isPhoto) "PHOTO ${if (state.captureMode == CaptureMode.SLOG3_HEVC_10BIT) "JPEG" else "DNG"}"
          else formatTimecode(state.recordingElapsedMs, state.frameRate.fps)

        val freeGb = state.freeStorageBytes / (1024.0 * 1024.0 * 1024.0)
        val rateText =
          when {
            isPhoto -> if (state.captureMode == CaptureMode.RAW_CINEMA_DNG) "RAW DNG" else "JPEG"
            state.recordCinemaDngSequence && state.isUsingRawPipeline -> "DNG SEQ"
            else -> "${state.bitrateMbps}M MP4"
          }
        tvStorageMonitor.text =
          String.format(
            Locale.US,
            "FREE %.1f GB • %s • DROP %d",
            freeGb,
            rateText,
            state.droppedFrames,
          )
      }
    }

    lifecycleScope.launch {
      cameraManager.availableLenses.collect { (hasBack, hasFront) ->
        controlState.update { it.copy(hasBackCamera = hasBack, hasFrontCamera = hasFront) }
      }
    }

    lifecycleScope.launch {
      cameraManager.hardwareStatusMessage.collect { message ->
        if (message.isNullOrBlank()) {
          hardwareBanner.visibility = View.GONE
        } else {
          tvHardwareBanner.text = message
          hardwareBanner.visibility = View.VISIBLE
        }
      }
    }
  }

  private fun renderContextualPanel() {
    val state = controlState.value
    when (contextualMode) {
      ContextualMode.NONE -> contextualPanel.visibility = View.GONE
      ContextualMode.WB_KELVIN -> {
        contextualPanel.visibility = View.VISIBLE
        tvContextualLabel.text = if (state.wbAuto) "WB AUTO" else "WB ${state.wbKelvin}K"
        seekContextual.progress = ((state.wbKelvin - 2500) / 60).coerceIn(0, 100)
        btnContextualAuto.text = if (state.wbAuto) "LOCK" else "AWB"
      }
      ContextualMode.EV_COMP -> {
        contextualPanel.visibility = View.VISIBLE
        tvContextualLabel.text = String.format(Locale.US, "EV %+.1f", state.exposureCompEv)
        seekContextual.progress =
          (((state.exposureCompEv / 3.0f) * 50f) + 50f).roundToInt().coerceIn(0, 100)
        btnContextualAuto.text = "ZERO"
      }
    }
  }

  private fun computeRelativeCameraRotation(): Int {
    val caps = cameraManager.capabilities.value
    val sensorOrient = caps?.sensorOrientation ?: 90
    val displayRotDeg =
      when (getDisplayRotation()) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
      }
    return (sensorOrient - displayRotDeg + 360) % 360
  }

  private fun syncRendererMonitoringFlags() {
    val state = controlState.value
    val caps = cameraManager.capabilities.value
    val isFront = caps?.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
    val relativeRot = computeRelativeCameraRotation()

    renderer.updateMonitoringFlags(
      rec709Lut = state.enableRec709MonitoringLut,
      focusPeaking = state.enableFocusPeaking,
      zebras = state.showZebras,
      rotationDegrees = relativeRot,
      mirrorHorizontal = isFront,
    )
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    if (!pipelineInitialized) return
    viewfinderTexture.post { syncRendererMonitoringFlags() }
  }

  @Suppress("DEPRECATION")
  private fun getDisplayRotation(): Int {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      display?.rotation ?: Surface.ROTATION_0
    } else {
      windowManager.defaultDisplay.rotation
    }
  }

  private fun startStorageAndTimerLoop() {
    lifecycleScope.launch {
      while (isActive) {
        val path = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val stat = StatFs(path.absolutePath)
        val freeBytes = stat.availableBytes
        controlState.update { state ->
          val elapsed =
            if (state.isRecording && recordStartElapsedMs > 0L)
              android.os.SystemClock.elapsedRealtime() - recordStartElapsedMs
            else 0L
          state.copy(freeStorageBytes = freeBytes, recordingElapsedMs = elapsed)
        }
        delay(250L)
      }
    }
  }

  private fun formatTimecode(elapsedMs: Long, fps: Int): String {
    val totalSeconds = elapsedMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    val frames = ((elapsedMs % 1000L) * fps / 1000L).coerceIn(0L, (fps - 1).toLong())
    return String.format(Locale.US, "%02d:%02d:%02d:%02d", hours, minutes, seconds, frames)
  }

  private fun refreshPermissions() {
    hasCameraPermission.value =
      ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    hasAudioPermission.value =
      ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
  }

  private fun requestCameraAndAudioPermissions() {
    permissionLauncher.launch(
      arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    )
  }

  private fun startCameraAndAudioPipeline() {
    val caps = cameraManager.inspectCapabilities(controlState.value.cameraLens)
    if (caps != null) {
      syncManualSliderPositions(caps)
      syncRendererMonitoringFlags()
      cameraManager.openCamera(controlState.value) { isRaw ->
        runOnUiThread {
          controlState.update {
            val correctedMode =
              if (!isRaw && it.captureMode == CaptureMode.RAW_CINEMA_DNG)
                CaptureMode.SLOG3_HEVC_10BIT
              else it.captureMode
            it.copy(
              isUsingRawPipeline = isRaw,
              captureMode = correctedMode,
              recordCinemaDngSequence = if (isRaw) it.recordCinemaDngSequence else false,
            )
          }
          syncRendererMonitoringFlags()
        }
      }
    }
    encoder.startAudioMetering(hasAudioPermission.value)
  }

  private fun syncManualSliderPositions(caps: CameraRawCapabilities) {
    val minIso = caps.sensitivityRange.lower.coerceAtLeast(25)
    val maxIso = caps.sensitivityRange.upper.coerceAtLeast(minIso + 100)
    val currentIso = controlState.value.iso.coerceIn(minIso, maxIso)
    val isoProgress =
      ((ln(currentIso.toDouble() / minIso) / ln(maxIso.toDouble() / minIso)) * 1000.0)
        .roundToInt()
        .coerceIn(0, 1000)
    seekIso.progress = isoProgress

    val fps = controlState.value.frameRate.fps
    val minExp = caps.exposureTimeRangeNs.lower.coerceAtLeast(100_000L)
    val maxExp = minOf(caps.exposureTimeRangeNs.upper, 1_000_000_000L / fps).coerceAtLeast(minExp + 1)
    val currentExp = controlState.value.shutterTimeNs.coerceIn(minExp, maxExp)
    val expProgress =
      ((ln(currentExp.toDouble() / minExp) / ln(maxExp.toDouble() / minExp)) * 1000.0)
        .roundToInt()
        .coerceIn(0, 1000)
    seekShutter.progress = expProgress

    val maxFocus = caps.minFocusDistanceDiopters
    if (maxFocus > 0f) {
      seekFocus.isEnabled = true
      seekFocus.alpha = 1.0f
      val currentFocus = controlState.value.focusDistanceDiopters.coerceIn(0f, maxFocus)
      seekFocus.progress = ((currentFocus / maxFocus) * 1000f).roundToInt().coerceIn(0, 1000)
      controlState.update {
        it.copy(iso = currentIso, shutterTimeNs = currentExp, focusDistanceDiopters = currentFocus)
      }
    } else {
      seekFocus.isEnabled = false
      seekFocus.alpha = 0.4f
      seekFocus.progress = 0
      controlState.update {
        it.copy(
          iso = currentIso,
          shutterTimeNs = currentExp,
          focusDistanceDiopters = 0f,
          manualFocus = false,
        )
      }
    }
  }

  private fun setupComposeOverlay() {
    // Offer bitrates up to what this device's HEVC encoder really accepts (no hard-coded 100-150).
    val maxMbps = encoder.maxBitrateMbps()
    val bitrateOptions =
      listOf(20, 35, 50, 75, 100, 120, 150, 200, 250, 300).filter { it <= maxMbps }
        .ifEmpty { listOf(maxMbps) }
    composeOverlay.setContent {
      MyApplicationTheme {
        val camPerm by hasCameraPermission.collectAsState()
        val micPerm by hasAudioPermission.collectAsState()
        val settingsOpen by showSettingsSheet.collectAsState()
        val state by controlState.collectAsState()
        val caps by cameraManager.capabilities.collectAsState()

        if (!camPerm) {
          PermissionGateOverlay(
            onGrantPermissions = { requestCameraAndAudioPermissions() },
          )
        } else if (settingsOpen) {
          CinemaSettingsOverlay(
            state = state,
            capabilities = caps,
            hasAudioPermission = micPerm,
            bitrateOptions = bitrateOptions,
            onSelectBitrate = { mbps ->
              controlState.update { it.copy(bitrateMbps = mbps) }
            },
            onToggleOis = { enabled ->
              controlState.update { it.copy(opticalStabilization = enabled) }
              cameraManager.updateControlState(controlState.value)
            },
            onToggleCinemaDngSequence = { enabled ->
              controlState.update {
                it.copy(recordCinemaDngSequence = enabled && it.isUsingRawPipeline)
              }
            },
            onRequestMicPermission = { requestCameraAndAudioPermissions() },
            onDismiss = { showSettingsSheet.value = false },
          )
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    if (!pipelineInitialized) return
    refreshPermissions()
    if (hasCameraPermission.value) {
      startCameraAndAudioPipeline()
    }
  }

  override fun onPause() {
    if (!pipelineInitialized) {
      super.onPause()
      return
    }
    if (controlState.value.isRecording) {
      handlePrimaryCaptureAction()
    }
    encoder.stopAudioMetering()
    cameraManager.closeCamera()
    super.onPause()
  }

  override fun onDestroy() {
    if (!pipelineInitialized) {
      super.onDestroy()
      return
    }
    viewfinderInputSurface?.release()
    viewfinderInputSurface = null
    cameraManager.release()
    renderer.release()
    super.onDestroy()
  }
}

@Composable
private fun PermissionGateOverlay(onGrantPermissions: () -> Unit) {
  Surface(
    modifier = Modifier.fillMaxSize(),
    color = MaterialTheme.colorScheme.background.copy(alpha = 0.96f),
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .safeDrawingPadding()
        .padding(24.dp),
      verticalArrangement = Arrangement.Center,
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Icon(
        imageVector = Icons.Default.CameraAlt,
        contentDescription = "Camera permission required",
        tint = CineOrange,
        modifier = Modifier.height(64.dp),
      )
      Spacer(modifier = Modifier.height(16.dp))
      Text(
        text = "CineLog RAW Pipeline",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
      )
      Spacer(modifier = Modifier.height(8.dp))
      Text(
        text =
          "Direct Camera2 capture and 48 kHz audio metering require Camera and Microphone access.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(modifier = Modifier.height(24.dp))
      Button(
        onClick = onGrantPermissions,
        modifier = Modifier.testTag("grant_permissions_button"),
        colors = ButtonDefaults.buttonColors(containerColor = CineOrange),
      ) {
        Text("Enable Camera & Audio", fontWeight = FontWeight.Bold)
      }
    }
  }
}

@Composable
private fun CinemaSettingsOverlay(
  state: CinemaControlState,
  capabilities: CameraRawCapabilities?,
  hasAudioPermission: Boolean,
  bitrateOptions: List<Int>,
  onSelectBitrate: (Int) -> Unit,
  onToggleOis: (Boolean) -> Unit,
  onToggleCinemaDngSequence: (Boolean) -> Unit,
  onRequestMicPermission: () -> Unit,
  onDismiss: () -> Unit,
) {
  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background.copy(alpha = 0.85f))
      .safeDrawingPadding()
      .padding(16.dp),
    contentAlignment = Alignment.Center,
  ) {
    Card(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(16.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(20.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "Cinema Pipeline & Hardware Diagnostics",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
          )
          IconButton(
            onClick = onDismiss,
            modifier = Modifier.testTag("close_settings_button"),
          ) {
            Icon(imageVector = Icons.Default.Close, contentDescription = "Close settings")
          }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
          text = "VIDEO BITRATE (device max ${bitrateOptions.maxOrNull() ?: 0} Mbps)",
          style = MaterialTheme.typography.labelMedium,
          color = CineOrange,
          fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
          modifier = Modifier.horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          bitrateOptions.forEach { mbps ->
            FilterChip(
              selected = state.bitrateMbps == mbps,
              onClick = { onSelectBitrate(mbps) },
              modifier = Modifier.testTag("bitrate_chip_$mbps"),
              label = { Text("$mbps Mbps") },
            )
          }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
              text = "CinemaDNG Sequence (.DNG Frames)",
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              text =
                if (state.isUsingRawPipeline)
                  "Save uncompressed RAW .dng image sequence + WAV instead of .mp4 video"
                else
                  "Requires active RAW_SENSOR pipeline (standard .mp4 video active)",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(
            checked = state.recordCinemaDngSequence && state.isUsingRawPipeline,
            onCheckedChange = onToggleCinemaDngSequence,
            enabled = state.isUsingRawPipeline && !state.isRecording,
            modifier = Modifier.testTag("cinemadng_sequence_switch"),
          )
        }

        if (capabilities?.hasOis == true) {
          Spacer(modifier = Modifier.height(14.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Optical Image Stabilization (OIS)",
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.SemiBold,
            )
            Switch(
              checked = state.opticalStabilization,
              onCheckedChange = onToggleOis,
              modifier = Modifier.testTag("ois_switch"),
            )
          }
        }

        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Text(
          text = "CAMERA2 SENSOR TELEMETRY",
          style = MaterialTheme.typography.labelMedium,
          color = CineCyan,
          fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(8.dp))

        if (capabilities == null) {
          Text("No Camera2 sensor capabilities detected.", style = MaterialTheme.typography.bodySmall)
        } else {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector =
                if (capabilities.isFullySupported) Icons.Default.CheckCircle
                else Icons.Default.Warning,
              contentDescription = "RAW support status",
              tint = if (capabilities.isFullySupported) CineCyan else CineOrange,
            )
            Spacer(modifier = Modifier.padding(4.dp))
            Text(
              text =
                if (capabilities.isFullySupported) "FULL + RAW_SENSOR + MANUAL_SENSOR Active"
                else "GPU OES->S-Log3 Live Fallback Active",
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.SemiBold,
            )
          }
          Spacer(modifier = Modifier.height(10.dp))

          DiagnosticRow("Camera ID", "#${capabilities.cameraId} (${state.cameraLens.label})")
          DiagnosticRow("Hardware Support", capabilities.hardwareLevelName)
          DiagnosticRow("RAW_SENSOR Capability", capabilities.hasRawCapability.toString())
          DiagnosticRow("MANUAL_SENSOR", capabilities.hasManualSensorCapability.toString())
          DiagnosticRow("Bayer CFA Pattern", capabilities.cfaName)
          DiagnosticRow("Sensor Bit Depth", "${capabilities.bitDepthEstimate}-bit (White=${capabilities.whiteLevel})")
          DiagnosticRow("Preview / RAW Size", "${capabilities.previewSize.width}x${capabilities.previewSize.height} / ${capabilities.rawSize.width}x${capabilities.rawSize.height}")
          DiagnosticRow(
            "RAW max fps",
            if (capabilities.rawMinFrameDurationNs > 0L) "${capabilities.maxRawFps}" else "n/a",
          )
          DiagnosticRow("ISO Range", "${capabilities.sensitivityRange.lower} - ${capabilities.sensitivityRange.upper}")
          DiagnosticRow("Active Encoder", state.activeEncoderProfile)
          DiagnosticRow("Audio Input", if (hasAudioPermission) "48 kHz PCM / 320k AAC" else "Mic Permission Denied")
          if (!hasAudioPermission) {
            Spacer(modifier = Modifier.height(8.dp))
            Button(onClick = onRequestMicPermission) {
              Text("Grant Microphone Permission")
            }
          }
          if (state.lastSavedMediaLabel.isNotEmpty()) {
            DiagnosticRow("Last Saved Output", state.lastSavedMediaLabel)
          }
        }
      }
    }
  }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 3.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = value,
      style = MaterialTheme.typography.bodySmall,
      fontFamily = FontFamily.Monospace,
      fontWeight = FontWeight.Medium,
    )
  }
}
