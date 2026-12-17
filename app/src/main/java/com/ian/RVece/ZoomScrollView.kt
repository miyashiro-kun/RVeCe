package com.ian.RVece

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ScrollView

/**
 * Pembungkus grafik pitch: menggulir vertikal (nada) dan menangkap cubit dua jari.
 * Jarak jari horizontal memperlebar waktu, jarak jari vertikal memperbesar jarak antar nada.
 * Gulir horizontal ditangani HorizontalScrollView di dalamnya.
 */
class ZoomScrollView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : ScrollView(ctx, attrs) {

    private var pinching = false
    private val minSpan = 30f * resources.displayMetrics.density

    private val detector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            pinching = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val editor = findViewById<PitchEditorView>(R.id.pitchEditor) ?: return false
            // Sumbu yang jarak jarinya terlalu kecil dibiarkan, supaya tidak melonjak.
            val sx = if (d.previousSpanX > minSpan && d.currentSpanX > minSpan) d.currentSpanX / d.previousSpanX else 1f
            val sy = if (d.previousSpanY > minSpan && d.currentSpanY > minSpan) d.currentSpanY / d.previousSpanY else 1f
            editor.pinchZoom(sx, sy, d.focusX, d.focusY)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) { pinching = false }
    }).also { it.isQuickScaleEnabled = false }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        detector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (pinching || ev.pointerCount > 1) return true
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (pinching || ev.pointerCount > 1) return true
        return super.onTouchEvent(ev)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Tinggi dasar grafik mengikuti tinggi wadah ini.
        findViewById<PitchEditorView>(R.id.pitchEditor)?.requestLayout()
    }
}
