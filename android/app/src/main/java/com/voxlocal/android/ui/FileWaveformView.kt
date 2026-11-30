package com.voxlocal.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.voxlocal.android.R

/**
 * Telegram-style variable-height vertical waveform bars for File Transcription.
 */
class FileWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var peaks: FloatArray = FloatArray(48) { 0.22f }
    private var progress: Float = 0f

    private val donePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.voxa_cyan)
    }
    private val pendingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.voxa_border)
    }
    private val rect = RectF()

    fun setPeaks(newPeaks: FloatArray) {
        peaks = if (newPeaks.isEmpty()) FloatArray(48) { 0.22f } else newPeaks
        invalidate()
    }

    fun setProgress(p: Float) {
        progress = p.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || peaks.isEmpty()) return

        val count = peaks.size
        val slotW = w / count
        val barW = (slotW * 0.58f).coerceAtLeast(3f)
        val radius = barW / 2f
        val cy = h / 2f

        for (i in 0 until count) {
            val norm = peaks[i].coerceIn(0.12f, 1f)
            val barH = (h * 0.85f * norm).coerceAtLeast(8f)
            val left = i * slotW + (slotW - barW) / 2f
            val top = cy - barH / 2f
            rect.set(left, top, left + barW, top + barH)

            val barFrac = i.toFloat() / (count - 1).coerceAtLeast(1)
            val paint = if (progress > 0f && (barFrac <= progress || progress >= 0.999f)) {
                donePaint
            } else {
                pendingPaint
            }
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
