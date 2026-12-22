package com.ian.RVece

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * RVC inference with ONNX Runtime, split in two stages so pitch can be edited:
 *   analyze():    audio (16k) -> ContentVec features + RMVPE f0   (slow, done once)
 *   synthesize(): features + (edited) f0 -> RVC model -> audio     (re-run after edits)
 */
class RvcEngine {
    class Analysis(val feats: Array<FloatArray>, val f0: FloatArray)

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var synth: OrtSession? = null
    private var hubert: OrtSession? = null
    private var rmvpe: OrtSession? = null

    /** Algoritma ekstraksi nada. Hanya RMVPE yang butuh model rmvpe.onnx. */
    @Volatile var f0Method: F0Method = F0Method.RMVPE

    /** Ambang YIN (0,05-0,3) dan ambang bersuara Autocorr (0,3-0,7). */
    @Volatile var yinThreshold = 0.15f
    @Volatile var acVoicing = 0.45f

    val ready: Boolean get() = synth != null && hubert != null &&
        (!f0Method.needsModel || rmvpe != null)
    val hasSynth: Boolean get() = synth != null
    val hasHubert: Boolean get() = hubert != null
    val hasRmvpe: Boolean get() = rmvpe != null

    private var index: FeatureIndex? = null
    private var retrievedFor: Analysis? = null
    private var retrieved: Array<FloatArray>? = null
    @Volatile var indexRate = 0.5f

    /**
     * Seperti `protect` di RVC: 0..0,5. Pada frame tak bersuara (konsonan, napas) fitur asli dicampur
     * kembali supaya tidak tergerus index. 0,5 = mati. Hanya berpengaruh bila index aktif.
     */
    @Volatile var protect = 0.5f

    /**
     * Ambang suara bersuara RMVPE. RVC memakai 0,03, tetapi pada acapella dengan napas/reverb ambang itu
     * meloloskan frame derau sebagai "bersuara" dengan nada acak. Naikkan bila masih ada lonjakan,
     * turunkan bila bagian pelan malah jadi tak bernada.
     */
    @Volatile var voicingThreshold = 0.1f

    fun loadIndex(f: File) { index = FeatureIndex(f); retrievedFor = null }
    fun clearIndex() { index = null; retrievedFor = null; retrieved = null }

    /** Campur fitur HuBERT dengan fitur termirip dari index. Hasil pencarian disimpan per audio. */
    private fun applyIndex(a: Analysis): Array<FloatArray> {
        val idx = index ?: return a.feats
        val rate = indexRate
        if (rate <= 0f) return a.feats
        if (retrievedFor !== a) { retrieved = idx.retrieve(a.feats); retrievedFor = a }
        val found = retrieved!!
        return Array(a.feats.size) { i ->
            FloatArray(idx.dim) { j -> found[i][j] * rate + a.feats[i][j] * (1f - rate) }
        }
    }

    private fun open(file: File): OrtSession {
        return OrtSession.SessionOptions().use { opts ->
            // Sisakan inti CPU untuk layar dan keyboard.
            opts.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
            // Thread tidak berputar menunggu kerja berikutnya.
            opts.addConfigEntry("session.intra_op.allow_spinning", "0")
            // Jangan menahan memori puncak setelah proses selesai.
            opts.setCPUArenaAllocator(false)
            opts.setMemoryPatternOptimization(false)
            env.createSession(file.absolutePath, opts)
        }
    }

    fun loadSynth(f: File) { val s = open(f); synth?.close(); synth = s }
    fun loadHubert(f: File) { val s = open(f); hubert?.close(); hubert = s }
    fun loadRmvpe(f: File) { val s = open(f); rmvpe?.close(); rmvpe = s }

    fun describe(): String {
        fun d(n: String, s: OrtSession?) =
            if (s == null) "$n: not loaded" else "$n: in=${s.inputNames} out=${s.outputNames}"
        return listOf(d("model", synth), d("hubert", hubert), d("rmvpe", rmvpe)).joinToString("\n")
    }

