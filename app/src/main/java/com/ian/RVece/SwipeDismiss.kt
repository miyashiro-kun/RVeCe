package com.ian.RVece

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.card.MaterialCardView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/**
 * Membuat sebuah view bisa digeser untuk dibuang, dengan pegas yang memantul saat dilepas
 * sebelum melewati ambang. Panggil [onIntercept] dari onInterceptTouchEvent dan [onTouch]
 * dari onTouchEvent view tersebut.
 */
class SwipeDismiss(
    private val view: View,
    private val up: Boolean = false,
    private val down: Boolean = false,
    private val side: Boolean = true,
    private val onTap: (() -> Unit)? = null,
    private val onDragStart: (() -> Unit)? = null,
    private val onDismiss: () -> Unit
) {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var horizontal = true
    private var tracker: VelocityTracker? = null
    private var springX: SpringAnimation? = null
    private var springY: SpringAnimation? = null

    fun onIntercept(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(e)
            MotionEvent.ACTION_MOVE -> {
                track(e)
                if (!dragging && shouldStart(e)) startDrag()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!dragging) recycle()
        }
        return dragging
    }

    fun onTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(e)
            MotionEvent.ACTION_MOVE -> {
                track(e)
                if (!dragging && shouldStart(e)) startDrag()
                if (dragging) drag(e)
            }
            MotionEvent.ACTION_UP -> {
                track(e)
                if (dragging) finish()
                else if (abs(e.rawX - downX) < slop && abs(e.rawY - downY) < slop) onTap?.invoke()
                recycle()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) settle()
                recycle()
            }
        }
        return true
    }

    private fun begin(e: MotionEvent) {
        downX = e.rawX
        downY = e.rawY
        dragging = false
        recycle()
        tracker = VelocityTracker.obtain()
        track(e)
    }

    /** Kecepatan dihitung dari koordinat layar, sebab view ikut bergeser bersama jari. */
    private fun track(e: MotionEvent) {
        val t = tracker ?: return
        val copy = MotionEvent.obtain(e)
        copy.setLocation(e.rawX, e.rawY)
        t.addMovement(copy)
        copy.recycle()
    }

    private fun recycle() {
        tracker?.recycle()
        tracker = null
        dragging = false
    }

    private fun shouldStart(e: MotionEvent): Boolean {
        val dx = e.rawX - downX
        val dy = e.rawY - downY
        val h = abs(dx) > slop && abs(dx) > abs(dy) * 1.2f && side
        val u = dy < -slop && abs(dy) > abs(dx) * 1.2f && up
        val d = dy > slop && abs(dy) > abs(dx) * 1.2f && down
        if (!(h || u || d)) return false
        horizontal = h
        return true
    }

    private fun startDrag() {
        dragging = true
        springX?.cancel()
        springY?.cancel()
        view.animate().cancel()
        view.parent?.requestDisallowInterceptTouchEvent(true)
        onDragStart?.invoke()
    }

    private fun drag(e: MotionEvent) {
        val dx = e.rawX - downX
        val dy = e.rawY - downY
        if (horizontal) {
            view.translationX = dx
            view.translationY = 0f
        } else {
            val allowed = (dy < 0 && up) || (dy > 0 && down)
            view.translationX = 0f
            view.translationY = if (allowed) dy else dy * 0.15f   // arah terlarang terasa berat
        }
        val dist = if (horizontal) abs(view.translationX) / view.width.coerceAtLeast(1)
        else abs(view.translationY) / view.height.coerceAtLeast(1)
        view.alpha = 1f - min(0.75f, dist * 0.8f)
    }

    private fun finish() {
        val t = tracker
        t?.computeCurrentVelocity(1000)
        val vx = t?.xVelocity ?: 0f
        val vy = t?.yVelocity ?: 0f
        val tx = view.translationX
        val ty = view.translationY
        val go = if (horizontal) {
            abs(tx) > view.width * 0.33f || (abs(vx) > 900f && sign(vx) == sign(tx))
        } else {
            val allowed = (ty < 0 && up) || (ty > 0 && down)
            allowed && (abs(ty) > view.height * 0.5f || (abs(vy) > 700f && sign(vy) == sign(ty)))
        }
        if (go) fling(tx, ty) else settle()
    }

    private fun fling(tx: Float, ty: Float) {
        val parentW = (view.parent as? View)?.width ?: view.resources.displayMetrics.widthPixels
        val parentH = (view.parent as? View)?.height ?: view.resources.displayMetrics.heightPixels
        val toX = if (horizontal) sign(tx) * (parentW + view.width).toFloat() else 0f
        val toY = if (horizontal) 0f
        else if (ty < 0) -(view.bottom + view.height).toFloat() else (parentH - view.top + view.height).toFloat()
        view.animate()
            .translationX(toX).translationY(toY).alpha(0f)
            .setDuration(190)
            .setInterpolator(AccelerateInterpolator(1.2f))
            .withEndAction {
                onDismiss()
                view.translationX = 0f
                view.translationY = 0f
                view.alpha = 1f
            }
            .start()
    }

    /** Kembali ke tempat semula dengan pegas yang memantul. */
    private fun settle() {
        springX = spring(DynamicAnimation.TRANSLATION_X)
        springY = spring(DynamicAnimation.TRANSLATION_Y)
        view.animate().alpha(1f).setDuration(140).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun spring(prop: DynamicAnimation.ViewProperty) =
        SpringAnimation(view, prop, 0f).apply {
            getSpring().setDampingRatio(0.55f).setStiffness(SpringForce.STIFFNESS_MEDIUM)
            start()
        }
}

/** Kartu yang bisa dibuang dengan digeser ke samping atau ke bawah. */
class SwipeDismissCard @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewStyle
) : MaterialCardView(ctx, attrs, defStyleAttr) {

    /** Dipanggil setelah kartu selesai disembunyikan. */
    var onDismissed: (() -> Unit)? = null

    private val swipe = SwipeDismiss(this, down = true, side = true) {
        visibility = GONE
        onDismissed?.invoke()
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean =
        swipe.onIntercept(e) || super.onInterceptTouchEvent(e)

    override fun onTouchEvent(e: MotionEvent): Boolean = swipe.onTouch(e)
}
