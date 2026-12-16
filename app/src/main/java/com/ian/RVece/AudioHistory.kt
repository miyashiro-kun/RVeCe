package com.ian.RVece

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.android.material.card.MaterialCardView
import java.io.File

/** Riwayat hasil suara: satu WAV per generate, paling banyak 30. */
class AudioHistory(context: Context) {
    private val dir = File(context.filesDir, "history").apply { mkdirs() }
    private val labels = context.getSharedPreferences("history", Context.MODE_PRIVATE)

    fun files(): List<File> = dir.listFiles()?.sortedByDescending { it.name } ?: emptyList()

    fun label(file: File): String = labels.getString(file.name, "") ?: ""

    fun add(source: File, label: String) {
        val file = source.copyTo(File(dir, "${System.currentTimeMillis()}.wav"), overwrite = true)
        labels.edit().putString(file.name, label.replace('\n', ' ').take(80)).apply()
        files().drop(30).forEach { delete(it) }
    }

    fun delete(file: File) {
        file.delete()
        labels.edit().remove(file.name).apply()
    }
}

/** Matikan pemotongan di wadah biasa supaya bayangan kartu tidak terpotong. */
fun unclip(view: View) {
    if (view !is ViewGroup || view is MaterialCardView) return
    if (view is LinearLayout || view is FrameLayout && view !is android.widget.ScrollView &&
        view !is android.widget.HorizontalScrollView) {
        view.clipChildren = false
        view.clipToPadding = false
    }
    for (i in 0 until view.childCount) unclip(view.getChildAt(i))
}
