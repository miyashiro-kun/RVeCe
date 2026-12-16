package com.ian.RVece

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random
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

    val ready: Boolean get() = synth != null && hubert != null && rmvpe != null
    val hasSynth: Boolean get() = synth != null
    val hasHubert: Boolean get() = hubert != null
    val hasRmvpe: Boolean get() = rmvpe != null

    private var index: FeatureIndex? = null
    private var retrievedFor: Analysis? = null
    private var retrieved: Array<FloatArray>? = null
    @Volatile var indexRate = 0.5f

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

    fun analyze(audio16k: FloatArray): Analysis {
        val hubert = hubert ?: error("HuBERT model not loaded")
        val rmvpe = rmvpe ?: error("RMVPE model not loaded")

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

        // --- RMVPE pitch (supports f0 output, or 360-bin salience output that is decoded here)
        val rmvpeInputs = HashMap<String, OnnxTensor>()
        val f0: FloatArray
        try {
            val names = rmvpe.inputNames.toList()
            rmvpeInputs[names.first()] = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(audio16k), longArrayOf(1, audio16k.size.toLong())
            )
            for (n in names.drop(1)) {
                if (n.contains("thresh", true)) {
                    rmvpeInputs[n] = OnnxTensor.createTensor(env, floatArrayOf(0.03f))
                }
            }
            f0 = rmvpe.run(rmvpeInputs).use { r ->
                val tensor = r[0] as OnnxTensor
                val shape = tensor.info.shape
                val raw = flatten(tensor.value)
                if (shape.size == 3 && shape[2] == 360L) decodeSalience(raw, 0.03f) else raw
            }
        } finally {
            rmvpeInputs.values.forEach { it.close() }
        }
        return Analysis(feats, f0)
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

    /** @param f0 pitch in Hz per 10 ms frame (0 = unvoiced); may be edited by the user. */
    fun synthesize(a: Analysis, f0: FloatArray, pitchShift: Int): FloatArray {
        val synth = synth ?: error("RVC model not loaded")
        require(a.feats.isNotEmpty()) { "No features" }
        val feats = applyIndex(a)
        val dim = feats[0].size

        val pLen = min(feats.size * 2, f0.size)
        require(pLen > 0) { "Audio too short" }
        val factor = 2.0.pow(pitchShift / 12.0).toFloat()
        val melMin = 1127.0 * ln(1.0 + 50.0 / 700.0)
        val melMax = 1127.0 * ln(1.0 + 1100.0 / 700.0)

        val phone = FloatArray(pLen * dim)
        val pitch = LongArray(pLen)
        val pitchf = FloatArray(pLen)
        for (i in 0 until pLen) {
            System.arraycopy(feats[i / 2], 0, phone, i * dim, dim)
            val f = f0[i] * factor
            pitchf[i] = f
            pitch[i] = if (f <= 0f) 1L else {
                val mel = 1127.0 * ln(1.0 + f / 700.0)
                val c = (mel - melMin) * 254.0 / (melMax - melMin) + 1.0
                min(255.0, max(1.0, c)).roundToLong()
            }
        }

        val rnd = FloatArray(192 * pLen)
        val rng = Random()
        for (i in rnd.indices) rnd[i] = rng.nextGaussian().toFloat()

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
}
