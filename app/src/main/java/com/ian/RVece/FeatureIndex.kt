package com.ian.RVece

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** Isi index.bin. Mencari 8 vektor termirip, dibobot (1/jarak)^2 seperti di RVC. */
class FeatureIndex(file: File) {
    private val count: Int
    val dim: Int
    private val data: FloatArray

    init {
        val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(buf.remaining() > 12 && buf.int == 0x49435652) { "Bukan file index.bin. Konversi .index dulu" }
        count = buf.int
        dim = buf.int
        require(count > 0 && dim > 0 && buf.remaining().toLong() == count.toLong() * dim * 4) { "index.bin rusak" }
        data = FloatArray(count * dim)
        buf.asFloatBuffer().get(data)
    }

    fun retrieve(feats: Array<FloatArray>): Array<FloatArray> {
        require(feats[0].size == dim) { "Index tidak cocok dengan model (dimensi $dim)" }
        val out = Array(feats.size) { FloatArray(dim) }
        val workers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        List(workers) { w ->
            thread { for (i in w until feats.size step workers) search(feats[i], out[i]) }
        }.forEach { it.join() }
        return out
    }

    private fun search(q: FloatArray, out: FloatArray) {
        val k = minOf(8, count)
        val best = FloatArray(k) { Float.MAX_VALUE }
        val ids = IntArray(k)
        var worst = 0
        for (v in 0 until count) {
            val base = v * dim
            var d = 0f
            var j = 0
            // Berhenti lebih awal kalau sudah pasti lebih jauh dari kandidat terburuk.
            while (j < dim && d < best[worst]) {
                val end = minOf(j + 64, dim)
                while (j < end) { val x = q[j] - data[base + j]; d += x * x; j++ }
            }
            if (d < best[worst]) {
                best[worst] = d
                ids[worst] = v
                for (n in 0 until k) if (best[n] > best[worst]) worst = n
            }
        }
        val weights = FloatArray(k) { val r = 1f / maxOf(best[it], 1e-6f); r * r }
        val total = weights.sum()
        if (total <= 0f) { q.copyInto(out); return }
        for (n in 0 until k) {
            val w = weights[n] / total
            val base = ids[n] * dim
            for (j in 0 until dim) out[j] += w * data[base + j]
        }
    }
}
