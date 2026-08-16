package com.danemadsen.maise.tts

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.danemadsen.maise.R
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.sin

class WaveformSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val unplayedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val barRect = RectF()
    private var waveformBars = FloatArray(60) { index ->
        // Default aesthetic pseudo-speech waveform envelope
        val t = index.toFloat() / 60f
        val env = sin(t * Math.PI).toFloat()
        (0.2f + 0.8f * env * (0.4f + 0.6f * abs(sin(index * 1.3f).toFloat()))).coerceIn(0.15f, 1.0f)
    }

    var max: Int = 1000
        set(value) {
            field = maxOf(1, value)
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var onProgressChanged: ((progress: Int, fromUser: Boolean) -> Unit)? = null
    var onStartTrackingTouch: (() -> Unit)? = null
    var onStopTrackingTouch: ((progress: Int) -> Unit)? = null

    private var isTracking = false
    private val density = context.resources.displayMetrics.density

    init {
        updateColors()
    }

    fun updateColors() {
        val playedColor = ContextCompat.getColor(context, R.color.on_surface)
        val unplayedColor = ContextCompat.getColor(context, R.color.hint_text)

        playedPaint.color = playedColor
        unplayedPaint.color = unplayedColor
        unplayedPaint.alpha = 75
        thumbPaint.color = playedColor
        invalidate()
    }

    /**
     * Extracts sampled audio amplitudes from a local WAV file to draw the real waveform.
     */
    fun loadWaveformFromFile(audioFile: File) {
        if (!audioFile.exists() || audioFile.length() < 44) return
        try {
            RandomAccessFile(audioFile, "r").use { raf ->
                val fileLen = raf.length()
                val audioDataStart = 44L
                val audioBytes = maxOf(0L, fileLen - audioDataStart)
                val totalSamples = audioBytes / 2

                if (totalSamples <= 0) return

                val barCount = 60
                val samplesPerBar = maxOf(1L, totalSamples / barCount)
                val newBars = FloatArray(barCount)
                var maxRms = 0.001f

                val buffer = ByteArray(1024)
                for (b in 0 until barCount) {
                    val sampleStart = audioDataStart + b * samplesPerBar * 2
                    raf.seek(sampleStart)
                    val bytesToRead = minOf(buffer.size.toLong(), audioBytes - b * samplesPerBar * 2).toInt()
                    if (bytesToRead <= 0) break

                    val read = raf.read(buffer, 0, bytesToRead)
                    var sumSq = 0.0
                    var count = 0
                    var i = 0
                    while (i + 1 < read) {
                        val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                        val shortVal = sample.toShort()
                        sumSq += (shortVal * shortVal).toDouble()
                        count++
                        i += 2
                    }
                    val rms = if (count > 0) Math.sqrt(sumSq / count).toFloat() else 0f
                    newBars[b] = rms
                    if (rms > maxRms) maxRms = rms
                }

                // Normalize to [0.15, 1.0]
                for (b in 0 until barCount) {
                    val normalized = (newBars[b] / maxRms).coerceIn(0.15f, 1.0f)
                    newBars[b] = normalized
                }
                waveformBars = newBars
                postInvalidate()
            }
        } catch (e: Exception) {
            // Safe fallback to default envelope
        }
    }

    /**
     * Extracts sampled audio amplitudes from an in-memory PCM ShortArray.
     */
    fun loadWaveformFromPcm(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        val barCount = 60
        val samplesPerBar = maxOf(1, pcm.size / barCount)
        val newBars = FloatArray(barCount)
        var maxRms = 0.001f

        for (b in 0 until barCount) {
            val start = b * samplesPerBar
            val end = minOf(pcm.size, start + samplesPerBar)
            if (start >= end) break

            var sumSq = 0.0
            for (i in start until end) {
                val s = pcm[i].toDouble()
                sumSq += s * s
            }
            val count = end - start
            val rms = if (count > 0) Math.sqrt(sumSq / count).toFloat() else 0f
            newBars[b] = rms
            if (rms > maxRms) maxRms = rms
        }

        for (b in 0 until barCount) {
            val normalized = (newBars[b] / maxRms).coerceIn(0.15f, 1.0f)
            newBars[b] = normalized
        }
        waveformBars = newBars
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        val barCount = waveformBars.size
        val barWidth = 3f * density
        val barGap = 2.5f * density
        val totalBarsWidth = barCount * barWidth + (barCount - 1) * barGap
        val startX = (w - totalBarsWidth) / 2f
        val centerY = h / 2f
        val maxBarHeight = h - (8f * density)
        val minBarHeight = 4f * density
        val cornerRadius = 1.5f * density

        val progressRatio = progress.toFloat() / max.toFloat()
        val playheadX = startX + progressRatio * totalBarsWidth

        for (i in 0 until barCount) {
            val barX = startX + i * (barWidth + barGap)
            val barNormalizedH = waveformBars[i]
            val barH = maxOf(minBarHeight, barNormalizedH * maxBarHeight)
            val barTop = centerY - barH / 2f
            val barBottom = centerY + barH / 2f

            barRect.set(barX, barTop, barX + barWidth, barBottom)

            // Determine if bar is on played or unplayed side of playhead
            if (barX + barWidth <= playheadX) {
                canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, playedPaint)
            } else if (barX < playheadX) {
                // Partial split bar: draw unplayed base, then clip-draw played part
                canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, unplayedPaint)
                canvas.save()
                canvas.clipRect(barX, barTop, playheadX, barBottom)
                canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, playedPaint)
                canvas.restore()
            } else {
                canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, unplayedPaint)
            }
        }

        // Draw animated scrubber thumb indicator
        val thumbRadius = if (isTracking) 5f * density else 3.5f * density
        val clampedPlayhead = playheadX.coerceIn(startX, startX + totalBarsWidth)
        canvas.drawCircle(clampedPlayhead, centerY, thumbRadius, thumbPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        if (w <= 0) return super.onTouchEvent(event)

        val barCount = waveformBars.size
        val barWidth = 3f * density
        val barGap = 2.5f * density
        val totalBarsWidth = barCount * barWidth + (barCount - 1) * barGap
        val startX = (w - totalBarsWidth) / 2f

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                isTracking = true
                parent?.requestDisallowInterceptTouchEvent(true)
                onStartTrackingTouch?.invoke()
                updateProgressFromTouch(event.x, startX, totalBarsWidth)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isTracking) {
                    updateProgressFromTouch(event.x, startX, totalBarsWidth)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isTracking) {
                    isTracking = false
                    updateProgressFromTouch(event.x, startX, totalBarsWidth)
                    onStopTrackingTouch?.invoke(progress)
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateProgressFromTouch(touchX: Float, startX: Float, totalWidth: Float) {
        val ratio = ((touchX - startX) / totalWidth).coerceIn(0f, 1f)
        val newProgress = (ratio * max).toInt()
        progress = newProgress
        onProgressChanged?.invoke(newProgress, true)
    }
}
