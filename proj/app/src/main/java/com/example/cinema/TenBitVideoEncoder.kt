package com.example.cinema

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.sqrt

data class EncoderStats(
  val capturedFrames: Long,
  val encodedFrames: Long,
  val droppedFrames: Long,
  val elapsedMs: Long,
  val activeProfileLabel: String,
  val savedOutputLabel: String,
)

private data class DngFrameJob(
  val frameIndex: Int,
  val rawBytes: ByteBuffer,
  val size: Size,
  val characteristics: CameraCharacteristics,
  val captureResult: TotalCaptureResult,
)

/** One CinemaDNG recording session: its own queue, writer threads and output folder. */
private class DngSession(val folderName: String, capacity: Int) {
  val queue = ArrayBlockingQueue<DngFrameJob>(capacity)
  val done = AtomicBoolean(false)
  val writers = ArrayList<Thread>()
  val frameSequence = AtomicInteger(0)
}

/**
 * Handles:
 *  1) HEVC Main10 (10-bit) / Main / AVC video encoding via MediaCodec Surface input.
 *  2) Uncompressed CinemaDNG (.dng) frame sequence + 48 kHz 16-bit PCM .WAV recording.
 *  3) Single-frame still photo saving (.jpg and .dng).
 *  4) Real-time stereo/mono AudioRecord dBFS level metering.
 *
 * Timestamps: video frames reach MediaCodec with `cameraTimestamp - recordingTimeBaseNs()`;
 * audio is stamped from the same clock, so both tracks start near 0 and stay in sync.
 */
