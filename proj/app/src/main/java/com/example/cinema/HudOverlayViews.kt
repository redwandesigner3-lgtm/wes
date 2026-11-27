package com.example.cinema

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Open Camera-inspired Rule-of-Thirds and cinema crosshair overlay.
 */
class RuleOfThirdsOverlayView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

  private val gridPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(120, 255, 255, 255)
      strokeWidth = resources.displayMetrics.density * 1f
      style = Paint.Style.STROKE
    }

  private val shadowPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(90, 0, 0, 0)
      strokeWidth = resources.displayMetrics.density * 2.5f
      style = Paint.Style.STROKE
    }

  private val centerPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(180, 255, 107, 43)
      strokeWidth = resources.displayMetrics.density * 1.5f
      style = Paint.Style.STROKE
    }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 0f || h <= 0f) return

    val x1 = w / 3f
    val x2 = (2f * w) / 3f
    val y1 = h / 3f
    val y2 = (2f * h) / 3f

    // Subtle dark backing for readability over bright highlights
    canvas.drawLine(x1, 0f, x1, h, shadowPaint)
    canvas.drawLine(x2, 0f, x2, h, shadowPaint)
    canvas.drawLine(0f, y1, w, y1, shadowPaint)
    canvas.drawLine(0f, y2, w, y2, shadowPaint)

    canvas.drawLine(x1, 0f, x1, h, gridPaint)
    canvas.drawLine(x2, 0f, x2, h, gridPaint)
    canvas.drawLine(0f, y1, w, y1, gridPaint)
    canvas.drawLine(0f, y2, w, y2, gridPaint)

    // Center cinema reticle
    val cx = w * 0.5f
    val cy = h * 0.5f
    val arm = resources.displayMetrics.density * 10f
    canvas.drawLine(cx - arm, cy, cx + arm, cy, centerPaint)
    canvas.drawLine(cx, cy - arm, cx, cy + arm, centerPaint)
  }
}

/**
 * Real-time 256-bin S-Log3 / Luminance Histogram scope fed by the OpenGL ES 3.1 compute shader SSBO.
 */
class WaveformHistogramView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

  private var bins = IntArray(256)
  private val path = Path()

  private val bgPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(175, 13, 15, 18)
      style = Paint.Style.FILL
    }

  private val borderPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(90, 255, 255, 255)
      strokeWidth = resources.displayMetrics.density * 1f
      style = Paint.Style.STROKE
    }

  private val ireLinePaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(60, 255, 255, 255)
      strokeWidth = resources.displayMetrics.density * 0.8f
      style = Paint.Style.STROKE
    }

  private val fillPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(180, 38, 208, 206)
      style = Paint.Style.FILL
    }

  private val strokePaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(240, 244, 246, 250)
      strokeWidth = resources.displayMetrics.density * 1.2f
      style = Paint.Style.STROKE
    }

  private val clipPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(230, 229, 37, 33)
      style = Paint.Style.FILL
    }

  fun updateHistogram(newBins: IntArray) {
    if (newBins.size == 256) {
      System.arraycopy(newBins, 0, bins, 0, 256)
      postInvalidateOnAnimation()
    }
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 0f || h <= 0f) return

    val radius = resources.displayMetrics.density * 6f
    canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)
    canvas.drawRoundRect(0f, 0f, w, h, radius, radius, borderPaint)

    // Middle-gray 41% IRE marker (S-Log3 18% gray sits at ~0.41)
    val midGrayX = w * 0.41f
    canvas.drawLine(midGrayX, 0f, midGrayX, h, ireLinePaint)
    // Highlight 94% IRE marker
    val clipX = w * 0.94f
    canvas.drawLine(clipX, 0f, clipX, h, ireLinePaint)

    var maxCount = 1
    for (i in 2 until 254) {
      if (bins[i] > maxCount) maxCount = bins[i]
    }
    val effectiveMax = max(maxCount, 1).toFloat()

    path.reset()
    path.moveTo(0f, h)
    val stepX = w / 255f
    val padTop = resources.displayMetrics.density * 4f
    val drawH = h - padTop

    for (i in 0 until 256) {
      val norm = (bins[i] / effectiveMax).coerceIn(0f, 1f)
      val x = i * stepX
      val y = h - norm * drawH
      path.lineTo(x, y)
    }
    path.lineTo(w, h)
    path.close()

    canvas.drawPath(path, fillPaint)
    canvas.drawPath(path, strokePaint)

    // Highlight clipping indicator on right edge if top bins are saturated
    val highBins = bins[253] + bins[254] + bins[255]
    if (highBins > effectiveMax * 0.15f) {
      val dotR = resources.displayMetrics.density * 3f
      canvas.drawCircle(w - dotR * 2f, dotR * 2f, dotR, clipPaint)
    }
  }
}

/**
 * Stereo L/R segmented dBFS audio level meter with peak hold.
 */
class AudioLevelMeterView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

  private var leftDb = -60f
  private var rightDb = -60f
  private var peakLeftDb = -60f
  private var peakRightDb = -60f
  private var lastPeakTimeMs = 0L

  private val trackPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(140, 26, 30, 38)
      style = Paint.Style.FILL
    }

  private val greenPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(46, 204, 113)
      style = Paint.Style.FILL
    }

  private val amberPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(255, 168, 0)
      style = Paint.Style.FILL
    }

  private val redPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(229, 37, 33)
      style = Paint.Style.FILL
    }

  private val peakPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.WHITE
      style = Paint.Style.FILL
    }

  fun setLevels(leftDb: Float, rightDb: Float) {
    this.leftDb = leftDb.coerceIn(-60f, 0f)
    this.rightDb = rightDb.coerceIn(-60f, 0f)
    val now = System.currentTimeMillis()
    if (this.leftDb >= peakLeftDb || now - lastPeakTimeMs > 1200L) {
      peakLeftDb = this.leftDb
      lastPeakTimeMs = now
    }
    if (this.rightDb >= peakRightDb || now - lastPeakTimeMs > 1200L) {
      peakRightDb = this.rightDb
      lastPeakTimeMs = now
    }
    postInvalidateOnAnimation()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 0f || h <= 0f) return

    val gap = resources.displayMetrics.density * 3f
    val barH = (h - gap) * 0.5f

    drawChannel(canvas, 0f, barH, w, leftDb, peakLeftDb)
    drawChannel(canvas, barH + gap, barH, w, rightDb, peakRightDb)
  }

  private fun drawChannel(
    canvas: Canvas,
    top: Float,
    height: Float,
    width: Float,
    db: Float,
    peakDb: Float,
  ) {
    val segments = 18
    val segGap = resources.displayMetrics.density * 1.5f
    val segW = (width - segGap * (segments - 1)) / segments
    val normLevel = ((db + 60f) / 60f).coerceIn(0f, 1f)
    val activeCount = (normLevel * segments).toInt()
    val peakIdx = (((peakDb + 60f) / 60f).coerceIn(0f, 1f) * (segments - 1)).toInt()

    for (i in 0 until segments) {
      val left = i * (segW + segGap)
      val right = left + segW
      val ratio = i.toFloat() / segments
      val activePaint =
        when {
          ratio >= 0.85f -> redPaint
          ratio >= 0.68f -> amberPaint
          else -> greenPaint
        }
      canvas.drawRect(
        left,
        top,
        right,
        top + height,
        if (i < activeCount) activePaint else trackPaint,
      )
      if (i == peakIdx && peakDb > -58f) {
        canvas.drawRect(left, top, right, top + height, peakPaint)
      }
    }
  }
}
