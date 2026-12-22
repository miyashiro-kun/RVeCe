package com.ian.RVece

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pembersih suara untuk audio mono 16 kHz, dijalankan sebelum analisis RVC.
 * Urutan: filter dengung -> pengurang noise -> noise gate -> kompresor.
 * Semua kekuatan 0..1; 0 berarti tahap itu dilewati.
 */
object AudioFx {

    class Settings(val noise: Float, val gate: Float, val comp: Float, val highPassHz: Float) {
        val active get() = noise > 0f || gate > 0f || comp > 0f || highPassHz > 0f
    }

    private const val RATE = 16000f

    fun apply(input: FloatArray, s: Settings): FloatArray {
        if (!s.active || input.isEmpty()) return input
        var x = input.copyOf()
        if (s.highPassHz > 0f) highPass(x, s.highPassHz)
        if (s.noise > 0f) x = denoise(x, s.noise)
        if (s.gate > 0f) gate(x, s.gate)
        if (s.comp > 0f) compress(x, s.comp)
        return x
    }

    /** Seperti RVC: high-pass 48 Hz sebelum analisis, membuang rumble/dengung yang mengacaukan pitch. */
    fun rvcHighPass(input: FloatArray): FloatArray {
        if (input.isEmpty()) return input
        val x = input.copyOf()
        highPass(x, 48f)
        return x
    }

    /**
     * Mencegah pecah (clipping) pada hasil konversi: bila puncak melebihi [ceiling], seluruh klip
     * diperkecil secara seragam (seperti RVC resmi). Klip yang sudah aman tidak diubah.
     */
    fun limitPeak(x: FloatArray, ceiling: Float = 0.98f) {
        var peak = 0f
        for (v in x) peak = max(peak, abs(v))
        if (peak <= ceiling || peak <= 0f) return
        val g = ceiling / peak
        for (i in x.indices) x[i] *= g
    }

    // ------------------------------------------------------------ high-pass

    /** Dua biquad Butterworth berurutan (24 dB per oktaf), memotong dengung dan hembusan angin. */
    private fun highPass(x: FloatArray, hz: Float) {
        val w0 = 2.0 * PI * hz / RATE
        val alpha = sin(w0) / (2.0 * 0.7071)
        val c = cos(w0)
        val a0 = 1.0 + alpha
        val b0 = (1.0 + c) / 2.0 / a0
        val b1 = -(1.0 + c) / a0
        val b2 = b0
        val a1 = -2.0 * c / a0
        val a2 = (1.0 - alpha) / a0
        repeat(2) {
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            for (i in x.indices) {
                val v = x[i].toDouble()
                val y = b0 * v + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1; x1 = v; y2 = y1; y1 = y
                x[i] = y.toFloat()
            }
        }
    }

    // --------------------------------------------------------- level helpers

    private const val BLOCK = 160   // 10 ms

    private fun blockDb(x: FloatArray): FloatArray {
        val n = (x.size + BLOCK - 1) / BLOCK
        return FloatArray(n) { b ->
            val from = b * BLOCK
            val to = min(x.size, from + BLOCK)
            var sum = 0.0
            for (i in from until to) sum += x[i] * x[i]
            (10.0 * log10(sum / (to - from) + 1e-10)).toFloat()
        }
    }

    /** Level suara bicara: persentil ke-95 dari level per 10 ms, dalam dB. */
    private fun speechDb(db: FloatArray): Float {
        val sorted = db.filter { it > -90f }.sorted()
        if (sorted.isEmpty()) return -60f
        return sorted[((sorted.size - 1) * 0.95f).toInt()]
    }

    // ---------------------------------------------------------- noise reducer

    private const val N = 512
    private const val HOP = 256
    private const val BINS = N / 2 + 1

    private val window = FloatArray(N) { sqrt(0.5f - 0.5f * cos(2.0 * PI * it / N).toFloat()) }
    private val cosT = FloatArray(N / 2) { cos(2.0 * PI * it / N).toFloat() }
    private val sinT = FloatArray(N / 2) { -sin(2.0 * PI * it / N).toFloat() }