    /**
     * Audio panjang dianalisis per potongan 20 detik (plus 0,5 detik konteks di kiri-kanan) supaya
     * memori tidak membengkak. Kelipatan 320 sampel menjaga fitur (50/dtk) dan f0 (100/dtk) tetap sejajar.
     * @param onChunk dipanggil (bagian ke-i, jumlah bagian) sebelum tiap potongan diproses
     */
    fun analyze(rawAudio16k: FloatArray, onChunk: (Int, Int) -> Unit = { _, _ -> }): Analysis {
        // Bantalan pantulan (reflect) di kedua ujung, seperti RVC resmi, agar awal/akhir klip tidak
        // berartefak. Kelipatan 320 sampel menjaga fitur (50/dtk) dan f0 (100/dtk) tetap sejajar;
        // bantalan dibuang lagi setelah analisis.
        val pad = (min(EDGE_PAD, rawAudio16k.size - 1) / 320) * 320
        if (pad < 320) return analyzeCore(rawAudio16k, onChunk)
        val n = rawAudio16k.size
        val padded = FloatArray(n + 2 * pad) { i ->
            val k = i - pad
            when {
                k < 0 -> rawAudio16k[-k]
                k >= n -> rawAudio16k[2 * (n - 1) - k]
                else -> rawAudio16k[k]
            }
        }
        val a = analyzeCore(padded, onChunk)
        val fp = pad / 320
        val keepF = a.feats.size - 2 * fp
        if (keepF <= 0) return a
        val feats = Array(keepF) { a.feats[fp + it] }
        val f0Len = max(0, min(a.f0.size - fp * 2, n / 160 + 1))
        val f0 = a.f0.copyOfRange(fp * 2, fp * 2 + f0Len)
        return Analysis(feats, f0)
    }

    private fun analyzeCore(rawAudio16k: FloatArray, onChunk: (Int, Int) -> Unit): Analysis {
        val audio16k = AudioFx.rvcHighPass(rawAudio16k)
        val n = audio16k.size
        if (n <= SINGLE_PASS) {
            val a = analyzeChunk(audio16k)
            return Analysis(a.feats, cleanF0(a.f0))
        }
        val parts = (n + CHUNK - 1) / CHUNK
        val feats = ArrayList<FloatArray>()
        val f0 = ArrayList<FloatArray>()
        var s = 0
        var part = 0
        while (s < n) {
            onChunk(++part, parts)
            val e = min(n, s + CHUNK)
            val last = e == n
            val from = max(0, s - PAD)
            val to = if (last) n else min(n, e + PAD)
            val a = analyzeChunk(audio16k.copyOfRange(from, to))
            val skip = (s - from) / 320
            val take = (if (last) a.feats.size - skip else (e - s) / 320)
                .coerceIn(0, max(0, a.feats.size - skip))
            for (i in 0 until take) feats.add(a.feats[skip + i])
            f0.add(FloatArray(take * 2) { i -> a.f0.getOrElse(skip * 2 + i) { 0f } })
            s = e
        }
        require(feats.isNotEmpty()) { "Audio too short" }
        val allF0 = FloatArray(f0.sumOf { it.size })
        var p = 0
        for (c in f0) { System.arraycopy(c, 0, allF0, p, c.size); p += c.size }
        return Analysis(feats.toTypedArray(), cleanF0(allF0))
    }

    private fun analyzeChunk(audio16k: FloatArray): Analysis {
        val hubert = hubert ?: error("HuBERT model not loaded")

        // --- ContentVec / HuBERT features (handles [1,1,N] or [1,N] input, [1,T,C] or [1,C,T] output)
        val hubName = hubert.inputNames.first()
        val hubRank = (hubert.inputInfo[hubName]?.info as? TensorInfo)?.shape?.size ?: 3
        val hubShape = if (hubRank == 2) longArrayOf(1, audio16k.size.toLong())
                       else longArrayOf(1, 1, audio16k.size.toLong())
        val feats: Array<FloatArray> = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(audio16k), hubShape
        ).use { t ->
            hubert.run(mapOf(hubName to t)).use { r ->
                val tensor = r[0] as OnnxTensor
                val shape = tensor.info.shape
                val flat = flatten(tensor.value)
                fun isDim(v: Long) = v == 256L || v == 768L
                val dim: Int
                val channelsFirst: Boolean
                if (shape.size == 3 && isDim(shape[2])) { dim = shape[2].toInt(); channelsFirst = false }
                else if (shape.size == 3 && isDim(shape[1])) { dim = shape[1].toInt(); channelsFirst = true }
                else { dim = if (flat.size % 768 == 0) 768 else 256; channelsFirst = false }
                val frames = flat.size / dim
                Array(frames) { i ->
                    if (channelsFirst) FloatArray(dim) { c -> flat[c * frames + i] }
                    else flat.copyOfRange(i * dim, (i + 1) * dim)
                }
            }
        }

