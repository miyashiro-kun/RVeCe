package com.ian.RVece

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.min

/**
 * Riwayat sebagai tumpukan kartu ala notifikasi iOS: kartu terbaru di depan, dua kartu di belakangnya
 * mengintip di bawah. Ketuk tumpukan untuk membukanya jadi daftar, ketuk "Ciutkan" untuk menutup lagi.
 * Dengan satu item saja, kartunya tampil biasa.
 */
class HistoryStackView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : FrameLayout(ctx, attrs) {

    class Item(
        val title: String,
        val subtitle: String,
        val onPlay: () -> Unit,
        val onDelete: () -> Unit
    )

    private val dp = resources.displayMetrics.density
    private val cardH = (72 * dp).toInt()
    private val footerH = (36 * dp).toInt()
    private val peek = 10 * dp
    private val gap = 10 * dp
    private val footerGap = 6 * dp
    private val shadowRoom = (8 * dp).toInt()
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    /** Indeks = urutan item; 0 = terbaru, paling depan. */
    private val cards = ArrayList<View>()
    private val footer = TextView(ctx).apply {
        textSize = 13f
        setTextColor(ContextCompat.getColor(ctx, R.color.secondary))
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        gravity = android.view.Gravity.CENTER
        isClickable = true
        setOnClickListener { toggle() }
    }

    private var expandedTarget = false
    private var progress = 0f           // 0 = tertutup, 1 = terbuka
    private var animator: ValueAnimator? = null
    private var downX = 0f
    private var downY = 0f

    init {
        clipChildren = false
        clipToPadding = false
    }

    val isExpanded get() = expandedTarget

    fun submit(items: List<Item>) {
        animator?.cancel()
        removeAllViews()
        cards.clear()
        val inflater = LayoutInflater.from(context)
        for (item in items) {
            val v = inflater.inflate(R.layout.item_history, this, false)
            v.findViewById<TextView>(R.id.histTitle).text = item.title
            v.findViewById<TextView>(R.id.histSub).text = item.subtitle
            v.setOnClickListener { item.onPlay() }
            v.findViewById<View>(R.id.histPlay).setOnClickListener { item.onPlay() }
            v.findViewById<View>(R.id.histDelete).setOnClickListener { item.onDelete() }
            cards.add(v)
        }
        // Kartu terdepan harus digambar paling akhir, jadi ditambahkan dari belakang.
        for (i in cards.indices.reversed()) addView(cards[i])
        addView(footer)
        if (cards.size <= 1) { expandedTarget = false; progress = 0f }
        updateTexts()
        applyProgress()
        requestLayout()
    }

    fun toggle() = setExpanded(!expandedTarget)

    fun setExpanded(expand: Boolean) {
        if (cards.size <= 1 || expand == expandedTarget) return
        expandedTarget = expand
        updateTexts()
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, if (expand) 1f else 0f).apply {
            duration = 340
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                progress = it.animatedValue as Float
                applyProgress()
                requestLayout()
            }
            if (expand) addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    // Gulirkan halaman supaya seluruh daftar terlihat.
                    requestRectangleOnScreen(Rect(0, 0, width, height), false)
                }
            })
            start()
        }
    }

    private fun updateTexts() {
        footer.text = if (expandedTarget) context.getString(R.string.history_collapse)
        else context.getString(R.string.history_show_all, cards.size)
        contentDescription = if (cards.size > 1 && !expandedTarget)
            context.getString(R.string.history_stack_cd, cards.size) else null
    }

    private fun eff() = if (cards.size <= 1) 1f else progress
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun peekCount() = min(2, (cards.size - 1).coerceAtLeast(0))

    private fun collapsedHeight(): Int {
        var h = cardH + peekCount() * peek
        if (cards.size > 1) h += footerGap + footerH
        return h.toInt() + shadowRoom
    }

    private fun expandedHeight(): Int {
        val n = cards.size
        var h = n * cardH + (n - 1) * gap
        if (n > 1) h += footerGap + footerH
        return h.toInt() + shadowRoom
    }

    private fun applyProgress() {
        val n = cards.size
        if (n == 0) return
        val p = eff()
        for (i in 0 until n) {
            val k = min(i, 2)
            val alphaClosed = when (i) { 0 -> 1f; 1 -> 0.92f; 2 -> 0.8f; else -> 0f }
            val v = cards[i]
            v.translationY = lerp(peek * k, i * (cardH + gap), p)
            v.scaleX = lerp(1f - 0.06f * k, 1f, p)
            v.alpha = lerp(alphaClosed, 1f, p)
        }
        footer.visibility = if (n > 1) VISIBLE else GONE
        footer.translationY = lerp(
            cardH + peekCount() * peek + footerGap,
            n * cardH + (n - 1) * gap + footerGap,
            p
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val cw = MeasureSpec.makeMeasureSpec((w - paddingLeft - paddingRight).coerceAtLeast(0), MeasureSpec.EXACTLY)
        for (c in cards) c.measure(cw, MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY))
        footer.measure(cw, MeasureSpec.makeMeasureSpec(footerH, MeasureSpec.EXACTLY))
        val h = if (cards.isEmpty()) 0 else lerp(collapsedHeight().toFloat(), expandedHeight().toFloat(), eff()).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.layout(paddingLeft, 0, paddingLeft + c.measuredWidth, c.measuredHeight)
            c.pivotX = c.measuredWidth / 2f
            c.pivotY = 0f
        }
    }

    private fun collapsedStack() = cards.size > 1 && !expandedTarget

    /** Saat tertutup, seluruh tumpukan menangkap sentuhan: ketuk di mana pun untuk membuka. */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = collapsedStack()

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!collapsedStack()) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y }
            MotionEvent.ACTION_UP -> if (abs(ev.x - downX) < slop && abs(ev.y - downY) < slop) {
                performClick()
                toggle()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
