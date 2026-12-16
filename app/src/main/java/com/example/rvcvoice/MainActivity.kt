package com.example.rvcvoice

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val engine = RvcEngine()
    private val worker = Executors.newSingleThreadExecutor()
    private val recorder = AudioUtils.Recorder()
    private var recording = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    @Volatile private var lastAnalysis: RvcEngine.Analysis? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvPitch: TextView
    private lateinit var etSr: EditText
    private lateinit var etText: EditText
    private lateinit var seekPitch: SeekBar
    private lateinit var btnRecord: Button
    private lateinit var editor: PitchEditorView

    private val outFile get() = File(getExternalFilesDir(null) ?: filesDir, "rvc_output.wav")

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "model.onnx") { f -> engine.loadSynth(f) } }
    }
    private val pickHubert = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "hubert.onnx") { f -> engine.loadHubert(f) } }
    }
    private val pickRmvpe = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "rmvpe.onnx") { f -> engine.loadRmvpe(f) } }
    }
    private val pickWav = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { convertWavUri(it) }
    }
    private val saveResult = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        uri?.let { u ->
            try {
                contentResolver.openOutputStream(u)?.use { o ->
                    outFile.inputStream().use { it.copyTo(o) }
                }
                toast("Saved")
            } catch (e: Throwable) {
                toast("Save failed: ${e.message}")
            }
        }
    }
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) toggleRecording() else toast("Microphone permission denied")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        tvPitch = findViewById(R.id.tvPitch)
        etSr = findViewById(R.id.etSr)
        etText = findViewById(R.id.etText)
        seekPitch = findViewById(R.id.seekPitch)
        btnRecord = findViewById(R.id.btnRecord)
        editor = findViewById(R.id.pitchEditor)

        findViewById<Button>(R.id.btnModel).setOnClickListener { pickModel.launch(arrayOf("*/*")) }
        findViewById<Button>(R.id.btnHubert).setOnClickListener { pickHubert.launch(arrayOf("*/*")) }
        findViewById<Button>(R.id.btnRmvpe).setOnClickListener { pickRmvpe.launch(arrayOf("*/*")) }
        findViewById<Button>(R.id.btnPick).setOnClickListener {
            pickWav.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*"))
        }
        findViewById<Button>(R.id.btnPlay).setOnClickListener { playResult() }
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            if (outFile.exists()) saveResult.launch("rvc_voice.wav") else toast("Nothing to save yet")
        }
        findViewById<Button>(R.id.btnSpeak).setOnClickListener { speak() }
        btnRecord.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) toggleRecording() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        // Pitch editor controls
        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, id ->
            editor.mode = when (id) {
                R.id.rbDraw -> PitchEditorView.Mode.DRAW
                R.id.rbErase -> PitchEditorView.Mode.ERASE
                R.id.rbSelect -> PitchEditorView.Mode.SELECT
                else -> PitchEditorView.Mode.SCROLL
            }
        }
        findViewById<Button>(R.id.btnSmooth).setOnClickListener { editor.applySmooth() }
        findViewById<Button>(R.id.btnSnap).setOnClickListener { editor.applySnap() }
        findViewById<Button>(R.id.btnFlat).setOnClickListener { editor.applyFlatten() }
        findViewById<Button>(R.id.btnUp).setOnClickListener { editor.applyShift(1) }
        findViewById<Button>(R.id.btnDown).setOnClickListener { editor.applyShift(-1) }
        findViewById<Button>(R.id.btnUndo).setOnClickListener { editor.undo() }
        findViewById<Button>(R.id.btnReset).setOnClickListener { editor.reset() }
        findViewById<Button>(R.id.btnRender).setOnClickListener { renderEdited() }

        seekPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                tvPitch.text = "Pitch shift: ${p - 24} semitones"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        tts = TextToSpeech(this) { status -> ttsReady = status == TextToSpeech.SUCCESS }
        refreshStatus()
    }

    private fun pitchShift() = seekPitch.progress - 24
    private fun modelSr() = etSr.text.toString().toIntOrNull() ?: 48000

    private fun importModel(uri: Uri, name: String, loader: (File) -> Unit) {
        log("Loading $name ...")
        worker.execute {
            try {
                val dest = File(filesDir, name)
                contentResolver.openInputStream(uri)!!.use { i ->
                    dest.outputStream().use { o -> i.copyTo(o) }
                }
                loader(dest)
                runOnUiThread { refreshStatus(); log("Loaded $name") }
            } catch (e: Throwable) {
                runOnUiThread { log("Failed to load $name: ${e.message}") }
            }
        }
    }

    private fun refreshStatus() { tvStatus.text = engine.describe() }

    private fun toggleRecording() {
        if (!recording) {
            recorder.start()
            recording = true
            btnRecord.text = "Stop recording and convert"
        } else {
            recording = false
            btnRecord.text = "Start recording"
            process(recorder.stop())
        }
    }

    private fun convertWavUri(uri: Uri) {
        worker.execute {
            try {
                val tmp = File(cacheDir, "input.wav")
                contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val pcm = AudioUtils.readWav(tmp)
                process(AudioUtils.resample(pcm.samples, pcm.sampleRate, 16000))
            } catch (e: Throwable) {
                runOnUiThread { log("Error: ${e.message}") }
            }
        }
    }

    private fun speak() {
        val text = etText.text.toString().trim()
        if (text.isEmpty()) return toast("Type some text first")
        if (!ttsReady) return toast("Android TTS engine not ready")
        if (!engine.ready) return toast("Load all three models first")
        log("Generating base speech ...")
        val ttsFile = File(cacheDir, "tts.wav")
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { runOnUiThread { log("TTS failed") } }
            override fun onDone(id: String?) {
                worker.execute {
                    try {
                        val pcm = AudioUtils.readWav(ttsFile)
                        process(AudioUtils.resample(pcm.samples, pcm.sampleRate, 16000))
                    } catch (e: Throwable) {
                        runOnUiThread { log("Error: ${e.message}") }
                    }
                }
            }
        })
        tts?.synthesizeToFile(text, Bundle(), ttsFile, "rvc_tts")
    }

    /** Analyses 16 kHz mono audio, loads its pitch into the editor, renders and plays. */
    private fun process(audio16k: FloatArray) {
        if (!engine.ready) {
            runOnUiThread { toast("Load all three models first") }
            return
        }
        if (audio16k.size < 16000 / 4) {
            runOnUiThread { toast("Audio too short") }
            return
        }
        runOnUiThread { log("Analysing ${audio16k.size / 16000f}s of audio ...") }
        worker.execute {
            try {
                val a = engine.analyze(audio16k)
                lastAnalysis = a
                runOnUiThread { editor.setCurve(a.f0) }
                render(a, a.f0)
            } catch (e: Throwable) {
                runOnUiThread { log("Conversion error: ${e.message}") }
            }
        }
    }

    private fun renderEdited() {
        val a = lastAnalysis ?: return toast("Convert some audio first")
        val curve = editor.getCurve()
        log("Rendering edited pitch ...")
        worker.execute {
            try {
                render(a, curve)
            } catch (e: Throwable) {
                runOnUiThread { log("Render error: ${e.message}") }
            }
        }
    }

    private fun render(a: RvcEngine.Analysis, curve: FloatArray) {
        val t0 = System.currentTimeMillis()
        val out = engine.synthesize(a, curve, pitchShift())
        AudioUtils.writeWav(outFile, out, modelSr())
        val dt = (System.currentTimeMillis() - t0) / 1000f
        runOnUiThread { log("Rendered in ${dt}s.\n${outFile.absolutePath}"); playResult() }
    }

    private fun playResult() {
        if (!outFile.exists()) return toast("Nothing to play yet")
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(outFile.absolutePath)
            prepare()
            start()
        }
    }

    private fun log(s: String) { tvLog.text = s }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        super.onDestroy()
        tts?.shutdown()
        player?.release()
        engine.close()
        worker.shutdown()
    }
}
