package com.ian.RVece

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnticipateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pil hitam ala Dynamic Island di tepi atas layar. Dipakai untuk dua hal:
 *  - status proses yang sedang berjalan (ada spinner), tampil selama proses berlangsung
 *  - toast singkat, hilang sendiri dalam beberapa detik
 * Ukuran berubah dengan pegas yang memantul. Geser ke atas atau ke samping, atau ketuk toast,
 * untuk menutupnya kapan saja.
 */
class IslandView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : FrameLayout(ctx, attrs) {

    private val dp = resources.displayMetrics.density
    private val ui = Handler(Looper.getMainLooper())

    private val spinner = CircularProgressIndicator(ctx).apply {
        isIndeterminate = true
        indicatorSize = (18 * dp).toInt()
        trackThickness = (2.5f * dp).toInt()
        setIndicatorColor(Color.WHITE)
        trackColor = Color.TRANSPARENT
        visibility = View.GONE
    }
    private val label = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(spinner, LinearLayout.LayoutParams((18 * dp).toInt(), (18 * dp).toInt()).apply {
            marginEnd = (10 * dp).toInt()
        })
        addView(label, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    // Keadaan yang sedang diinginkan.
    private var toastText: String? = null
    private var busy = false
    private var suppressBusy = false
    private var busyLabel = ctx.getString(R.string.island_working)

    // Keadaan tampilan.
    private var shown = false
    private var shownText: String? = null
    private var shownSpin = false
    private var curW = 0f
    private var curH = 0f
    private var topInset = 0

    private val expire = Runnable { toastText = null; update() }

    private val widthProp = object : FloatPropertyCompat<IslandView>("islandW") {
        override fun getValue(o: IslandView) = o.curW
        override fun setValue(o: IslandView, v: Float) { o.curW = v; o.applySize() }
    }
    private val heightProp = object : FloatPropertyCompat<IslandView>("islandH") {
        override fun getValue(o: IslandView) = o.curH
        override fun setValue(o: IslandView, v: Float) { o.curH = v; o.applySize() }
    }
    private var springW: SpringAnimation? = null
    private var springH: SpringAnimation? = null
    private var springScaleX: SpringAnimation? = null
    private var springScaleY: SpringAnimation? = null
    private var springY: SpringAnimation? = null

    private val swipe = SwipeDismiss(
        this, up = true, side = true,
        onTap = { if (toastText != null) dismiss() },
        onDragStart = { cancelSprings(); snap() },
        onDismiss = { dismissNow() }
    )

    init {
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#141218"))
            cornerRadius = 100 * dp
        }
        clipToOutline = true
        elevation = 12 * dp
        visibility = View.GONE
        addView(row, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            topInset = bars.top
            applyTopMargin()
            insets
        }
    }

    // ------------------------------------------------------------------ API

    /** Toast singkat. Menggantikan toast sebelumnya. */
    fun toast(text: String) {
        toastText = text
        ui.removeCallbacks(expire)
        ui.postDelayed(expire, (1400L + text.length * 35L).coerceIn(1800L, 3200L))
        update()
    }

    /** Menyalakan atau mematikan status proses (spinner). */
    fun setBusy(on: Boolean) {
        if (busy == on) return
        busy = on
        if (on) suppressBusy = false else busyLabel = context.getString(R.string.island_working)
        update()
    }

    /** Teks yang ditampilkan selama proses berjalan. */
    fun setProgressLabel(text: String) {
        busyLabel = text
        if (toastText == null) update()
    }

    /** Menutup apa pun yang sedang tampil, dengan animasi keluar. */
    fun dismiss() {
        toastText = null
        ui.removeCallbacks(expire)
        suppressBusy = busy
        update()
    }

    // ------------------------------------------------------------- internals

    private fun update() {
        val text = toastText ?: if (busy && !suppressBusy) busyLabel else null
        if (text == null) hide() else present(text, busy)
    }

    private fun applyTopMargin() {
        val lp = layoutParams as? MarginLayoutParams ?: return
        val want = topInset + (8 * dp).toInt()
        if (lp.topMargin != want) { lp.topMargin = want; layoutParams = lp }
    }

    private fun applySize() {
        val lp = layoutParams ?: return
        lp.width = curW.roundToInt()
        lp.height = curH.roundToInt()
        layoutParams = lp
    }

