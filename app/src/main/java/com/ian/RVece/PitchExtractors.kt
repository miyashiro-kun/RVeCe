package com.ian.RVece

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Algoritma ekstraksi nada yang tersedia. RMVPE memakai model ONNX; sisanya murni Kotlin (tanpa model). */
enum class F0Method(val label: String, val needsModel: Boolean) {
    RMVPE("RMVPE", true),
    YIN("YIN", false),
    AUTOCORR("Autocorr + Viterbi", false);

    companion object {
        fun fromName(n: String?) = values().firstOrNull { it.name == n } ?: RMVPE
    }
}

/**
 * Pelacak f0 klasik untuk audio 16 kHz mono. Keluaran: f0 (Hz, 0 = tak bersuara) per 10 ms,
 * jumlah frame = n / 160 + 1, sama dengan RMVPE sehingga sejajar dengan fitur HuBERT.
 */
object PitchExtractors {
    private const val SR = 16000
    private const val HOP = 160
    private const val FFT_N = 1024
    private const val TAU_MIN = 14      // ~1140 Hz
    private const val TAU_MAX = 320     // 50 Hz
    private const val F_MIN = 50.0

    fun frameCount(n: Int) = n / HOP + 1

    // ------------------------------------------------------------------ FFT

    private class Fft {
        val re = DoubleArray(FFT_N)
        val im = DoubleArray(FFT_N)
        private val cosT = DoubleArray(FFT_N / 2) { cos(2.0 * PI * it / FFT_N) }
        private val sinT = DoubleArray(FFT_N / 2) { -sin(2.0 * PI * it / FFT_N) }
        private val rev = IntArray(FFT_N).also { r ->
            val bits = Integer.numberOfTrailingZeros(FFT_N)
            for (i in 0 until FFT_N) r[i] = Integer.reverse(i) ushr (32 - bits)
        }

        fun clear() { re.fill(0.0); im.fill(0.0) }

        /** In-place; inverse = true menghasilkan hasil terskala 1/N. */
        fun run(inverse: Boolean) {
            for (i in 0 until FFT_N) {
                val j = rev[i]
                if (j > i) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= FFT_N) {
                val half = len / 2
                val step = FFT_N / len
                var s = 0
                while (s < FFT_N) {
                    for (k in 0 until half) {
                        val wr = cosT[k * step]
                        val wi = if (inverse) -sinT[k * step] else sinT[k * step]
                        val a = s + k
                        val b = a + half
                        val xr = re[b] * wr - im[b] * wi
                        val xi = re[b] * wi + im[b] * wr
                        re[b] = re[a] - xr; im[b] = im[a] - xi
                        re[a] += xr; im[a] += xi
                    }
                    s += len
                }
                len = len shl 1
            }
            if (inverse) {
                val scale = 1.0 / FFT_N
                for (i in 0 until FFT_N) {
                    re[i] = re[i] * scale
                    im[i] = im[i] * scale
                }
            }
        }
    }

    private fun at(a: FloatArray, i: Int) = if (i in a.indices) a[i] else 0f

    /** Ambang energi: frame yang lebih pelan dari ini dianggap hening. */
    private fun silenceGate(audio: FloatArray): Float {
        if (audio.isEmpty()) return 0f
        val blocks = ArrayList<Float>()
        var i = 0
        while (i + 400 <= audio.size) {
            var e = 0.0
            for (k in i until i + 400) e += audio[k] * audio[k]
            blocks.add(sqrt(e / 400).toFloat())
            i += 400
        }
        if (blocks.isEmpty()) return 0f
        blocks.sort()
        val loud = blocks[(blocks.size * 0.9f).toInt().coerceAtMost(blocks.size - 1)]
        return max(0.002f, loud * 0.03f)
    }

    // ------------------------------------------------------------------ YIN

