package com.ian.RVece

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Model tersimpan. Berkas diberi nama sesuai isinya (MD5), jadi HuBERT/RMVPE yang sama
 * dipakai bersama dan tidak disalin ulang untuk setiap model.
 */
class ModelStore(context: Context) {
    class Profile(val files: List<File>, val sampleRate: String, val index: File?, val indexRate: Float, val protect: Float = 0.5f)

    private val dir = File(context.filesDir, "library").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("models", Context.MODE_PRIVATE)
    private val state = context.getSharedPreferences("models_state", Context.MODE_PRIVATE)

    var lastUsed: String?
        get() = state.getString("last", null)
        set(v) = state.edit().putString("last", v).apply()

    fun names(): List<String> = prefs.all.keys.sortedBy { it.lowercase() }

    fun get(name: String): Profile? {
        val p = prefs.getString(name, null)?.split("|") ?: return null
        val index = p.getOrNull(4)?.takeIf { it.isNotEmpty() }?.let { File(dir, it) }
        return Profile(p.take(3).map { File(dir, it) }, p[3], index, p.getOrNull(5)?.toFloatOrNull() ?: 0.5f,
            p.getOrNull(6)?.toFloatOrNull() ?: 0.5f)
    }

    /** Memindahkan berkas ke pustaka (jika belum di sana), lalu mencatat model. */
    fun save(name: String, files: List<File>, sampleRate: String, index: File?, rate: Float, protect: Float = 0.5f): Profile {
        val stored = files.map { keep(it) }
        val storedIndex = index?.let { keep(it) }
        val names = stored.map { it.name } + sampleRate + (storedIndex?.name ?: "") + rate.toString() + protect.toString()
        prefs.edit().putString(name, names.joinToString("|")).apply()
        lastUsed = name
        return Profile(stored, sampleRate, storedIndex, rate, protect)
    }

    fun delete(name: String, inUse: List<File?>) {
        prefs.edit().remove(name).apply()
        if (lastUsed == name) lastUsed = null
        val used = names().flatMap { val p = get(it)!!; p.files + listOfNotNull(p.index) } + inUse.filterNotNull()
        dir.listFiles()?.filter { it !in used }?.forEach { it.delete() }
    }

    private fun keep(file: File): File {
        if (file.parentFile == dir) return file
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val dest = File(dir, md.digest().joinToString("") { "%02x".format(it) } + "." + file.extension)
        if (dest.exists()) file.delete() else check(file.renameTo(dest)) { "Gagal memindahkan ${file.name}" }
        return dest
    }
}