        val f0: FloatArray = when (f0Method) {
            F0Method.YIN -> PitchExtractors.yin(audio16k, yinThreshold)
            F0Method.AUTOCORR -> PitchExtractors.autocorr(audio16k, acVoicing)
            F0Method.RMVPE -> rmvpeF0(audio16k)
        }
        return Analysis(feats, f0)
    }

    /** RMVPE pitch (supports f0 output, or 360-bin salience output that is decoded here). */
    private fun rmvpeF0(audio16k: FloatArray): FloatArray {
        val rmvpe = rmvpe ?: error("RMVPE model not loaded")
        val rmvpeInputs = HashMap<String, OnnxTensor>()
        try {
            val names = rmvpe.inputNames.toList()
            rmvpeInputs[names.first()] = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(audio16k), longArrayOf(1, audio16k.size.toLong())
            )
            for (n in names.drop(1)) {
                if (n.contains("thresh", true)) {
                    rmvpeInputs[n] = OnnxTensor.createTensor(env, floatArrayOf(voicingThreshold))
                }
            }
            return rmvpe.run(rmvpeInputs).use { r ->
                val tensor = r[0] as OnnxTensor
                val shape = tensor.info.shape
                val raw = flatten(tensor.value)
                if (shape.size == 3 && shape[2] == 360L) decodeSalience(raw, voicingThreshold) else raw
            }
        } finally {
            rmvpeInputs.values.forEach { it.close() }
        }
    }

    /** RVC-style decoding of RMVPE's [T, 360] salience map into f0 in Hz (0 = unvoiced). */
    private fun decodeSalience(s: FloatArray, threshold: Float): FloatArray {
        val frames = s.size / 360
        val out = FloatArray(frames)
        for (t in 0 until frames) {
            val base = t * 360
            var maxV = -1f
            var center = 0
            for (b in 0 until 360) {
                val v = s[base + b]
                if (v > maxV) { maxV = v; center = b }
            }
            if (maxV <= threshold) continue
            var ps = 0.0
            var ws = 0.0
            for (b in max(0, center - 4)..min(359, center + 4)) {
                val w = s[base + b].toDouble()
                ps += w * (20.0 * b + 1997.3794084376191)
                ws += w
            }
            if (ws <= 0.0) continue
            val f = 10.0 * 2.0.pow(ps / ws / 1200.0)
            if (f > 10.0001) out[t] = f.toFloat()
        }
        return out
    }

    /**
     * Merapikan kurva f0 dari RMVPE:
     *  1) nilai di luar jangkauan suara dibuang;
     *  2) kesalahan oktaf (tepat 2x / 0,5x nada sekitarnya) yang berlangsung <= 300 ms dilipat balik;
     *  3) lonjakan pendek (<= 80 ms) yang jauh dari nada sekitarnya diinterpolasi;
     *  4) celah tak-bersuara <= 40 ms di antara dua bagian bersuara (pitch hilang sesaat karena ambang
     *     RMVPE) ditambal dengan interpolasi, lalu segmen bersuara < 60 ms dibuang;
     *  5) frame yang menyimpang > 120 cent dari median 7 frame di sekitarnya diganti median itu. Frame
     *     lain TIDAK disentuh: getaran halus (jitter/vibrato) harus utuh, kalau dihaluskan suara jadi robotik.
     * Nada yang memang berpindah jauh dan bertahan lama tidak disentuh.
     */
    private fun cleanF0(raw: FloatArray): FloatArray {
        val n = raw.size
        if (n == 0) return raw
        val f = FloatArray(n) { val v = raw[it]; if (v in F0_MIN..F0_MAX) v else 0f }

        fun voicedMedian(a: FloatArray, c: Int, r: Int): Float {
            val v = ArrayList<Float>()
            for (k in max(0, c - r)..min(n - 1, c + r)) if (a[k] > 0f) v.add(a[k])
            if (v.size < 3) return 0f
            v.sort()
            return v[v.size / 2]
        }

        // 2) kesalahan oktaf
        val dir = IntArray(n)
        for (i in 0 until n) {
            if (f[i] <= 0f) continue
            val m = voicedMedian(f, i, 50)
            if (m <= 0f) continue
            val r = f[i] / m
            dir[i] = when {
                r in 1.8f..2.25f -> 1
                r in 0.44f..0.56f -> -1
                else -> 0
            }
        }
        var i = 0
        while (i < n) {
            if (dir[i] == 0) { i++; continue }
            var j = i
            while (j < n && dir[j] == dir[i]) j++
            if (j - i <= OCTAVE_FIX_MAX) {
                for (k in i until j) f[k] = if (dir[i] > 0) f[k] / 2f else f[k] * 2f
            }
            i = j
        }

        // 3) lonjakan pendek (> ~5 semiton dari nada sekitar)
        val bad = BooleanArray(n)
        for (k in 0 until n) {
            if (f[k] <= 0f) continue
            val m = voicedMedian(f, k, 25)
            if (m > 0f) { val r = f[k] / m; bad[k] = r > 1.35f || r < 0.74f }
        }
        i = 0
        while (i < n) {
            if (!bad[i]) { i++; continue }
            var j = i
            while (j < n && bad[j]) j++
            if (j - i <= 8) {
                val l = if (i > 0) f[i - 1] else 0f
                val r = if (j < n) f[j] else 0f
                for (k in i until j) {
                    f[k] = if (l > 0f && r > 0f) {
                        val t = (k - i + 1).toFloat() / (j - i + 1)
                        Math.exp(ln(l.toDouble()) * (1 - t) + ln(r.toDouble()) * t).toFloat()
                    } else 0f
                }
            }
            i = j
        }

        // 4a) celah tak-bersuara pendek di antara dua bagian bersuara: tambal (pitch tidak boleh
        //     putus-nyambung tiap beberapa frame, itu terdengar sebagai bunyi kresek/robot)
        i = 0
        while (i < n) {
            if (f[i] > 0f) { i++; continue }
            var j = i
            while (j < n && f[j] <= 0f) j++
            if (i > 0 && j < n && j - i <= GAP_FILL_MAX) {
                val l = f[i - 1]
                val r = f[j]
                if (r / l in 0.79f..1.26f) {            // kedua sisi beda <= ~4 semiton
                    for (k in i until j) {
                        val t = (k - i + 1).toFloat() / (j - i + 1)
                        f[k] = exp(ln(l) * (1 - t) + ln(r) * t)
                    }
                }
            }
            i = j
        }

        // 4b) segmen bersuara terlalu pendek
        i = 0
        while (i < n) {
            if (f[i] <= 0f) { i++; continue }
            var j = i
            while (j < n && f[j] > 0f) j++
            if (j - i < MIN_VOICED) for (k in i until j) f[k] = 0f
            i = j
        }

        // 5) buang hanya frame yang melenceng jauh; jangan menghaluskan sisanya
        val out = f.copyOf()
        i = 0
        while (i < n) {
            if (f[i] <= 0f) { i++; continue }
            var j = i
            while (j < n && f[j] > 0f) j++
            despikeRun(f, out, i, j)
            i = j
        }
        return out
    }

    /** Di dalam satu segmen bersuara [s, e): frame yang jauh dari median sekitarnya diganti; sisanya tetap. */
    private fun despikeRun(f: FloatArray, out: FloatArray, s: Int, e: Int) {
        val len = e - s
        val lg = FloatArray(len) { ln(f[s + it]) }
        val win = FloatArray(2 * MED_R + 1)
        for (k in 0 until len) {
            val a = max(0, k - MED_R)
            val b = min(len - 1, k + MED_R)
            val m = b - a + 1
            System.arraycopy(lg, a, win, 0, m)
            java.util.Arrays.sort(win, 0, m)
            val med = win[m / 2]
            if (abs(lg[k] - med) > DESPIKE_LN) out[s + k] = exp(med)
        }
    }

    /** @param f0 pitch in Hz per 10 ms frame (0 = unvoiced); may be edited by the user. */
    fun synthesize(
        a: Analysis, f0: FloatArray, pitchShift: Int, onChunk: (Int, Int) -> Unit = { _, _ -> }
    ): FloatArray {
        require(a.feats.isNotEmpty()) { "No features" }
        val feats = applyIndex(a)
        // Frame fitur terakhir diulang satu kali (seperti RVC) agar ekor klip tidak terpotong.
        val total = min(feats.size * 2 + 2, f0.size)
        require(total > 0) { "Audio too short" }
        if (total <= SYN_CHUNK + 2 * SYN_CTX) return synthRange(a.feats, feats, f0, 0, total, pitchShift)

        // Audio panjang: sintesis per 15 detik dengan konteks 0,5 detik. Batas antar-potongan
        // di-crossfade (sin^2) selama XFADE frame. Noise acak diturunkan dari nomor frame absolut,
        // jadi kedua potongan memakai noise yang sama di daerah tumpang tindih, dan garis waktu
        // tidak bergeser (penting untuk editor pitch).
        val parts = ArrayList<FloatArray>()
        val count = (total + SYN_CHUNK - 1) / SYN_CHUNK
        var tail: FloatArray? = null
        var a0 = 0
        var idx = 0
        while (a0 < total) {
            onChunk(++idx, count)
            val b0 = min(total, a0 + SYN_CHUNK)
            val last = b0 == total
            val lo = max(0, a0 - SYN_CTX)
            val hi = min(total, b0 + SYN_CTX)
            val out = synthRange(a.feats, feats, f0, lo, hi, pitchShift)
            val perFrame = out.size / (hi - lo)
            val from = min(out.size, (a0 - lo) * perFrame)
            val coreLen = (b0 - a0) * perFrame
            val xf = XFADE * perFrame
            val wantTo = from + coreLen + (if (last) 0 else xf)
            val seg = out.copyOfRange(from, min(out.size, wantTo))
            val prev = tail
            if (prev != null) {
                val m = min(prev.size, seg.size)
                for (i in 0 until m) {
                    val w = Math.sin(0.5 * Math.PI * (i + 0.5) / m).let { (it * it).toFloat() }
                    seg[i] = prev[i] * (1f - w) + seg[i] * w
                }
            }
            val core = min(coreLen, seg.size)
            parts.add(seg.copyOfRange(0, core))
            tail = if (!last && seg.size >= core + xf) seg.copyOfRange(core, core + xf) else null
            a0 = b0
        }
        val all = FloatArray(parts.sumOf { it.size })
        var p = 0
        for (c in parts) { System.arraycopy(c, 0, all, p, c.size); p += c.size }
        return all
    }

    /** Gaussian baku deterministik dari (frame absolut, kanal): hash splitmix64 + Box-Muller. */
    private fun gauss(frame: Int, ch: Int): Float {
        fun mix(x0: Long): Long {
            var z = x0 + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
        val h = mix(NOISE_SEED xor (frame.toLong() shl 20) xor ch.toLong())
        val h2 = mix(h)
        val u1 = ((h ushr 11).toDouble() + 1.0) / 9007199254740993.0     // (0, 1]
        val u2 = (h2 ushr 11).toDouble() / 9007199254740992.0            // [0, 1)
        return (Math.sqrt(-2.0 * Math.log(u1)) * Math.cos(2.0 * Math.PI * u2)).toFloat()
    }

    /**
     * Sintesis frame dari lo sampai sebelum hi.
     * @param orig fitur HuBERT asli (untuk protect), @param feats fitur setelah index (bisa sama dengan orig)
     */
    private fun synthRange(
        orig: Array<FloatArray>, feats: Array<FloatArray>, f0: FloatArray, lo: Int, hi: Int, pitchShift: Int
    ): FloatArray {
        val synth = synth ?: error("RVC model not loaded")
        val dim = feats[0].size
        val pLen = hi - lo
        val factor = 2.0.pow(pitchShift / 12.0).toFloat()
        val melMin = 1127.0 * ln(1.0 + 50.0 / 700.0)
        val melMax = 1127.0 * ln(1.0 + 1100.0 / 700.0)
        val prot = protect.coerceIn(0f, 0.5f)
        val useProtect = prot < 0.5f && feats !== orig && orig.size == feats.size

        val phone = FloatArray(pLen * dim)
        val pitch = LongArray(pLen)
        val pitchf = FloatArray(pLen)
        for (i in 0 until pLen) {
            val src = min((lo + i) / 2, feats.size - 1)
            if (useProtect && f0[lo + i] < 1f) {
                val m = feats[src]; val o = orig[src]
                val base = i * dim
                for (j in 0 until dim) phone[base + j] = m[j] * prot + o[j] * (1f - prot)
            } else {
                System.arraycopy(feats[src], 0, phone, i * dim, dim)
            }
            val f = f0[lo + i] * factor
            pitchf[i] = f
            pitch[i] = if (f <= 0f) 1L else {
                val mel = 1127.0 * ln(1.0 + f / 700.0)
                val c = (mel - melMin) * 254.0 / (melMax - melMin) + 1.0
                min(255.0, max(1.0, c)).roundToLong()
            }
        }

        val rnd = FloatArray(192 * pLen)
        for (i in 0 until pLen) {
            val abs = lo + i
            for (c in 0 until 192) rnd[c * pLen + i] = gauss(abs, c) * 0.66666f
        }

        val inputs = HashMap<String, OnnxTensor>()
        try {
            for (name in synth.inputNames) {
                inputs[name] = when (name) {
                    "phone" -> OnnxTensor.createTensor(
                        env, FloatBuffer.wrap(phone), longArrayOf(1, pLen.toLong(), dim.toLong()))
                    "phone_lengths" -> OnnxTensor.createTensor(
                        env, LongBuffer.wrap(longArrayOf(pLen.toLong())), longArrayOf(1))
                    "pitch" -> OnnxTensor.createTensor(
                        env, LongBuffer.wrap(pitch), longArrayOf(1, pLen.toLong()))
                    "pitchf" -> OnnxTensor.createTensor(
                        env, FloatBuffer.wrap(pitchf), longArrayOf(1, pLen.toLong()))
                    "ds", "sid" -> OnnxTensor.createTensor(
                        env, LongBuffer.wrap(longArrayOf(0L)), longArrayOf(1))
                    "rnd" -> OnnxTensor.createTensor(
                        env, FloatBuffer.wrap(rnd), longArrayOf(1, 192, pLen.toLong()))
                    else -> error("Unexpected model input '$name'. Inputs: ${synth.inputNames}")
                }
            }
            return synth.run(inputs).use { r -> flatten(r[0].value) }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    private fun flatten(v: Any?): FloatArray = when (v) {
        is FloatArray -> v
        is Array<*> -> {
            val parts = v.map { flatten(it) }
            val out = FloatArray(parts.sumOf { it.size })
            var p = 0
            for (a in parts) { System.arraycopy(a, 0, out, p, a.size); p += a.size }
            out
        }
        else -> error("Unsupported tensor output type: ${v?.javaClass}")
    }

    fun close() {
        synth?.close(); hubert?.close(); rmvpe?.close()
    }

    private companion object {
        /** Sampai 30 detik (16 kHz) tetap satu kali jalan seperti sebelumnya. */
        const val SINGLE_PASS = 30 * 16000
        const val CHUNK = 20 * 16000
        const val PAD = 8000
        /** Dalam frame 10 ms; keduanya genap agar tetap sejajar dengan fitur (2 frame per fitur). */
        const val SYN_CHUNK = 1500
        const val SYN_CTX = 50
        /** Crossfade antar-potongan sintesis, dalam frame 10 ms (40 ms). */
        const val XFADE = 4
        /** Bantalan pantulan di tiap ujung analisis (0,5 dtk @16 kHz). */
        const val EDGE_PAD = 8000
        const val NOISE_SEED = 0x243F6A8885A308D3L
        const val F0_MIN = 50f
        const val F0_MAX = 1100f
        const val OCTAVE_FIX_MAX = 30
        const val MIN_VOICED = 6
        const val GAP_FILL_MAX = 4
        const val MED_R = 3
        /** 120 cent dalam satuan ln (cent * ln2 / 1200). */
        const val DESPIKE_LN = 0.0693f
    }
}
