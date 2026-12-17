package com.ian.RVece

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Gelombang mengalir untuk layar rekam: beberapa garis sinus bertumpuk yang bergerak pelan
 * dan membesar mengikuti level suara. Garis menyatu di kedua ujung.
 * API sama dengan WaveformView: [pushLevel] saat merekam, [clear] saat berhenti.
 */
class FlowWaveView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    private class Layer(
        val freq: Float, val speed: Float, val phase: Float,
        val scale: Float, val alpha: Int, val color: Int, val stroke: Float
    )

    private fun c(id: Int) = ContextCompat.getColor(context, id)

    private val layers = listOf(
        Layer(1.6f, 1.2f, 0.0f, 1.00f, 255, c(R.color.primary), 2.6f),
        Layer(1.2f, -0.9f, 1.3f, 0.80f, 140, c(R.color.secondary), 1.6f),
        Layer(2.1f, 1.6f, 2.1f, 0.62f, 120, c(R.color.tertiary), 1.3f),
        Layer(0.9f, 0.7f, 3.4f, 0.90f, 100, c(R.color.primary_soft), 1.8f),
        Layer(2.8f, -2.0f, 4.6f, 0.42f, 90, c(R.color.secondary), 1.1f)
    )

    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private var target = 0f
    private var amp = IDLE

    private val animationsOn = Settings.Global.getFloat(
        ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) != 0f

    fun pushLevel(v: Float) {
        target = v.coerceIn(0f, 1f)
        if (!animationsOn) invalidate()
    }

    fun clear() {
        target = 0f
        if (!animationsOn) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f) return
        val cy = h / 2f
        amp += (max(target, IDLE) - amp) * 0.12f
        val time = if (animationsOn) SystemClock.uptimeMillis() / 1000f * 1.6f else 0f
        val step = 4f * dp
        val twoPi = (2.0 * PI).toFloat()
        for (l in layers) {
            path.rewind()
            var x = 0f
            var first = true
            while (x <= w + step / 2f) {
                val u = (x / w).coerceIn(0f, 1f)
                val s = sin(PI.toFloat() * u)
                val env = s * (0.5f + 0.5f * s)
                val y = cy + sin(twoPi * l.freq * u + l.phase + l.speed * time) * amp * h * 0.45f * l.scale * env
                if (first) { path.moveTo(x, y); first = false } else path.lineTo(x, y)
                x += step
            }
            paint.color = l.color
            paint.alpha = l.alpha
            paint.strokeWidth = l.stroke * dp
            canvas.drawPath(path, paint)
        }
        if (animationsOn) postInvalidateOnAnimation()
    }

    private companion object {
        const val IDLE = 0.06f
    }
}
