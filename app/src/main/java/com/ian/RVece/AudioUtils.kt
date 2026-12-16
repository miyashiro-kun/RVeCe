package com.ian.RVece

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

object AudioUtils {

    class Pcm(val samples: FloatArray, val sampleRate: Int)

    /** Reads a 16-bit PCM WAV file and mixes it down to mono. */
    fun readWav(file: File): Pcm {
        val b = file.readBytes()
        require(b.size > 44) { "File too small to be a WAV" }
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 1
        var sr = 16000
        var bits = 16
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val size = bb.getInt(pos + 4)
            if (id == "fmt ") {
                channels = bb.getShort(pos + 10).toInt()
                sr = bb.getInt(pos + 12)
                bits = bb.getShort(pos + 22).toInt()
            } else if (id == "data") {
                dataStart = pos + 8
                dataLen = if (size < 0) b.size - dataStart else min(size, b.size - dataStart)
                break
            }
            pos += 8 + size + (size and 1)
        }
        require(dataStart >= 0) { "No data chunk in WAV" }
        require(bits == 16) { "Only 16-bit PCM WAV is supported (got $bits-bit)" }
        val frames = dataLen / (2 * channels)
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += bb.getShort(dataStart + (i * channels + c) * 2) / 32768f
            }
            out[i] = sum / channels
        }
        return Pcm(out, sr)
    }

    fun writeWav(file: File, samples: FloatArray, sampleRate: Int) {
        val dataLen = samples.size * 2
        val bb = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + dataLen)
        bb.put("WAVE".toByteArray()); bb.put("fmt ".toByteArray())
        bb.putInt(16); bb.putShort(1); bb.putShort(1)
        bb.putInt(sampleRate); bb.putInt(sampleRate * 2)
        bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray()); bb.putInt(dataLen)
        for (s in samples) {
            val v = (max(-1f, min(1f, s)) * 32767f).toInt()
            bb.putShort(v.toShort())
        }
        file.writeBytes(bb.array())
    }

    fun resample(input: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to || input.isEmpty()) return input
        val outLen = (input.size.toLong() * to / from).toInt()
        val out = FloatArray(outLen)
        val ratio = from.toDouble() / to
        for (i in 0 until outLen) {
            val p = i * ratio
            val i0 = p.toInt()
            val i1 = min(i0 + 1, input.size - 1)
            val f = (p - i0).toFloat()
            out[i] = input[min(i0, input.size - 1)] * (1 - f) + input[i1] * f
        }
        return out
    }

    /** Simple 16 kHz mono microphone recorder. */
    class Recorder {
        private var record: AudioRecord? = null
        private var thread: Thread? = null
        @Volatile private var running = false
        private val chunks = ArrayList<ShortArray>()
        private val effects = ArrayList<AudioEffect>()

        /** Called from the recording thread with the RMS level (0..1) of each ~64 ms block. */
        @Volatile var onLevel: ((Float) -> Unit)? = null

        @SuppressLint("MissingPermission")
        /** @param builtInNoise nyalakan peredam noise bawaan HP bila tersedia */
        fun start(builtInNoise: Boolean = false) {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, rate)
            )
            record = rec
            effects.clear()
            if (builtInNoise && NoiseSuppressor.isAvailable()) {
                try {
                    NoiseSuppressor.create(rec.audioSessionId)?.let { it.setEnabled(true); effects.add(it) }
                } catch (_: Throwable) {}
            }
            chunks.clear()
            running = true
            rec.startRecording()
            thread = Thread {
                val buf = ShortArray(1024)
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        synchronized(chunks) { chunks.add(buf.copyOf(n)) }
                        var sum = 0.0
                        for (i in 0 until n) { val v = buf[i] / 32768.0; sum += v * v }
                        onLevel?.invoke(kotlin.math.sqrt(sum / n).toFloat())
                    }
                }
            }.also { it.start() }
        }

        fun stop(): FloatArray {
            running = false
            thread?.join()
            record?.stop()
            effects.forEach { try { it.release() } catch (_: Throwable) {} }
            effects.clear()
            record?.release()
            record = null
            val total = synchronized(chunks) { chunks.sumOf { it.size } }
            val out = FloatArray(total)
            var p = 0
            synchronized(chunks) {
                for (c in chunks) for (s in c) out[p++] = s / 32768f
            }
            return out
        }
    }
}
