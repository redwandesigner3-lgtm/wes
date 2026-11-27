package com.example.cinema

import android.hardware.camera2.CameraCharacteristics
import android.util.Range
import android.util.Rational
import android.util.Size

enum class CaptureType(val label: String) {
  VIDEO("VIDEO"),
  PHOTO("PHOTO"),
}

enum class CaptureMode(val label: String) {
  SLOG3_HEVC_10BIT("S-LOG3 MP4"),
  RAW_CINEMA_DNG("RAW DNG"),
}

enum class CameraLens(val label: String) {
  BACK("REAR"),
  FRONT("FRONT"),
}

enum class VideoResolution(val label: String, val width: Int, val height: Int) {
  UHD_4K("4K", 3840, 2160),
  FHD_1080P("1080p", 1920, 1080),
}

enum class FrameRate(val fps: Int, val label: String) {
  FPS_24(24, "24fps"),
  FPS_25(25, "25fps"),
  FPS_30(30, "30fps"),
}

data class CameraRawCapabilities(
  val cameraId: String,
  val lensFacing: Int,
  val hardwareLevel: Int,
  val hardwareLevelName: String,
  val hasRawCapability: Boolean,
  val hasManualSensorCapability: Boolean,
  val hasManualPostProcessing: Boolean,
  val rawSize: Size,
  val previewSize: Size,
  val jpegSize: Size,
  val colorFilterArrangement: Int,
  val whiteLevel: Int,
  val blackLevelPattern: FloatArray,
  val sensitivityRange: Range<Int>,
  val exposureTimeRangeNs: Range<Long>,
  val minFocusDistanceDiopters: Float,
  val aeCompRange: Range<Int>,
  val aeCompStep: Rational,
  val colorTransform1: FloatArray,
  val forwardMatrix1: FloatArray?,
  val calibrationTransform1: FloatArray?,
  val sensorOrientation: Int,
  val isFullySupported: Boolean,
  val aeAvailableModes: IntArray = intArrayOf(),
  val afAvailableModes: IntArray = intArrayOf(),
  val awbAvailableModes: IntArray = intArrayOf(),
  val supportedFpsRanges: List<Range<Int>> = emptyList(),
  /** All RAW_SENSOR sizes the HAL exposes (the chosen one is [rawSize]). */
  val rawSizes: List<Size> = emptyList(),
  /** Min frame duration the HAL allows for the chosen RAW size (0 = unknown). */
  val rawMinFrameDurationNs: Long = 0L,
  val hasOis: Boolean = false,
  /** True when SENSOR_TIMESTAMP is in the elapsedRealtime clock domain. */
  val timestampSourceRealtime: Boolean = false,
  /** Second calibration illuminant (usually D65); lets colour matrices follow the white balance. */
  val colorTransform2: FloatArray? = null,
  val forwardMatrix2: FloatArray? = null,
  val illuminant1Kelvin: Int = 2856,
  val illuminant2Kelvin: Int = 6504,
) {
  /** Highest fps the RAW stream can really sustain. */
  val maxRawFps: Int
    get() = if (rawMinFrameDurationNs > 0L) (1_000_000_000L / rawMinFrameDurationNs).toInt() else 30

  val hasAeOff: Boolean
    get() = aeAvailableModes.contains(CameraCharacteristics.CONTROL_AE_MODE_OFF)

  val hasAfOff: Boolean
    get() = afAvailableModes.contains(CameraCharacteristics.CONTROL_AF_MODE_OFF)

  val hasAwbOff: Boolean
    get() = awbAvailableModes.contains(CameraCharacteristics.CONTROL_AWB_MODE_OFF)

  val cfaName: String
    get() =
      when (colorFilterArrangement) {
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
        else -> "N/A"
      }

  val bitDepthEstimate: Int
    get() =
      when {
        !hasRawCapability -> 8
        whiteLevel <= 1023 -> 10
        whiteLevel <= 4095 -> 12
        whiteLevel <= 16383 -> 14
        else -> 16
      }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is CameraRawCapabilities) return false
    return cameraId == other.cameraId &&
      hardwareLevel == other.hardwareLevel &&
      rawSize == other.rawSize &&
      previewSize == other.previewSize
  }

  override fun hashCode(): Int {
    var result = cameraId.hashCode()
    result = 31 * result + hardwareLevel
    result = 31 * result + rawSize.hashCode()
    return result
  }
}

data class CinemaControlState(
  val captureType: CaptureType = CaptureType.VIDEO,
  val cameraLens: CameraLens = CameraLens.BACK,
  val resolution: VideoResolution = VideoResolution.UHD_4K,
  val frameRate: FrameRate = FrameRate.FPS_24,
  val captureMode: CaptureMode = CaptureMode.SLOG3_HEVC_10BIT,
  val recordCinemaDngSequence: Boolean = false,
  val recordRec709Mp4: Boolean = false,
  val wbAuto: Boolean = false,
  val wbKelvin: Int = 5600,
  val exposureCompEv: Float = 0f,
  val manualExposure: Boolean = false,
  val manualFocus: Boolean = false,
  val iso: Int = 400,
  val shutterTimeNs: Long = 20_833_333L,
  val focusDistanceDiopters: Float = 0.0f,
  val showGrid: Boolean = true,
  val showHistogram: Boolean = true,
  val showZebras: Boolean = false,
  val enableRec709MonitoringLut: Boolean = true,
  val enableFocusPeaking: Boolean = false,
  val bitrateMbps: Int = 100,
  val opticalStabilization: Boolean = true,
  val isRecording: Boolean = false,
  val isUsingRawPipeline: Boolean = false,
  val hasFrontCamera: Boolean = false,
  val hasBackCamera: Boolean = true,
  val recordingElapsedMs: Long = 0L,
  val capturedFrames: Long = 0L,
  val encodedFrames: Long = 0L,
  val droppedFrames: Long = 0L,
  val freeStorageBytes: Long = 0L,
  val audioLevelLeftDb: Float = -60f,
  val audioLevelRightDb: Float = -60f,
  val activeEncoderProfile: String = "HEVC Main10 (10-bit)",
  val lastSavedMediaLabel: String = "",
  val pipelineError: String? = null,
)