class TenBitVideoEncoder(
  private val context: Context,
  private val onAudioLevels: (leftDb: Float, rightDb: Float) -> Unit,
  private val onStatsUpdated: (EncoderStats) -> Unit,
  private val onEncoderError: (String) -> Unit,
) {
  companion object {
    private const val TAG = "TenBitVideoEncoder"
    private const val AUDIO_SAMPLE_RATE = 48_000
    private const val AUDIO_BITRATE = 320_000
    private const val DNG_QUEUE_CAPACITY = 8
    private const val DNG_MAX_BUFFERS = 10
    private const val DNG_WRITER_THREADS = 2
    private const val STATS_MIN_INTERVAL_MS = 250L
    private const val EXIF_ORIENTATION_NORMAL = 1
    private const val EXIF_ORIENTATION_ROTATE_90 = 6
    private const val EXIF_ORIENTATION_ROTATE_180 = 3
    private const val EXIF_ORIENTATION_ROTATE_270 = 8
  }

  private val isRecording = AtomicBoolean(false)
  private val isMeterRunning = AtomicBoolean(false)
  private val stopRequested = AtomicBoolean(false)

  private val capturedFrames = AtomicLong(0L)
  private val encodedFrames = AtomicLong(0L)
  private val droppedFrames = AtomicLong(0L)
  private var recordingStartWallMs = 0L
  @Volatile private var activeProfileLabel = "HEVC Main10 (10-bit)"
  @Volatile private var currentOutputLabel = ""
  @Volatile private var currentMode = CaptureMode.SLOG3_HEVC_10BIT
  private val lastStatsEmitMs = AtomicLong(0L)

  // ---- clock shared by video (camera timestamps) and audio ----
  @Volatile private var useRealtimeClock = true
  private val recordingT0Ns = AtomicLong(0L)

  private var videoCodec: MediaCodec? = null
  private var audioCodec: MediaCodec? = null
  private var mediaMuxer: MediaMuxer? = null
  private var muxerOutputPfd: ParcelFileDescriptor? = null
  private var muxerMediaUri: Uri? = null
  private var videoTrackIndex = -1
  private var audioTrackIndex = -1
  private var muxerStarted = false
  private var hasAudioTrack = false
  private val muxerLock = Any()
  private var muxerStartedLatch = CountDownLatch(1)
  private var hevc10BitCodecActive = false

  private var videoDrainThread: Thread? = null
  private var audioDrainThread: Thread? = null

  private var audioRecord: AudioRecord? = null
  private var audioCaptureThread: Thread? = null
  @Volatile private var audioChannelCount = 2
  private val audioFramesFed = AtomicLong(0L)
  private val audioFirstPtsUs = AtomicLong(-1L)
  private val audioLastPtsUs = AtomicLong(0L)

  // WAV (CinemaDNG mode)
  private var wavChannel: FileChannel? = null
  private var wavPfd: ParcelFileDescriptor? = null
  private var wavUri: Uri? = null
  private val wavBytesWritten = AtomicLong(0L)
  private val wavLock = Any()

  // DNG
  @Volatile private var dngSession: DngSession? = null
  private val dngPoolLock = Any()
  private var dngPool: ArrayBlockingQueue<ByteBuffer>? = null
  private var dngPoolAllocated = 0
  private var dngPoolFrameBytes = 0

  // ------------------------------------------------------------------------------------------
  // Codec discovery
  // ------------------------------------------------------------------------------------------

  private fun findEncoder(mime: String, needMain10: Boolean): MediaCodecInfo? {
    val infos =
      MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
        info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
      }
    val sorted =
      infos.sortedBy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isSoftwareOnly) 1 else 0
      }
    return sorted.firstOrNull { info ->
      if (!needMain10) {
        true
      } else {
        runCatching {
            info.getCapabilitiesForType(mime).profileLevels.any {
              it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            }
          }
          .getOrDefault(false)
      }
    }
  }

  fun queryHevc10BitSupport(): Pair<Boolean, String> {
    val main10 = findEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, needMain10 = true)
    if (main10 != null) return true to "HEVC Main10 (${main10.name})"
    val hevc = findEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, needMain10 = false)
    return false to (if (hevc != null) "HEVC Main (8-bit)" else "H.264 AVC Fallback")
  }

  /** Highest bitrate (Mbps) the best HEVC encoder on this device accepts. */
  fun maxBitrateMbps(): Int {
    val info =
      findEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, needMain10 = true)
        ?: findEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, needMain10 = false)
        ?: findEncoder(MediaFormat.MIMETYPE_VIDEO_AVC, needMain10 = false)
        ?: return 100
    val mime =
      info.supportedTypes.firstOrNull {
        it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) ||
          it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
      } ?: return 100
    val upper =
      runCatching {
          info.getCapabilitiesForType(mime).videoCapabilities?.bitrateRange?.upper?.toLong() ?: 0L
        }
        .getOrDefault(0L)
    return if (upper <= 0L) 100 else (upper / 1_000_000L).toInt().coerceIn(10, 400)
  }

  // ------------------------------------------------------------------------------------------
  // Clock helpers
  // ------------------------------------------------------------------------------------------

  private fun clockNowNs(): Long =
    if (useRealtimeClock) SystemClock.elapsedRealtimeNanos() else System.nanoTime()

  /** Camera timestamps minus this value are the presentation times given to MediaCodec. */
  fun recordingTimeBaseNs(): Long = recordingT0Ns.get()

  // ------------------------------------------------------------------------------------------
  // Audio metering / capture
  // ------------------------------------------------------------------------------------------

  @SuppressLint("MissingPermission")
  fun startAudioMetering(hasMicPermission: Boolean) {
    if (!hasMicPermission || isMeterRunning.getAndSet(true)) return

    audioCaptureThread =
      Thread(
          {
            val stereoMinBuf =
              AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
              )
            val useStereo = stereoMinBuf > 0
            audioChannelCount = if (useStereo) 2 else 1
            val channelConfig =
              if (useStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val minBuf =
              AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
              )
            if (minBuf <= 0) {
              isMeterRunning.set(false)
              return@Thread
            }

            var recorder: AudioRecord? = null
            for (source in
              intArrayOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.MIC,
              )) {
              val candidate =
                try {
                  AudioRecord(
                    source,
                    AUDIO_SAMPLE_RATE,
                    channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 4,
                  )
                } catch (_: Throwable) {
                  null
                }
              if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                recorder = candidate
                break
              }
              candidate?.release()
            }

            if (recorder == null) {
              isMeterRunning.set(false)
              return@Thread
            }

            val rec: AudioRecord = recorder
            audioRecord = rec
            val shortBuf = ShortArray(2048)
            val byteBuf = ByteArray(shortBuf.size * 2)

            try {
              rec.startRecording()
              while (isMeterRunning.get()) {
                val readSamples = rec.read(shortBuf, 0, shortBuf.size)
                if (readSamples > 0) {
                  computeAndDispatchLevels(shortBuf, readSamples, audioChannelCount)

                  if (isRecording.get()) {
                    var bIdx = 0
                    for (i in 0 until readSamples) {
                      val s = shortBuf[i].toInt()
                      byteBuf[bIdx++] = (s and 0xFF).toByte()
                      byteBuf[bIdx++] = ((s ushr 8) and 0xFF).toByte()
                    }
                    if (currentMode == CaptureMode.SLOG3_HEVC_10BIT) {
                      runCatching { feedAudioEncoder(byteBuf, readSamples * 2) }
                        .onFailure { Log.w(TAG, "audio encoder feed failed", it) }
                    } else {
                      runCatching { writeWavPcmData(byteBuf, readSamples * 2) }
                    }
                  }
                }
              }
            } catch (t: Throwable) {
              Log.e(TAG, "AudioRecord capture error", t)
            } finally {
              runCatching {
                rec.stop()
                rec.release()
              }
              audioRecord = null
              isMeterRunning.set(false)
            }
          },
          "CinemaAudioThread",
        )
        .apply { start() }
  }

  fun stopAudioMetering() {
    isMeterRunning.set(false)
    runCatching { audioCaptureThread?.join(800) }
    audioCaptureThread = null
  }

  private fun computeAndDispatchLevels(samples: ShortArray, count: Int, channels: Int) {
    var sumL = 0.0
    var sumR = 0.0
    var countL = 0
    var countR = 0
    if (channels == 2) {
      var i = 0
      while (i + 1 < count) {
        val l = samples[i].toDouble() / 32768.0
        val r = samples[i + 1].toDouble() / 32768.0
        sumL += l * l
        sumR += r * r
        countL++
        countR++
        i += 2
      }
    } else {
      for (i in 0 until count) {
        val m = samples[i].toDouble() / 32768.0
        sumL += m * m
        countL++
      }
      sumR = sumL
      countR = countL
    }
    val rmsL = if (countL > 0) sqrt(sumL / countL) else 0.0
    val rmsR = if (countR > 0) sqrt(sumR / countR) else 0.0
    val dbL = if (rmsL > 1e-6) (20.0 * log10(rmsL)).toFloat().coerceIn(-60f, 0f) else -60f
    val dbR = if (rmsR > 1e-6) (20.0 * log10(rmsR)).toFloat().coerceIn(-60f, 0f) else -60f
    onAudioLevels(dbL, dbR)
  }

  // ------------------------------------------------------------------------------------------
  // Video (HEVC / AVC) recording
  // ------------------------------------------------------------------------------------------

  /**
   * @param rec709Tagging tag the stream as BT.709 SDR (monitoring-LUT MP4). Log files are
   *   deliberately NOT tagged as PQ/HLG: MediaCodec cannot signal S-Log3, and a wrong PQ tag makes
   *   players/NLEs apply an HDR transform on top of the log curve.
   * @param realtimeClock true when the camera's SENSOR_TIMESTAMP is in elapsedRealtime domain.
   */
  fun startHevc10BitRecording(
    resolution: VideoResolution,
    fps: Int,
    bitrateMbps: Int,
    orientationHintDeg: Int,
    hasMicPermission: Boolean,
    rec709Tagging: Boolean = false,
    realtimeClock: Boolean = true,
  ): Pair<Surface, VideoResolution>? {
    if (isRecording.get()) return null
    currentMode = CaptureMode.SLOG3_HEVC_10BIT
    stopRequested.set(false)
    capturedFrames.set(0L)
    encodedFrames.set(0L)
    droppedFrames.set(0L)
    audioFramesFed.set(0L)
    audioFirstPtsUs.set(-1L)
    audioLastPtsUs.set(0L)
    videoTrackIndex = -1
    audioTrackIndex = -1
    muxerStarted = false
    muxerStartedLatch = CountDownLatch(1)
    hasAudioTrack = hasMicPermission && isMeterRunning.get()
    useRealtimeClock = realtimeClock

    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val tag = if (rec709Tagging) "REC709" else "SLOG3"
    val fileName = "CINELOG_${tag}_${resolution.label}_${fps}fps_$timestamp.mp4"
    currentOutputLabel = "Movies/CineLogRAW/$fileName"

    try {
      val (vCodec, profileLabel, actualResolution) =
        createConfiguredVideoCodec(resolution, fps, bitrateMbps, rec709Tagging)
      activeProfileLabel = profileLabel
      val inputSurface = vCodec.createInputSurface()
      vCodec.start()
      videoCodec = vCodec

      if (hasAudioTrack) {
        val audioFormat =
          MediaFormat.createAudioFormat(
              MediaFormat.MIMETYPE_AUDIO_AAC,
              AUDIO_SAMPLE_RATE,
              audioChannelCount,
            )
            .apply {
              setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
              )
              setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
              setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aCodec.start()
        audioCodec = aCodec
      }

      mediaMuxer = createMp4Muxer(fileName).apply { setOrientationHint(orientationHintDeg) }

      recordingStartWallMs = System.currentTimeMillis()
      recordingT0Ns.set(clockNowNs())
      isRecording.set(true)

      startDrainThreads()
      emitStats(force = true)
      return inputSurface to actualResolution
    } catch (t: Throwable) {
      Log.e(TAG, "Failed to start video encoder", t)
      onEncoderError("Video encoder init failed: ${t.message}")
      cleanupHevcResources()
      return null
    }
  }

  /** Called by the renderer once it knows whether the encoder surface really is 10-bit. */
  fun noteEglBitDepth(is10Bit: Boolean) {
    if (hevc10BitCodecActive && !is10Bit && !activeProfileLabel.contains("8-bit EGL")) {
      activeProfileLabel = "$activeProfileLabel [8-bit EGL input]"
      onEncoderError(
        "This GPU/encoder combination gave an 8-bit input surface: the file is HEVC Main10 but " +
          "only has 8-bit precision."
      )
      emitStats(force = true)
    }
  }

  private data class VideoAttempt(
    val mime: String,
    val main10: Boolean,
    val res: VideoResolution,
  )

  private fun createConfiguredVideoCodec(
    resolution: VideoResolution,
    fps: Int,
    bitrateMbps: Int,
    rec709Tagging: Boolean,
  ): Triple<MediaCodec, String, VideoResolution> {
    val hevc = MediaFormat.MIMETYPE_VIDEO_HEVC
    val avc = MediaFormat.MIMETYPE_VIDEO_AVC
    val fhd = VideoResolution.FHD_1080P
    val attempts =
      listOf(
          VideoAttempt(hevc, true, resolution),
          VideoAttempt(hevc, false, resolution),
          VideoAttempt(hevc, true, fhd),
          VideoAttempt(hevc, false, fhd),
          VideoAttempt(avc, false, resolution),
          VideoAttempt(avc, false, fhd),
        )
        .distinct()

    var lastError: Throwable? = null
    val skipped = ArrayList<String>()
    for (attempt in attempts) {
      val info = findEncoder(attempt.mime, attempt.main10)
      if (info == null) {
        continue
      }
      var codec: MediaCodec? = null
      try {
        val caps = info.getCapabilitiesForType(attempt.mime)
        val vc = caps.videoCapabilities
        val res = attempt.res
        if (vc != null &&
          (!vc.isSizeSupported(res.width, res.height) ||
            !vc.areSizeAndRateSupported(res.width, res.height, fps.toDouble()))
        ) {
          skipped.add("${info.name}: ${res.label}@${fps} unsupported")
          continue
        }

        var bitrate = bitrateMbps.coerceAtLeast(1) * 1_000_000
        if (vc != null) bitrate = vc.bitrateRange.clamp(bitrate)

        val format =
          MediaFormat.createVideoFormat(attempt.mime, res.width, res.height).apply {
            setInteger(
              MediaFormat.KEY_COLOR_FORMAT,
              MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            val enc = caps.encoderCapabilities
            if (enc != null) {
              when {
                enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) ->
                  setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                  )
                enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) ->
                  setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                  )
              }
            }
            if (attempt.mime == hevc) {
              setInteger(
                MediaFormat.KEY_PROFILE,
                if (attempt.main10) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
              )
            }
            if (rec709Tagging) {
              setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
              setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
              setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else {
              // Log: BT.709 matrix (so every NLE decodes YCbCr->RGB identically), full range,
              // and no transfer tag (NOT PQ/HLG).
              setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
              setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            }
          }
        codec = MediaCodec.createByCodecName(info.name)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        hevc10BitCodecActive = attempt.mime == hevc && attempt.main10
        val codecLabel =
          when {
            attempt.mime == hevc && attempt.main10 -> "HEVC Main10 10-bit"
            attempt.mime == hevc -> "HEVC Main 8-bit"
            else -> "H.264 AVC 8-bit"
          }
        val label =
          "$codecLabel ${res.label} ${bitrate / 1_000_000} Mbps (${info.name})"
        if (res != resolution) {
          onEncoderError(
            "${resolution.label} @ ${fps}fps is not supported by this device's encoder; recording ${res.label}."
          )
        }
        return Triple(codec, label, res)
      } catch (t: Throwable) {
        lastError = t
        Log.w(TAG, "Encoder attempt failed: ${attempt} (${info.name})", t)
        runCatching { codec?.release() }
      }
    }
    throw lastError
      ?: IllegalStateException(
        "No supported video encoder found" +
          (if (skipped.isNotEmpty()) " (" + skipped.joinToString("; ") + ")" else "")
      )
  }

  // ------------------------------------------------------------------------------------------
  // CinemaDNG recording
  // ------------------------------------------------------------------------------------------

  fun startCinemaDngRecording(hasMicPermission: Boolean) {
    if (isRecording.get()) return
    currentMode = CaptureMode.RAW_CINEMA_DNG
    stopRequested.set(false)
    capturedFrames.set(0L)
    encodedFrames.set(0L)
    droppedFrames.set(0L)
    wavBytesWritten.set(0L)
    audioFramesFed.set(0L)

    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val folder = "DNG_$timestamp"
    currentOutputLabel = "Download/CineLogRAW/$folder/"
    activeProfileLabel = "Uncompressed CinemaDNG + 48kHz WAV"

    if (hasMicPermission) {
      runCatching { initWavFile(timestamp, folder) }
        .onFailure { Log.e(TAG, "WAV init failed", it) }
    }

    val session = DngSession(folder, DNG_QUEUE_CAPACITY)
    dngSession = session
    recordingStartWallMs = System.currentTimeMillis()
    isRecording.set(true)

    repeat(DNG_WRITER_THREADS) { idx ->
      val t =
        Thread(
          {
            while (!session.done.get() || session.queue.isNotEmpty()) {
              val job = session.queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
              writeSingleDngFrame(job, session.folderName)
            }
          },
          "CinemaDngWriter-$idx",
        )
      session.writers.add(t)
      t.start()
    }

    emitStats(force = true)
  }

  fun enqueueDngFrame(
    rawBuffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStrideBytes: Int,
    characteristics: CameraCharacteristics,
    captureResult: TotalCaptureResult,
  ) {
    if (!isRecording.get() || currentMode != CaptureMode.RAW_CINEMA_DNG) return
    val session = dngSession ?: return

    val frameBytes = width * 2 * height
    val dst = acquireDngBuffer(frameBytes)
    if (dst == null) {
      droppedFrames.incrementAndGet()
      emitStats()
      return
    }
    packRawBufferInto(dst, rawBuffer, width, height, rowStrideBytes)
    val frameNum = session.frameSequence.incrementAndGet()
    val accepted =
      session.queue.offer(
        DngFrameJob(
          frameIndex = frameNum,
          rawBytes = dst,
          size = Size(width, height),
          characteristics = characteristics,
          captureResult = captureResult,
        )
      )
    if (!accepted) {
      releaseDngBuffer(dst)
      droppedFrames.incrementAndGet()
    }
    emitStats()
  }

  private fun acquireDngBuffer(frameBytes: Int): ByteBuffer? {
    synchronized(dngPoolLock) {
      if (dngPool == null || dngPoolFrameBytes != frameBytes) {
        dngPool = ArrayBlockingQueue(DNG_MAX_BUFFERS)
        dngPoolAllocated = 0
        dngPoolFrameBytes = frameBytes
      }
      val pool = dngPool!!
      val reused = pool.poll()
      if (reused != null) return reused
      if (dngPoolAllocated < DNG_MAX_BUFFERS) {
        return try {
          val b = ByteBuffer.allocateDirect(frameBytes).order(ByteOrder.nativeOrder())
          dngPoolAllocated++
          b
        } catch (t: Throwable) {
          Log.w(TAG, "DNG buffer allocation failed", t)
          null
        }
      }
      return null
    }
  }

  private fun releaseDngBuffer(buf: ByteBuffer) {
    synchronized(dngPoolLock) {
      val pool = dngPool ?: return
      if (buf.capacity() == dngPoolFrameBytes) {
        buf.clear()
        pool.offer(buf)
      }
    }
  }

  private fun packRawBufferInto(
    dst: ByteBuffer,
    rawBuffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStrideBytes: Int,
  ) {
    val expectedRowBytes = width * 2
    dst.clear()
    val src = rawBuffer.duplicate()
    val basePos = src.position()
    if (rowStrideBytes == expectedRowBytes) {
      src.limit(basePos + expectedRowBytes * height)
      dst.put(src)
    } else {
      val rowScratch = ByteArray(expectedRowBytes)
      for (row in 0 until height) {
        src.position(basePos + row * rowStrideBytes)
        src.get(rowScratch, 0, expectedRowBytes)
        dst.put(rowScratch)
      }
    }
    dst.flip()
  }

  // ------------------------------------------------------------------------------------------
  // Stills
  // ------------------------------------------------------------------------------------------

  fun saveJpegPhoto(jpegBytes: ByteArray): String {
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val fileName = "IMG_$timestamp.jpg"
    val ok =
      writeToStorage(
        collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        relPath = "${Environment.DIRECTORY_PICTURES}/CineLogRAW",
        legacyDirType = Environment.DIRECTORY_PICTURES,
        legacySub = "CineLogRAW",
        fileName = fileName,
        mime = "image/jpeg",
      ) { out ->
        out.write(jpegBytes)
      }
    return if (ok) "Pictures/CineLogRAW/$fileName" else ""
  }

  fun saveSingleDngPhoto(
    rawBuffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStrideBytes: Int,
    characteristics: CameraCharacteristics,
    captureResult: TotalCaptureResult,
  ): String {
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val fileName = "RAW_$timestamp.dng"
    val packed = ByteBuffer.allocateDirect(width * 2 * height).order(ByteOrder.nativeOrder())
    packRawBufferInto(packed, rawBuffer, width, height, rowStrideBytes)
    val ok =
      writeDng(
        fileName = fileName,
        subFolder = "",
        sequence = false,
        size = Size(width, height),
        packedBytes = packed,
        characteristics = characteristics,
        captureResult = captureResult,
      )
    return if (ok) "Pictures/CineLogRAW/$fileName" else ""
  }

  // ------------------------------------------------------------------------------------------
  // Stats
  // ------------------------------------------------------------------------------------------

  fun onRawFrameCaptured() {
    if (isRecording.get()) {
      capturedFrames.incrementAndGet()
      emitStats()
    }
  }

  fun onHevcFrameEncoded() {
    if (isRecording.get()) {
      encodedFrames.incrementAndGet()
      emitStats()
    }
  }

  fun onFrameDropped() {
    if (isRecording.get()) {
      droppedFrames.incrementAndGet()
      emitStats()
    }
  }

  fun stopRecording(): String {
    if (!isRecording.compareAndSet(true, false)) return ""
    stopRequested.set(true)

    if (currentMode == CaptureMode.SLOG3_HEVC_10BIT) {
      runCatching { videoCodec?.signalEndOfInputStream() }
      runCatching { videoDrainThread?.join(2500) }
      runCatching { audioDrainThread?.join(1500) }
      cleanupHevcResources()
    } else {
      val session = dngSession
      dngSession = null
      session?.done?.set(true)
      // Finish the remaining queued frames and the WAV header off the UI thread.
      Thread(
          {
            session?.writers?.forEach { runCatching { it.join(60_000) } }
            finalizeWavFile()
            emitStats(force = true)
          },
          "CinemaDngFinalizer",
        )
        .start()
    }

    val saved = currentOutputLabel
    emitStats(force = true)
    return saved
  }

  private fun writeSingleDngFrame(job: DngFrameJob, subFolder: String) {
    val fileName = String.format(Locale.US, "FRAME_%06d.dng", job.frameIndex)
    val ok =
      writeDng(
        fileName = fileName,
        subFolder = subFolder,
        sequence = true,
        size = job.size,
        packedBytes = job.rawBytes,
        characteristics = job.characteristics,
        captureResult = job.captureResult,
      )
    releaseDngBuffer(job.rawBytes)
    if (ok) {
      encodedFrames.incrementAndGet()
    } else {
      droppedFrames.incrementAndGet()
    }
    emitStats()
  }

  private fun writeDng(
    fileName: String,
    subFolder: String,
    sequence: Boolean,
    size: Size,
    packedBytes: ByteBuffer,
    characteristics: CameraCharacteristics,
    captureResult: TotalCaptureResult,
  ): Boolean {
    // Sequences go to Downloads/CineLogRAW/<session>/ so thousands of frames do not flood the
    // Gallery and the WAV can live in the same folder; single stills go to Pictures/CineLogRAW.
    val collection: Uri
    val relPath: String
    val legacyType: String
    val legacySub: String
    if (sequence && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
      relPath = "${Environment.DIRECTORY_DOWNLOADS}/CineLogRAW/$subFolder"
      legacyType = Environment.DIRECTORY_DOWNLOADS
      legacySub = "CineLogRAW/$subFolder"
    } else {
      collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
      relPath =
        if (subFolder.isNotEmpty()) "${Environment.DIRECTORY_PICTURES}/CineLogRAW/$subFolder"
        else "${Environment.DIRECTORY_PICTURES}/CineLogRAW"
      legacyType = Environment.DIRECTORY_PICTURES
      legacySub = if (subFolder.isNotEmpty()) "CineLogRAW/$subFolder" else "CineLogRAW"
    }
    return writeToStorage(
      collection = collection,
      relPath = relPath,
      legacyDirType = legacyType,
      legacySub = legacySub,
      fileName = fileName,
      mime = "image/x-adobe-dng",
    ) { out ->
      DngCreator(characteristics, captureResult).use { dng ->
        if (!sequence) {
          val sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
          dng.setOrientation(
            when (sensorOrientation) {
              90 -> EXIF_ORIENTATION_ROTATE_90
              180 -> EXIF_ORIENTATION_ROTATE_180
              270 -> EXIF_ORIENTATION_ROTATE_270
              else -> EXIF_ORIENTATION_NORMAL
            }
          )
        }
        packedBytes.position(0)
        dng.writeByteBuffer(out, size, packedBytes, 0L)
      }
    }
  }

  /** Writes a new file through MediaStore (Q+) or the app's external dir (older), atomically. */
  private fun writeToStorage(
    collection: Uri,
    relPath: String,
    legacyDirType: String,
    legacySub: String,
    fileName: String,
    mime: String,
    writer: (OutputStream) -> Unit,
  ): Boolean {
    var outStream: OutputStream? = null
    var pendingUri: Uri? = null
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values =
          ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
          }
        val uri = context.contentResolver.insert(collection, values)
        pendingUri = uri
        if (uri != null) outStream = context.contentResolver.openOutputStream(uri)
      } else {
        val dir = File(context.getExternalFilesDir(legacyDirType), legacySub).apply { mkdirs() }
        outStream = BufferedOutputStream(FileOutputStream(File(dir, fileName)))
      }
      val out = outStream ?: return false
      writer(out)
      out.flush()
      out.close()
      outStream = null
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pendingUri != null) {
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        context.contentResolver.update(pendingUri, done, null, null)
      }
      true
    } catch (t: Throwable) {
      Log.e(TAG, "Failed to write $fileName", t)
      runCatching { outStream?.close() }
      if (pendingUri != null) runCatching { context.contentResolver.delete(pendingUri, null, null) }
      false
    }
  }

  // ------------------------------------------------------------------------------------------
  // WAV (CinemaDNG sessions)
  // ------------------------------------------------------------------------------------------

  private fun initWavFile(timestamp: String, folder: String) {
    val fileName = "AUDIO_$timestamp.wav"
    synchronized(wavLock) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values =
          ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
            put(
              MediaStore.MediaColumns.RELATIVE_PATH,
              "${Environment.DIRECTORY_DOWNLOADS}/CineLogRAW/$folder",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
          }
        val uri =
          context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore insert failed for WAV")
        wavUri = uri
        val pfd =
          context.contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Cannot open WAV file descriptor")
        wavPfd = pfd
        wavChannel = FileOutputStream(pfd.fileDescriptor).channel
      } else {
        val dir =
          File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "CineLogRAW/$folder")
            .apply { mkdirs() }
        wavChannel = RandomAccessFile(File(dir, fileName), "rw").channel
      }
      wavChannel?.write(ByteBuffer.wrap(ByteArray(44)))
    }
  }

  private fun writeWavPcmData(pcmBytes: ByteArray, length: Int) {
    synchronized(wavLock) {
      val ch = wavChannel ?: return
      ch.write(ByteBuffer.wrap(pcmBytes, 0, length))
      wavBytesWritten.addAndGet(length.toLong())
    }
  }

  private fun finalizeWavFile() {
    synchronized(wavLock) {
      val ch = wavChannel ?: return
      wavChannel = null
      runCatching {
        val dataSize = wavBytesWritten.get()
        val channels = audioChannelCount
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((dataSize + 36).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(AUDIO_SAMPLE_RATE)
        header.putInt(AUDIO_SAMPLE_RATE * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize.toInt())
        header.flip()
        ch.position(0)
        ch.write(header)
      }
      runCatching { ch.close() }
      runCatching { wavPfd?.close() }
      wavPfd = null
      val uri = wavUri
      wavUri = null
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null) {
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        runCatching { context.contentResolver.update(uri, done, null, null) }
      }
    }
  }

  // ------------------------------------------------------------------------------------------
  // MP4 muxing / audio encoding
  // ------------------------------------------------------------------------------------------

  private fun createMp4Muxer(fileName: String): MediaMuxer {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values =
        ContentValues().apply {
          put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
          put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
          put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/CineLogRAW")
          put(MediaStore.Video.Media.IS_PENDING, 1)
        }
      val uri =
        context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
          ?: throw IllegalStateException("MediaStore insert failed")
      muxerMediaUri = uri
      val pfd =
        context.contentResolver.openFileDescriptor(uri, "rw")
          ?: throw IllegalStateException("Could not open MediaStore file descriptor")
      muxerOutputPfd = pfd
      return MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    } else {
      val dir =
        File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "CineLogRAW").apply {
          mkdirs()
        }
      val file = File(dir, fileName)
      return MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }
  }

  /**
   * Feeds PCM to AAC with timestamps from the same clock as the camera frames. The first chunk is
   * stamped "now - chunk duration - T0"; subsequent chunks advance by their sample count, so there
   * is no jitter and no drift between audio and video.
   */
  private fun feedAudioEncoder(pcmBytes: ByteArray, length: Int) {
    val codec = audioCodec ?: return
    val channels = audioChannelCount.coerceAtLeast(1)
    val bytesPerFrame = channels * 2
    var offset = 0
    while (offset < length) {
      val inputIdx =
        runCatching { codec.dequeueInputBuffer(20_000) }.getOrDefault(-1)
      if (inputIdx < 0) {
        // Encoder is behind. Count the skipped frames so later chunks keep the correct time.
        audioFramesFed.addAndGet(((length - offset) / bytesPerFrame).toLong())
        return
      }
      val buf = codec.getInputBuffer(inputIdx) ?: return
      buf.clear()
      val toWrite = minOf(length - offset, buf.remaining()) / bytesPerFrame * bytesPerFrame
      if (toWrite <= 0) {
        codec.queueInputBuffer(inputIdx, 0, 0, audioLastPtsUs.get(), 0)
        return
      }
      buf.put(pcmBytes, offset, toWrite)

      val frames = toWrite / bytesPerFrame
      if (audioFirstPtsUs.get() < 0L) {
        val chunkNs = frames.toLong() * 1_000_000_000L / AUDIO_SAMPLE_RATE
        val startNs = clockNowNs() - chunkNs - recordingT0Ns.get()
        audioFirstPtsUs.set((startNs / 1000L).coerceAtLeast(0L))
      }
      val ptsUs =
        audioFirstPtsUs.get() + audioFramesFed.get() * 1_000_000L / AUDIO_SAMPLE_RATE
      audioLastPtsUs.set(ptsUs)
      codec.queueInputBuffer(inputIdx, 0, toWrite, ptsUs, 0)
      audioFramesFed.addAndGet(frames.toLong())
      offset += toWrite
    }
  }

  private fun startDrainThreads() {
    videoDrainThread =
      Thread({ drainEncoder(isVideo = true) }, "HevcVideoDrainThread").apply { start() }
    if (hasAudioTrack && audioCodec != null) {
      audioDrainThread =
        Thread({ drainEncoder(isVideo = false) }, "AacAudioDrainThread").apply { start() }
    }
  }

  private fun drainEncoder(isVideo: Boolean) {
    val codec = (if (isVideo) videoCodec else audioCodec) ?: return
    val info = MediaCodec.BufferInfo()
    var eosSentToAudio = false
    val drainStartMs = System.currentTimeMillis()

    while (true) {
      if (!isVideo && stopRequested.get() && !eosSentToAudio) {
        val inIdx = runCatching { codec.dequeueInputBuffer(10_000) }.getOrDefault(-1)
        if (inIdx >= 0) {
          codec.queueInputBuffer(
            inIdx,
            0,
            0,
            audioLastPtsUs.get(),
            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
          )
          eosSentToAudio = true
        }
      }

      val outIdx =
        try {
          codec.dequeueOutputBuffer(info, 15_000)
        } catch (t: Throwable) {
          Log.e(TAG, "dequeueOutputBuffer error (video=$isVideo)", t)
          break
        }

      when {
        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return@synchronized
            if (!muxerStarted) {
              if (isVideo) {
                videoTrackIndex = muxer.addTrack(codec.outputFormat)
              } else if (hasAudioTrack) {
                audioTrackIndex = muxer.addTrack(codec.outputFormat)
              }
              val ready = videoTrackIndex >= 0 && (!hasAudioTrack || audioTrackIndex >= 0)
              if (ready) {
                muxer.start()
                muxerStarted = true
                muxerStartedLatch.countDown()
              }
            }
          }
        }
        outIdx >= 0 -> {
          val encodedData = codec.getOutputBuffer(outIdx)
          if (encodedData != null &&
            info.size > 0 &&
            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
          ) {
            if (!muxerStarted && !stopRequested.get()) {
              runCatching { muxerStartedLatch.await(100, TimeUnit.MILLISECONDS) }
            }
            if (isVideo &&
              !muxerStarted &&
              videoTrackIndex >= 0 &&
              (stopRequested.get() || System.currentTimeMillis() - drainStartMs > 1000L)
            ) {
              synchronized(muxerLock) {
                val muxer = mediaMuxer
                if (muxer != null && !muxerStarted && videoTrackIndex >= 0) {
                  hasAudioTrack = false
                  muxer.start()
                  muxerStarted = true
                  muxerStartedLatch.countDown()
                }
              }
            }
            synchronized(muxerLock) {
              if (muxerStarted) {
                val track = if (isVideo) videoTrackIndex else audioTrackIndex
                if (track >= 0) {
                  encodedData.position(info.offset)
                  encodedData.limit(info.offset + info.size)
                  mediaMuxer?.writeSampleData(track, encodedData, info)
                }
              }
            }
          }
          codec.releaseOutputBuffer(outIdx, false)
          if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            break
          }
        }
      }

      if (isVideo &&
        hasAudioTrack &&
        videoTrackIndex >= 0 &&
        audioTrackIndex < 0 &&
        !muxerStarted &&
        (stopRequested.get() || System.currentTimeMillis() - drainStartMs > 1000L)
      ) {
        synchronized(muxerLock) {
          val muxer = mediaMuxer
          if (muxer != null && !muxerStarted && videoTrackIndex >= 0) {
            hasAudioTrack = false
            muxer.start()
            muxerStarted = true
            muxerStartedLatch.countDown()
          }
        }
      }
    }
  }

  private fun cleanupHevcResources() {
    runCatching { videoCodec?.stop() }
    runCatching { videoCodec?.release() }
    videoCodec = null

    runCatching { audioCodec?.stop() }
    runCatching { audioCodec?.release() }
    audioCodec = null

    synchronized(muxerLock) {
      if (muxerStarted) {
        runCatching { mediaMuxer?.stop() }
      }
      runCatching { mediaMuxer?.release() }
      mediaMuxer = null
      muxerStarted = false
    }

    runCatching { muxerOutputPfd?.close() }
    muxerOutputPfd = null

    val uri = muxerMediaUri
    muxerMediaUri = null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null) {
      val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
      runCatching { context.contentResolver.update(uri, done, null, null) }
    }
  }

  /** Stats are throttled: per-frame emissions made the whole HUD re-render 30-100x per second. */
  private fun emitStats(force: Boolean = false) {
    val now = SystemClock.elapsedRealtime()
    if (!force) {
      val last = lastStatsEmitMs.get()
      if (now - last < STATS_MIN_INTERVAL_MS) return
      if (!lastStatsEmitMs.compareAndSet(last, now)) return
    } else {
      lastStatsEmitMs.set(now)
    }
    val elapsed = if (isRecording.get()) System.currentTimeMillis() - recordingStartWallMs else 0L
    onStatsUpdated(
      EncoderStats(
        capturedFrames = capturedFrames.get(),
        encodedFrames = encodedFrames.get(),
        droppedFrames = droppedFrames.get(),
        elapsedMs = elapsed,
        activeProfileLabel = activeProfileLabel,
        savedOutputLabel = currentOutputLabel,
      )
    )
  }
}
