package com.ian.RVece

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.HorizontalScrollView
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Piano-roll style editor for an f0 (pitch) curve. One value per frame, 100 frames/second,
 * value in Hz, 0 = unvoiced. Place inside a HorizontalScrollView.
 */
class PitchEditorView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    enum class Mode { SCROLL, DRAW, ERASE, SELECT }

    var mode = Mode.SCROLL

    /** Posisi putar dalam milidetik. Digeser lewat penggaris di atas grafik. */
    var playheadMs = 0
        private set
    val totalMs get() = f0.size * 10
    var isScrubbing = false
        private set

    /** Dipanggil saat pengguna menggeser playhead; argumennya posisi baru dalam milidetik. */
    var onSeek: ((Int) -> Unit)? = null

    private var f0 = FloatArray(0)
    private var orig = FloatArray(0)
    private val undoStack = ArrayDeque<FloatArray>()
    private var selStart = -1
    private var selEnd = -1
    private var lastFrame = -1
    private var lastMidi = 0f
    private var dragging = false
    private var dragX = 0f
    private var dragY = 0f

    private val dp = resources.displayMetrics.density
    private val ppf = 3f * dp          // pixels per frame
    private val minMidi = 36f          // C2
    private val maxMidi = 84f          // C6

    private val gridPaint = Paint().apply { color = Color.parseColor("#ECE8F5"); strokeWidth = dp }
    private val cPaint = Paint().apply { color = Color.parseColor("#D3CCE6"); strokeWidth = dp * 1.5f }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A86A0"); textSize = 10f * dp
    }
    private val origPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B9B4CC"); strokeWidth = 2f * dp; style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D13F7B"); strokeWidth = 3f * dp; style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val selPaint = Paint().apply { color = Color.parseColor("#336D5BD0") }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A86A0"); textSize = 14f * dp
    }
    private val rulerPaint = Paint().apply { color = Color.parseColor("#F4FFFFFF") }
    private val rulerLine = Paint().apply { color = Color.parseColor("#D3CCE6"); strokeWidth = dp }
    private val tickPaint = Paint().apply { color = Color.parseColor("#A9A3C0"); strokeWidth = dp }
    private val tickText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6B6880"); textSize = 10f * dp
    }
    private val headLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6D5BD0"); strokeWidth = 2f * dp
    }
    private val headFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#6D5BD0") }
    private val headRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val wavePaint = Paint().apply { color = Color.parseColor("#306D5BD0") }
    private val rulerH = 28f * dp
    private var wave = FloatArray(0)
    private var scrubX = 0f
    private val visible = Rect()

    // Hanya bagian yang terlihat yang digambar, jadi gambar ulang saat digulir.
    private val onScroll = ViewTreeObserver.OnScrollChangedListener { invalidate() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(onScroll)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnScrollChangedListener(onScroll)
        isScrubbing = false
        removeCallbacks(edgeScroll)
        dragging = false
        removeCallbacks(dragScroll)
        super.onDetachedFromWindow()
    }

    // ---------- public API ----------
    fun setCurve(curve: FloatArray) {
        f0 = curve.copyOf()
        orig = curve.copyOf()
        undoStack.clear()
        selStart = -1; selEnd = -1
        playheadMs = 0
        wave = FloatArray(0)
        requestLayout()
        invalidate()
    }

    fun getCurve(): FloatArray = f0.copyOf()

    val hasSelection get() = selStart >= 0

    /** Membatalkan seleksi; alat edit kembali berlaku untuk seluruh klip. */
    fun clearSelection() {
        selStart = -1; selEnd = -1
        invalidate()
    }

    /** Gelombang suara hasil, satu nilai (0..1) per frame, digambar samar di dasar grafik. */
    fun setWave(peaks: FloatArray) {
        wave = peaks
        invalidate()
    }

    /** Memindahkan playhead. [follow] menggulir grafik supaya playhead tetap terlihat. */
    fun setPlayhead(ms: Int, follow: Boolean = false) {
        playheadMs = ms.coerceIn(0, totalMs)
        if (follow) followPlayhead()
        invalidate()
    }

    /** Menggulir grafik ke playhead jika sedang di luar layar. */
    fun revealPlayhead() {
        val sv = parent as? HorizontalScrollView ?: return
        val x = playheadX().toInt()
        if (x < sv.scrollX || x > sv.scrollX + sv.width) {
            sv.scrollTo((x - sv.width * 0.25f).toInt().coerceAtLeast(0), 0)
        }
    }

    private fun playheadX() = playheadMs / 10f * ppf

    /** Hanya mengikuti saat playhead mencapai tepi kanan, jadi gulir manual tidak dilawan. */
    private fun followPlayhead() {
        val sv = parent as? HorizontalScrollView ?: return
        val x = playheadX()
        val left = sv.scrollX.toFloat()
        val w = sv.width.toFloat()
        if (x >= left && x > left + w * 0.85f) sv.scrollTo((x - w * 0.2f).toInt().coerceAtLeast(0), 0)
        else if (x < left && x > left - w) sv.scrollTo((x - w * 0.2f).toInt().coerceAtLeast(0), 0)
    }

    fun undo() {
        if (undoStack.isNotEmpty()) {
            f0 = undoStack.removeLast()
            invalidate()
        }
    }

    fun reset() {
        if (f0.isEmpty()) return
        pushUndo()
        f0 = orig.copyOf()
        selStart = -1; selEnd = -1
        invalidate()
    }

    fun applySmooth() = edit { src, out, from, to ->
        for (i in from..to) {
            if (src[i] <= 0f) continue
            var sum = 0f; var n = 0
            for (j in max(0, i - 4)..min(src.size - 1, i + 4)) {
                if (src[j] > 0f) { sum += hzToMidi(src[j]); n++ }
            }
            out[i] = midiToHz(sum / n)
        }
    }

    fun applySnap() = edit { src, out, from, to ->
        for (i in from..to) if (src[i] > 0f) out[i] = midiToHz(hzToMidi(src[i]).roundToInt().toFloat())
    }

    fun applyFlatten() = edit { src, out, from, to ->
        val voiced = (from..to).filter { src[it] > 0f }.map { hzToMidi(src[it]) }.sorted()
        if (voiced.isEmpty()) return@edit
        val median = voiced[voiced.size / 2]
        for (i in from..to) if (src[i] > 0f) {
            val m = hzToMidi(src[i])
            out[i] = midiToHz(m + (median - m) * 0.8f)
        }
    }

    fun applyShift(semitones: Int) = edit { src, out, from, to ->
        val k = 2f.pow(semitones / 12f)
        for (i in from..to) if (src[i] > 0f) out[i] = src[i] * k
    }

    // ---------- helpers ----------
    private fun edit(block: (FloatArray, FloatArray, Int, Int) -> Unit) {
        if (f0.isEmpty()) return
        pushUndo()
        val src = f0.copyOf()
        val from = if (selStart >= 0) min(selStart, selEnd) else 0
        val to = if (selStart >= 0) max(selStart, selEnd) else f0.size - 1
        block(src, f0, from, to)
        invalidate()
    }

    private fun pushUndo() {
        undoStack.addLast(f0.copyOf())
        if (undoStack.size > 30) undoStack.removeFirst()
    }

    private fun hzToMidi(hz: Float) = 69f + 12f * (ln(hz / 440f) / ln(2f))
    private fun midiToHz(m: Float) = 440f * 2f.pow((m - 69f) / 12f)
    private fun midiToY(m: Float) = (maxMidi - m) / (maxMidi - minMidi) * height
    private fun yToMidi(y: Float) =
        (maxMidi - y / height * (maxMidi - minMidi)).coerceIn(minMidi, maxMidi)

    private fun noteName(m: Int): String {
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        return names[m % 12] + (m / 12 - 1)
    }

    // ---------- layout & drawing ----------
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val minW = resources.displayMetrics.widthPixels
        val w = max((f0.size * ppf).toInt(), minW)
        val h = MeasureSpec.getSize(heightMeasureSpec).let { if (it > 0) it else (240 * dp).toInt() }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        getLocalVisibleRect(visible)
        val labelX = visible.left + 4f * dp
        for (m in minMidi.toInt()..maxMidi.toInt()) {
            val y = midiToY(m.toFloat())
            if (m % 12 == 0) {
                canvas.drawLine(visible.left.toFloat(), y, visible.right.toFloat(), y, cPaint)
                canvas.drawText(noteName(m), labelX, y - 3f * dp, textPaint)
            } else {
                canvas.drawLine(visible.left.toFloat(), y, visible.right.toFloat(), y, gridPaint)
            }
        }
        if (f0.isEmpty()) {
            canvas.drawText(context.getString(R.string.editor_empty), labelX + 40f * dp, height / 2f, emptyPaint)
            return
        }
        drawWave(canvas)
        if (selStart >= 0) {
            val a = min(selStart, selEnd) * ppf
            val b = (max(selStart, selEnd) + 1) * ppf
            canvas.drawRect(a, 0f, b, height.toFloat(), selPaint)
        }
        drawCurve(canvas, orig, origPaint)
        drawCurve(canvas, f0, curvePaint)
        drawRuler(canvas)
        drawPlayhead(canvas)
    }

    private fun drawWave(canvas: Canvas) {
        if (wave.isEmpty()) return
        val first = max(0, (visible.left / ppf).toInt() - 1)
        val last = min(wave.size - 1, (visible.right / ppf).toInt() + 1)
        val maxH = height * 0.3f
        for (i in first..last) {
            val h = max(dp, wave[i] * maxH)
            canvas.drawRect(i * ppf, height - h, i * ppf + ppf * 0.7f, height.toFloat(), wavePaint)
        }
    }

    /** Penggaris waktu di atas grafik: sentuh atau geser untuk memindahkan playhead. */
    private fun drawRuler(canvas: Canvas) {
        val l = visible.left.toFloat()
        val r = visible.right.toFloat()
        canvas.drawRect(l, 0f, r, rulerH, rulerPaint)
        canvas.drawLine(l, rulerH, r, rulerH, rulerLine)
        val perSec = 100f * ppf
        val firstHalf = max(0, (l / (perSec / 2f)).toInt() - 1)
        val lastHalf = ((r / (perSec / 2f)).toInt() + 1).coerceAtMost((totalMs / 500) + 1)
        for (k in firstHalf..lastHalf) {
            val x = k * perSec / 2f
            if (k % 2 == 0) {
                canvas.drawLine(x, rulerH * 0.45f, x, rulerH, tickPaint)
                val sec = k / 2
                canvas.drawText("%d:%02d".format(sec / 60, sec % 60), x + 3f * dp, rulerH * 0.62f, tickText)
            } else {
                canvas.drawLine(x, rulerH * 0.72f, x, rulerH, tickPaint)
            }
        }
    }

    private fun drawPlayhead(canvas: Canvas) {
        val x = playheadX()
        canvas.drawLine(x, rulerH, x, height.toFloat(), headLine)
        val cy = rulerH / 2f
        canvas.drawCircle(x, cy, 11f * dp, headRing)
        canvas.drawCircle(x, cy, 8.5f * dp, headFill)
    }

    private fun drawCurve(canvas: Canvas, arr: FloatArray, paint: Paint) {
        val path = Path()
        var prevVoiced = false
        val first = max(0, (visible.left / ppf).toInt() - 2)
        val last = min(arr.size - 1, (visible.right / ppf).toInt() + 2)
        for (i in first..last) {
            if (arr[i] > 0f) {
                val x = (i + 0.5f) * ppf
                val y = midiToY(hzToMidi(arr[i]).coerceIn(minMidi, maxMidi))
                if (prevVoiced) path.lineTo(x, y) else path.moveTo(x, y)
                prevVoiced = true
            } else prevVoiced = false
        }
        canvas.drawPath(path, paint)
    }

    // ---------- touch ----------
    private val edgeScroll = object : Runnable {
        override fun run() {
            if (!isScrubbing) return
            val sv = parent as? HorizontalScrollView
            if (sv != null) {
                getLocalVisibleRect(visible)
                val zone = 56f * dp
                val dx = when {
                    scrubX < visible.left + zone -> -(visible.left + zone - scrubX) / zone * 14f * dp
                    scrubX > visible.right - zone -> (scrubX - (visible.right - zone)) / zone * 14f * dp
                    else -> 0f
                }
                if (dx != 0f) {
                    val before = sv.scrollX
                    sv.scrollBy(dx.toInt(), 0)
                    scrubX += sv.scrollX - before
                    scrubTo(scrubX)
                }
            }
            postOnAnimation(this)
        }
    }

    /** Saat jari menyentuh tepi layar sambil menyeleksi/menggambar/menghapus, grafik ikut menggulir. */
    private val dragScroll = object : Runnable {
        override fun run() {
            if (!dragging) return
            val sv = parent as? HorizontalScrollView
            if (sv != null) {
                getLocalVisibleRect(visible)
                val zone = 56f * dp
                val dx = when {
                    dragX < visible.left + zone -> -(visible.left + zone - dragX) / zone * 14f * dp
                    dragX > visible.right - zone -> (dragX - (visible.right - zone)) / zone * 14f * dp
                    else -> 0f
                }
                if (dx != 0f) {
                    val before = sv.scrollX
                    sv.scrollBy(dx.toInt(), 0)
                    val moved = sv.scrollX - before
                    if (moved != 0) {
                        dragX += moved
                        handle(dragX, dragY)
                    }
                }
            }
            postOnAnimation(this)
        }
    }

    private fun scrubTo(x: Float) {
        playheadMs = ((x / ppf) * 10f).toInt().coerceIn(0, totalMs)
        invalidate()
        onSeek?.invoke(playheadMs)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && f0.isNotEmpty() && e.y <= rulerH) {
            isScrubbing = true
            parent?.requestDisallowInterceptTouchEvent(true)
            scrubX = e.x
            scrubTo(scrubX)
            postOnAnimation(edgeScroll)
            return true
        }
        if (isScrubbing) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> { scrubX = e.x; scrubTo(scrubX) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isScrubbing = false
                    removeCallbacks(edgeScroll)
                    invalidate()
                }
            }
            return true
        }
        if (mode == Mode.SCROLL || f0.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (mode == Mode.DRAW || mode == Mode.ERASE) pushUndo()
                lastFrame = -1
                dragging = true
                dragX = e.x; dragY = e.y
                postOnAnimation(dragScroll)
                handle(dragX, dragY)
            }
            MotionEvent.ACTION_MOVE -> {
                dragX = e.x; dragY = e.y
                handle(dragX, dragY)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                removeCallbacks(dragScroll)
                lastFrame = -1
                // Sentuhan singkat di mode Pilih (tanpa menggeser) membatalkan seleksi.
                if (mode == Mode.SELECT && selStart == selEnd) { selStart = -1; selEnd = -1 }
                invalidate()
            }
        }
        return true
    }

    private fun handle(x: Float, y: Float) {
        val frame = (x / ppf).toInt().coerceIn(0, f0.size - 1)
        val midi = yToMidi(y)
        when (mode) {
            Mode.DRAW -> {
                if (lastFrame < 0) {
                    f0[frame] = midiToHz(midi)
                } else {
                    val a = min(lastFrame, frame); val b = max(lastFrame, frame)
                    for (i in a..b) {
                        val t = if (b == a) 1f else abs(i - lastFrame).toFloat() / abs(frame - lastFrame).coerceAtLeast(1)
                        f0[i] = midiToHz(lastMidi + (midi - lastMidi) * t)
                    }
                }
                lastFrame = frame; lastMidi = midi
            }
            Mode.ERASE -> {
                val from = if (lastFrame < 0) frame else min(lastFrame, frame)
                val to = if (lastFrame < 0) frame else max(lastFrame, frame)
                for (i in max(0, from - 3)..min(f0.size - 1, to + 3)) f0[i] = 0f
                lastFrame = frame
            }
            Mode.SELECT -> {
                if (lastFrame < 0) selStart = frame
                selEnd = frame
                lastFrame = frame
            }
            Mode.SCROLL -> {}
        }
        invalidate()
    }
}
