package com.example.rvcvoice

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Rounded-bar waveform. Three uses:
 *  - live: call pushLevel() while recording, bars scroll to the left
 *  - static: setPeaks() + progress (0..1) for a finished clip
 *  - idle: idleAnimation = true draws a gentle moving wave (home hero)
 */
class WaveformView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    private val n = 48
    private val minLevel = 0.06f
    private var levels = FloatArray(n) { minLevel }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var shader: Shader? = null

    private val pink = ContextCompat.getColor(ctx, R.color.primary)
    private val pinkSoft = ContextCompat.getColor(ctx, R.color.primary_soft)
    private val lavender = ContextCompat.getColor(ctx, R.color.secondary)

    private val animationsOn = Settings.Global.getFloat(
        ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) != 0f

    /** < 0 means "no playback progress" (gradient bars); 0..1 colours the played part. */
    var progress = -1f
        set(v) { field = v; invalidate() }

    var idleAnimation = false
        set(v) { field = v; invalidate() }

    fun pushLevel(v: Float) {
        System.arraycopy(levels, 1, levels, 0, n - 1)
        levels[n - 1] = max(minLevel, v.coerceIn(0f, 1f))
        progress = -1f
    }

    fun clear() {
        levels.fill(minLevel)
        progress = -1f
    }

    fun setPeaks(peaks: FloatArray) {
        if (peaks.isEmpty()) return clear()
        levels = FloatArray(n) { i ->
            max(minLevel, peaks[(i * peaks.size / n).coerceAtMost(peaks.size - 1)])
        }
        progress = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        shader = LinearGradient(0f, 0f, w.toFloat(), 0f, pink, lavender, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val step = w / n
        val bw = step * 0.56f
        val cy = h / 2f
        val animate = idleAnimation && animationsOn
        val t = if (idleAnimation && animationsOn) {
            (SystemClock.uptimeMillis() % 4000L) / 4000f * (2f * PI.toFloat())
        } else 0f

        for (i in 0 until n) {
            val level = if (idleAnimation) {
                val a = 0.5f + 0.5f * sin(t + i * 0.45f)
                val b = 0.5f + 0.5f * sin(t * 2f - i * 0.22f)
                0.14f + 0.7f * a * b
            } else levels[i]

            if (progress >= 0f) {
                paint.shader = null
                paint.color = if ((i + 0.5f) / n <= progress) pink else pinkSoft
            } else {
                paint.shader = shader
            }
            val bh = max(bw, level * h)
            val x = i * step + (step - bw) / 2f
            rect.set(x, cy - bh / 2f, x + bw, cy + bh / 2f)
            canvas.drawRoundRect(rect, bw / 2f, bw / 2f, paint)
        }
        if (animate) postInvalidateOnAnimation()
    }
}