    /**
     * YIN (de Cheveigne & Kawahara, 2002): fungsi selisih dihitung dengan FFT, dinormalisasi
     * kumulatif (CMNDF), lalu diambil lembah pertama di bawah [threshold] dan diinterpolasi parabola.
     * @param threshold 0,05-0,3; makin kecil makin ketat (lebih sedikit frame bersuara, lebih sedikit salah oktaf)
     */
    fun yin(audio: FloatArray, threshold: Float = 0.15f): FloatArray {
        val frames = frameCount(audio.size)
        val out = FloatArray(frames)
        val gate = silenceGate(audio)
        val w = 512
        val fft = Fft()
        val fy = Fft()
        val d = DoubleArray(TAU_MAX + 2)
        val cm = DoubleArray(TAU_MAX + 2)
        val seg = FloatArray(w + TAU_MAX + 1)

        for (t in 0 until frames) {
            val start = t * HOP - w / 2
            var rms = 0.0
            for (i in seg.indices) seg[i] = at(audio, start + i)
            for (i in 0 until w) rms += seg[i] * seg[i]
            if (sqrt(rms / w) < gate) continue

            // r(tau) = sum_j x[j] x[j+tau], j < w, lewat korelasi silang berbasis FFT
            fft.clear(); fy.clear()
            for (i in seg.indices) fft.re[i] = seg[i].toDouble()
            for (i in 0 until w) fy.re[i] = seg[i].toDouble()
            fft.run(false); fy.run(false)
            for (k in 0 until FFT_N) {
                // X * conj(Y)
                val xr = fft.re[k]; val xi = fft.im[k]
                val yr = fy.re[k]; val yi = -fy.im[k]
                fft.re[k] = xr * yr - xi * yi
                fft.im[k] = xr * yi + xi * yr
            }
            fft.run(true)

            // energi jendela bergeser: e(tau) = sum_{j=tau}^{tau+w-1} x[j]^2
            var e = 0.0
            for (i in 0 until w) e += seg[i].toDouble() * seg[i]
            val e0 = e
            d[0] = 0.0
            var run = 0.0
            cm[0] = 1.0
            for (tau in 1..TAU_MAX) {
                e += seg[tau + w - 1].toDouble() * seg[tau + w - 1] - seg[tau - 1].toDouble() * seg[tau - 1]
                d[tau] = max(0.0, e0 + e - 2.0 * fft.re[tau])
                run += d[tau]
                cm[tau] = if (run > 1e-12) d[tau] * tau / run else 1.0
            }

            var tau = TAU_MIN
            var found = -1
            while (tau < TAU_MAX) {
                if (cm[tau] < threshold) {
                    while (tau + 1 < TAU_MAX && cm[tau + 1] < cm[tau]) tau++
                    found = tau
                    break
                }
                tau++
            }
            if (found < 0) continue
            val f = SR / refine(cm, found, TAU_MAX)
            if (f in F_MIN..1100.0) out[t] = f.toFloat()
        }
        return out
    }

    /** Puncak/lembah parabola melalui tiga titik di sekitar [i]. */
    private fun refine(v: DoubleArray, i: Int, limit: Int): Double {
        if (i <= 0 || i >= limit) return i.toDouble()
        val a = v[i - 1]; val b = v[i]; val c = v[i + 1]
        val den = a - 2 * b + c
        if (abs(den) < 1e-12) return i.toDouble()
        return i + 0.5 * (a - c) / den
    }

    // ------------------------------------------------- Autocorrelation + Viterbi

    private class Cand(val f0: Double, val strength: Double)

