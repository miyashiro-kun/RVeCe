package com.ian.RVece

import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigation.NavigationBarView

/**
 * Satu halaman yang bisa berpindah antara satu kolom (portrait) dan dua kolom (landscape).
 * View yang sama hanya dipindahkan, jadi isi teks, grafik, dan listener tetap utuh.
 *
 * @param left  indeks anak halaman yang masuk kolom kiri; sisanya ke kolom kanan
 * @param fill  indeks anak yang mengisi sisa tinggi kolom kiri (grafik editor)
 */
class SplitPage(
    private val scroll: ScrollView,
    private val left: Set<Int>,
    private val leftWeight: Float = 1f,
    private val fill: Int = -1
) {
    /** Pembungkus halaman; visibilitasnya yang diatur saat pindah tab. */
    val host = FrameLayout(scroll.context)

    private val content = scroll.getChildAt(0) as LinearLayout
    private val children = List(content.childCount) { content.getChildAt(it) }
    private val params = children.map { it.layoutParams }
    private val graph = if (fill >= 0) (children[fill] as ViewGroup).getChildAt(0) else null
    private val graphHeight = graph?.layoutParams?.height ?: 0

    init {
        val parent = scroll.parent as ViewGroup
        val index = parent.indexOfChild(scroll)
        parent.removeViewAt(index)
        host.visibility = scroll.visibility
        scroll.visibility = View.VISIBLE
        host.addView(scroll, MATCH_PARENT, MATCH_PARENT)
        parent.addView(host, index, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun apply(landscape: Boolean) {
        children.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        host.removeAllViews()
        graph?.let {
            it.layoutParams = it.layoutParams.apply { height = if (landscape) MATCH_PARENT else graphHeight }
        }
        if (!landscape) {
            children.forEachIndexed { i, v -> content.addView(v, params[i]) }
            host.addView(scroll, MATCH_PARENT, MATCH_PARENT)
            return
        }

        val d = host.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        fun column() = LinearLayout(host.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(6), px(12), px(6), px(12))
            clipChildren = false
            clipToPadding = false
        }
        val a = column()
        val b = column()
        children.forEachIndexed { i, v ->
            val old = params[i] as ViewGroup.MarginLayoutParams
            val lp = LinearLayout.LayoutParams(old)
            (params[i] as? LinearLayout.LayoutParams)?.let { lp.gravity = it.gravity }
            if (i == fill) { lp.height = 0; lp.weight = 1f }
            (if (i in left) a else b).addView(v, lp)
        }

        // Kolom berisi grafik tidak digulir agar grafik bisa memenuhi tinggi layar.
        fun scrolling(column: View) = ScrollView(host.context).apply {
            isVerticalScrollBarEnabled = false
            addView(column, MATCH_PARENT, WRAP_CONTENT)
        }
        val row = LinearLayout(host.context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(px(14), 0, px(14), 0)
            addView(if (fill >= 0) a else scrolling(a), LinearLayout.LayoutParams(0, MATCH_PARENT, leftWeight))
            addView(scrolling(b), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = px(4) })
        }
        host.addView(row, MATCH_PARENT, MATCH_PARENT)
    }
}

/** Bar navigasi dipendekkan (ikon saja) di landscape supaya konten lebih tinggi. */
fun BottomNavigationView.setCompact(compact: Boolean) {
    val d = resources.displayMetrics.density
    labelVisibilityMode =
        if (compact) NavigationBarView.LABEL_VISIBILITY_UNLABELED else NavigationBarView.LABEL_VISIBILITY_LABELED
    minimumHeight = ((if (compact) 56 else 80) * d).toInt()
    itemPaddingTop = ((if (compact) 8 else 12) * d).toInt()
    itemPaddingBottom = ((if (compact) 8 else 16) * d).toInt()
}