    private fun measureTarget(): Pair<Float, Float> {
        val parentW = (parent as? View)?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val padH = (20 * dp).toInt()
        val padV = (11 * dp).toInt()
        val maxContent = parentW - (2 * 20 * dp).toInt() - 2 * padH
        row.measure(
            MeasureSpec.makeMeasureSpec(maxContent, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        val w = max(row.measuredWidth + 2 * padH, (96 * dp).toInt())
        val h = max(row.measuredHeight + 2 * padV, (44 * dp).toInt())
        return w.toFloat() to h.toFloat()
    }

    /** Langsung ke ukuran akhir, dipakai saat pengguna mulai menggeser di tengah animasi. */
    private fun snap() {
        if (!shown) return
        val (tw, th) = measureTarget()
        curW = tw; curH = th
        applySize()
        scaleX = 1f; scaleY = 1f
        row.animate().cancel()
        row.alpha = 1f
    }

    private fun cancelSprings() {
        listOfNotNull(springW, springH, springScaleX, springScaleY, springY).forEach { it.cancel() }
        animate().cancel()
    }

    private fun bouncy(prop: DynamicAnimation.ViewProperty, to: Float): SpringAnimation =
        SpringAnimation(this, prop, to).apply {
            getSpring().setDampingRatio(0.5f).setStiffness(SpringForce.STIFFNESS_LOW + 120f)
            start()
        }

    private fun present(text: String, spin: Boolean) {
        label.text = text
        spinner.visibility = if (spin) View.VISIBLE else View.GONE
        applyTopMargin()
        val (tw, th) = measureTarget()
        val changed = text != shownText || spin != shownSpin
        shownText = text
        shownSpin = spin

        if (!shown) {
            // Muncul: pil kecil membesar dengan pantulan.
            shown = true
            cancelSprings()
            visibility = View.VISIBLE
            curW = tw * 0.5f
            curH = th * 0.7f
            applySize()
            scaleX = 0.8f; scaleY = 0.8f
            alpha = 0f
            translationX = 0f
            translationY = -16 * dp
            row.alpha = 0f
            springW = SpringAnimation(this, widthProp, tw).also { it.configure() }
            springH = SpringAnimation(this, heightProp, th).also { it.configure() }
            springScaleX = bouncy(DynamicAnimation.SCALE_X, 1f)
            springScaleY = bouncy(DynamicAnimation.SCALE_Y, 1f)
            springY = bouncy(DynamicAnimation.TRANSLATION_Y, 0f)
            animate().alpha(1f).setStartDelay(0).setDuration(140)
                .setInterpolator(DecelerateInterpolator()).start()
            row.animate().alpha(1f).setStartDelay(80).setDuration(180).start()
        } else {
            // Berubah isi: ukuran mengalir ke ukuran baru, isi muncul pelan.
            if (changed) {
                row.animate().cancel()
                row.alpha = 0f
                row.animate().alpha(1f).setStartDelay(50).setDuration(170).start()
            }
            springW?.cancel(); springH?.cancel()
            springW = SpringAnimation(this, widthProp, tw).also { it.configure() }
            springH = SpringAnimation(this, heightProp, th).also { it.configure() }
            if (changed) {
                // Sentakan kecil agar perubahan terasa hidup.
                scaleX = 1.045f; scaleY = 1.045f
                springScaleX?.cancel(); springScaleY?.cancel()
                springScaleX = bouncy(DynamicAnimation.SCALE_X, 1f)
                springScaleY = bouncy(DynamicAnimation.SCALE_Y, 1f)
            }
        }
    }

    private fun SpringAnimation.configure() {
        getSpring().setDampingRatio(0.55f).setStiffness(SpringForce.STIFFNESS_LOW + 150f)
        setMinimumVisibleChange(1f)
        start()
    }

    private fun hide() {
        if (!shown) return
        shown = false
        shownText = null
        cancelSprings()
        animate()
            .scaleX(0.55f).scaleY(0.55f).alpha(0f).translationY(-10 * dp)
            .setStartDelay(0)
            .setDuration(260)
            .setInterpolator(AnticipateInterpolator(1.6f))
            .withEndAction { if (!shown) resetHidden() }
            .start()
    }

    /** Dipanggil setelah pengguna menggeser pil keluar layar. */
    private fun dismissNow() {
        toastText = null
        ui.removeCallbacks(expire)
        suppressBusy = busy
        shown = false
        shownText = null
        cancelSprings()
        resetHidden()
    }

    private fun resetHidden() {
        visibility = View.GONE
        scaleX = 1f; scaleY = 1f; alpha = 1f
        translationX = 0f; translationY = 0f
    }

    // ----------------------------------------------------------------- touch

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean = swipe.onIntercept(e)

    override fun onTouchEvent(e: MotionEvent): Boolean = swipe.onTouch(e)

    override fun onDetachedFromWindow() {
        ui.removeCallbacksAndMessages(null)
        cancelSprings()
        super.onDetachedFromWindow()
    }
}