    /**
     * Autokorelasi ternormalisasi bergaya Praat (jendela Hann, dikoreksi autokorelasi jendela) ditambah
     * jalur Viterbi: tiap frame punya beberapa kandidat nada + satu kandidat "tak bersuara", dan jalur
     * terbaik memberi hukuman pada lompatan oktaf serta pergantian bersuara/tak bersuara.
     * @param voicing 0,3-0,7; ambang kekuatan korelasi agar frame dianggap bersuara
     */
    fun autocorr(audio: FloatArray, voicing: Float = 0.45f): FloatArray {
        val frames = frameCount(audio.size)
        val out = FloatArray(frames)
        val n = 640
        val hann = DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * (it + 0.5) / n) }
        val fft = Fft()

        // autokorelasi jendela Hann itu sendiri, untuk koreksi
        fft.clear()
        for (i in 0 until n) fft.re[i] = hann[i]
        autoCorrInPlace(fft)
        val aw = DoubleArray(TAU_MAX + 2) { fft.re[it] / fft.re[0] }

        var globalPeak = 1e-9f
        for (x in audio) globalPeak = max(globalPeak, abs(x))
        val gate = silenceGate(audio)
        val silenceThr = 0.03
        val octaveCost = 0.01
        val jumpCost = 0.35
        val vuCost = 0.14

        val cands = ArrayList<List<Cand>>(frames)
        val r = DoubleArray(TAU_MAX + 2)
        for (t in 0 until frames) {
            val start = t * HOP - n / 2
            var localPeak = 0f
            var rms = 0.0
            fft.clear()
            for (i in 0 until n) {
                val x = at(audio, start + i)
                localPeak = max(localPeak, abs(x))
                rms += x * x
                fft.re[i] = x * hann[i]
            }
            val list = ArrayList<Cand>()
            val quiet = sqrt(rms / n) < gate
            if (!quiet) {
                autoCorrInPlace(fft)
                val r0 = fft.re[0]
                if (r0 > 1e-12) {
                    for (tau in 0..TAU_MAX + 1) {
                        r[tau] = if (aw[tau] > 1e-6) (fft.re[tau] / r0) / aw[tau] else 0.0
                    }
                    val peaks = ArrayList<Cand>()
                    for (tau in TAU_MIN..TAU_MAX) {
                        if (r[tau] > r[tau - 1] && r[tau] >= r[tau + 1] && r[tau] > 0.2) {
                            val tHat = refine(r, tau, TAU_MAX)
                            val f = SR / tHat
                            if (f < F_MIN || f > 1100.0) continue
                            val a = r[tau - 1]; val b = r[tau]; val c = r[tau + 1]
                            val den = a - 2 * b + c
                            val rp = if (abs(den) < 1e-12) b else b - 0.125 * (c - a) * (c - a) / den
                            val s = min(rp, 1.0) - octaveCost * ln(F_MIN / f) / ln(2.0)
                            peaks.add(Cand(f, s))
                        }
                    }
                    peaks.sortByDescending { it.strength }
                    for (i in 0 until min(14, peaks.size)) list.add(peaks[i])
                }
            }
            val rel = localPeak / globalPeak
            val unvoiced = voicing + max(0.0, 2.0 - rel / (silenceThr / (1.0 + voicing)))
            list.add(Cand(0.0, if (quiet) 10.0 else unvoiced))
            cands.add(list)
        }

        // Viterbi: maksimalkan jumlah kekuatan dikurangi biaya transisi
        val score = ArrayList<DoubleArray>(frames)
        val back = ArrayList<IntArray>(frames)
        for (t in 0 until frames) {
            val cur = cands[t]
            val s = DoubleArray(cur.size)
            val b = IntArray(cur.size)
            if (t == 0) {
                for (i in cur.indices) s[i] = cur[i].strength
            } else {
                val prev = cands[t - 1]
                val ps = score[t - 1]
                for (i in cur.indices) {
                    var best = Double.NEGATIVE_INFINITY
                    var arg = 0
                    for (j in prev.indices) {
                        val cost = when {
                            cur[i].f0 > 0 && prev[j].f0 > 0 ->
                                jumpCost * abs(ln(cur[i].f0 / prev[j].f0) / ln(2.0))
                            cur[i].f0 > 0 || prev[j].f0 > 0 -> vuCost
                            else -> 0.0
                        }
                        val v = ps[j] - cost
                        if (v > best) { best = v; arg = j }
                    }
                    s[i] = best + cur[i].strength
                    b[i] = arg
                }
            }
            score.add(s); back.add(b)
        }
        var idx = score[frames - 1].indices.maxByOrNull { score[frames - 1][it] } ?: 0
        for (t in frames - 1 downTo 0) {
            out[t] = cands[t][idx].f0.toFloat()
            idx = back[t][idx]
        }
        return out
    }

    /** fft.re berisi sinyal nyata; hasil: autokorelasi di fft.re (lag 0..). Bantalan nol sampai 1024. */
    private fun autoCorrInPlace(fft: Fft) {
        java.util.Arrays.fill(fft.im, 0.0)
        fft.run(false)
        for (k in 0 until FFT_N) {
            fft.re[k] = fft.re[k] * fft.re[k] + fft.im[k] * fft.im[k]
            fft.im[k] = 0.0
        }
        fft.run(true)
    }
}
