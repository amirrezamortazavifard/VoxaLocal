package com.voxlocal.android.ui

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Glowing dual-sine cyan/blue waveform inside a luminous center ring,
 * modeled after VoxaLocal Desktop's QuickDictationOverlay visualizer.
 */
class GlowingWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var targetEnergy = 0.08f
    private var smoothEnergy = 0.08f
    private var phase = 0f
    private var isRecording = false

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val secondaryWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(110, 2, 132, 199)
    }
    private val primaryGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(110, 34, 211, 238)
        maskFilter = BlurMaskFilter(10f, BlurMaskFilter.Blur.NORMAL)
    }
    private val primaryWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
    }

    private val path1 = Path()
    private val path2 = Path()

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    fun setRecording(recording: Boolean) {
        isRecording = recording
        if (!recording) targetEnergy = 0.06f
        invalidate()
    }

    fun setEnergy(energy01: Float) {
        targetEnergy = energy01.coerceIn(0.06f, 1.0f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            primaryWavePaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.argb(40, 2, 132, 199),
                    Color.argb(220, 6, 182, 212),
                    Color.argb(255, 103, 232, 249),
                    Color.argb(220, 6, 182, 212),
                    Color.argb(40, 2, 132, 199)
                ),
                floatArrayOf(0f, 0.28f, 0.5f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        smoothEnergy += (targetEnergy - smoothEnergy) * 0.24f
        val activeEnergy = if (isRecording) smoothEnergy.coerceAtLeast(0.14f) else 0.05f
        phase += if (isRecording) 0.22f else 0.05f

        val cx = w / 2f
        val cy = h / 2f
        val orbRadius = (h * 0.42f).coerceAtMost(w * 0.16f)

        // Radial ambient glow
        glowPaint.shader = RadialGradient(
            cx, cy, orbRadius * 1.65f,
            if (isRecording) Color.argb(80, 6, 182, 212) else Color.argb(40, 52, 211, 153),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, orbRadius * 1.65f, glowPaint)

        // Outer crisp ring
        val idleRing = androidx.core.content.ContextCompat.getColor(context, com.voxlocal.android.R.color.voxa_border)
        ringPaint.color = if (isRecording) Color.argb(165, 6, 182, 212) else idleRing
        canvas.drawCircle(cx, cy, orbRadius * (1f + if (isRecording) activeEnergy * 0.08f else 0f), ringPaint)

        // Dual Gaussian-enveloped sine waves
        path1.reset()
        path2.reset()
        val steps = 84
        val amp1 = (h * 0.38f) * activeEnergy
        val amp2 = (h * 0.24f) * activeEnergy

        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = t * w
            val dist = (t - 0.5f) * 2f
            val env = exp((-dist * dist * 4.2f).toDouble()).toFloat()

            val c1 = (sin(t * PI * 14.0 - phase) * 0.65 + sin(t * PI * 24.0 + phase * 1.4) * 0.35).toFloat()
            val c2 = (sin(t * PI * 10.0 + phase * 0.8) * 0.6 + cos(t * PI * 18.0 - phase * 1.1) * 0.4).toFloat()

            val y1 = cy + c1 * amp1 * env
            val y2 = cy + c2 * amp2 * env

            if (i == 0) {
                path1.moveTo(x, y1)
                path2.moveTo(x, y2)
            } else {
                path1.lineTo(x, y1)
                path2.lineTo(x, y2)
            }
        }

        canvas.drawPath(path2, secondaryWavePaint)
        if (isRecording) canvas.drawPath(path1, primaryGlowPaint)
        canvas.drawPath(path1, primaryWavePaint)

        if (isRecording || kotlin.math.abs(smoothEnergy - 0.05f) > 0.01f) {
            postInvalidateOnAnimation()
        }
    }
}