    /** FFT radix-2 di tempat. [inverse] membalik tanda tetapi belum membagi dengan N. */
    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val step = N / len
            val half = len / 2
            var i = 0
            while (i < N) {
                for (k in 0 until half) {
                    val wr = cosT[k * step]
                    val wi = if (inverse) -sinT[k * step] else sinT[k * step]
                    val a = i + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                }
                i += len
            }
            len = len shl 1
        }
    }

    /**
     * Pengurangan spektral. Profil noise diambil otomatis dari 10% potongan paling sunyi,
     * jadi tidak perlu rekaman noise terpisah. Penguatan dihaluskan agar tidak berbunyi "berdenting".
     */
    private fun denoise(x: FloatArray, strength: Float): FloatArray {
        val len = x.size
        val padded = FloatArray(len + 2 * N)
        System.arraycopy(x, 0, padded, N, len)

        // 1) profil noise dari potongan paling sunyi
        val frames = (padded.size - N) / N
        if (frames < 1) return x
        val energy = FloatArray(frames) { f ->
            var e = 0f
            for (i in f * N until f * N + N) e += padded[i] * padded[i]
            e
        }
        val order = energy.indices.sortedBy { energy[it] }
        val take = (frames / 10).coerceIn(min(frames, 4), 3000)
        val noise = FloatArray(BINS)
        val re = FloatArray(N)
        val im = FloatArray(N)
        for (t in 0 until take) {
            val start = order[t] * N
            for (i in 0 until N) { re[i] = padded[start + i] * window[i]; im[i] = 0f }
            fft(re, im, false)
            for (k in 0 until BINS) noise[k] += sqrt(re[k] * re[k] + im[k] * im[k]) / take
        }

        // 2) kurangi per frame, tumpuk dengan overlap-add (jendela akar-Hann, hop 50% = jumlah 1)
        val alpha = 1.5f + 3.0f * strength
        val floor = 0.35f - 0.32f * strength
        val prev = FloatArray(BINS) { 1f }
        val gain = FloatArray(BINS)
        val raw = FloatArray(BINS)
        val out = FloatArray(padded.size)
        var start = 0
        while (start + N <= padded.size) {
            for (i in 0 until N) { re[i] = padded[start + i] * window[i]; im[i] = 0f }
            fft(re, im, false)
            for (k in 0 until BINS) {
                val mag = sqrt(re[k] * re[k] + im[k] * im[k])
                raw[k] = max(floor, 1f - alpha * noise[k] / (mag + 1e-9f))
            }
            for (k in 0 until BINS) {
                val a = raw[max(0, k - 1)]; val c = raw[min(BINS - 1, k + 1)]
                val g = (a + 2f * raw[k] + c) / 4f
                // buka cepat (awal kata), tutup pelan
                gain[k] = if (g > prev[k]) 0.3f * prev[k] + 0.7f * g else 0.75f * prev[k] + 0.25f * g
                prev[k] = gain[k]
            }
            for (k in 0 until BINS) { re[k] *= gain[k]; im[k] *= gain[k] }
            for (k in BINS until N) { re[k] = re[N - k]; im[k] = -im[N - k] }
            fft(re, im, true)
            for (i in 0 until N) out[start + i] += re[i] / N * window[i]
            start += HOP
        }
        return out.copyOfRange(N, N + len)
    }

    // -------------------------------------------------------------- noise gate

    /** Level pada persentil [p] dari level per 10 ms, dalam dB. */
    private fun percentileDb(db: FloatArray, p: Float): Float {
        val sorted = db.filter { it > -90f }.sorted()
        if (sorted.isEmpty()) return -90f
        return sorted[((sorted.size - 1) * p).toInt()]
    }

    /**
     * Membisukan jeda di antara kalimat. Ambang diambil dari yang lebih tinggi antara:
     *  - sekian dB di bawah level bicara (cocok untuk mikrofon pelan maupun keras), dan
     *  - sedikit di atas lantai noise ruangan (15% potongan paling sunyi), supaya desis ruangan
     *    yang jauh di bawah suara bicara pun ikut ditutup, walau slider belum penuh.
     * Ambang tidak pernah lebih tinggi dari 16 dB di bawah level bicara, jadi suara pelan tetap aman
     * meski rekaman nyaris tanpa jeda.
     */
    private fun gate(x: FloatArray, strength: Float) {
        val db = blockDb(x)
        val speech = speechDb(db)
        val byOffset = speech - (50f - 32f * strength)
        val byFloor = percentileDb(db, 0.15f) + 8f + 10f * strength
        val threshold = min(max(byOffset, byFloor), speech - 16f)
        val floorGain = 10f.pow(-(15f + 30f * strength) / 20f)
        val hold = 6                       // 60 ms
        val n = db.size
        val gains = FloatArray(n + 1)
        var g = floorGain
        var holdLeft = 0
        for (b in 0 until n) {
            // lihat 20 ms ke depan agar awal kata tidak terpotong
            val open = db[b] > threshold || (b + 1 < n && db[b + 1] > threshold) ||
                (b + 2 < n && db[b + 2] > threshold)
            if (open) holdLeft = hold else if (holdLeft > 0) holdLeft--
            val target = if (holdLeft > 0) 1f else floorGain
            g += (target - g) * (if (target > g) 0.7f else 0.12f)
            gains[b] = g
        }
        gains[n] = gains[max(0, n - 1)]
        for (i in x.indices) {
            val b = i / BLOCK
            val t = (i % BLOCK) / BLOCK.toFloat()
            x[i] *= gains[b] * (1f - t) + gains[b + 1] * t
        }
    }

    // -------------------------------------------------------------- compressor

    /** Meratakan volume keras-pelan, lalu menaikkan hasilnya sampai puncak sekitar 0,9. */
    private fun compress(x: FloatArray, strength: Float) {
        val speech = speechDb(blockDb(x))
        val threshold = speech - 4f - 10f * strength
        val ratio = 1f + 5f * strength
        val attack = exp(-1.0 / (0.005 * RATE)).toFloat()
        val release = exp(-1.0 / (0.100 * RATE)).toFloat()
        var env = 0f
        var peak = 1e-6f
        for (i in x.indices) {
            val a = abs(x[i])
            env = if (a > env) attack * env + (1f - attack) * a else release * env + (1f - release) * a
            val envDb = 20f * log10(env + 1e-6f)
            val over = envDb - threshold
            if (over > 0f) {
                val gDb = -over * (1f - 1f / ratio)
                x[i] *= exp(gDb * 0.11512925f)
            }
            peak = max(peak, abs(x[i]))
        }
        val makeup = (0.9f / peak).coerceIn(0.25f, 10f)
        for (i in x.indices) x[i] *= makeup
    }
}
