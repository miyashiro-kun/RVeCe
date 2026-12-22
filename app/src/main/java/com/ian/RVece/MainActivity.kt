package com.ian.RVece

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.view.animation.DecelerateInterpolator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private val engine = RvcEngine()
    private lateinit var store: ModelStore
    /** Berkas yang sedang dimuat: model, HuBERT, RMVPE. Hanya diubah di thread worker. */
    private val current = arrayOfNulls<File>(3)
    private var currentIndex: File? = null
    private lateinit var history: AudioHistory
    @Volatile private var sourceLabel = ""
    private val pickIndex = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "index.bin", -1) { f -> engine.loadIndex(f) } }
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val recorder = AudioUtils.Recorder()
    private val ui = Handler(Looper.getMainLooper())
    private var recording = false
    private var recordStartMs = 0L
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var busyCount = 0
    private var syncingPitch = false
    @Volatile private var lastAnalysis: RvcEngine.Analysis? = null

    private lateinit var root: View
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var pages: List<View>
    private lateinit var splitPages: List<SplitPage>
    private lateinit var island: IslandView

    private lateinit var tvReady: TextView
    private lateinit var tvModelState: TextView
    private lateinit var tvHubertState: TextView
    private lateinit var tvRmvpeState: TextView
    private lateinit var etSr: EditText
    private lateinit var etText: EditText
    private lateinit var sliderTts: Slider
    private lateinit var sliderRec: Slider
    private lateinit var tvPitchTts: TextView
    private lateinit var tvPitchRec: TextView
    private lateinit var fabRecord: FloatingActionButton
    private lateinit var ripple: View
    private lateinit var tvTimer: TextView
    private lateinit var tvRecState: TextView
    private lateinit var waveLive: FlowWaveView
    private lateinit var btnRecStop: View
    private lateinit var tvRecMainLabel: TextView
    private lateinit var recDot: View
    private var recDotAnim: android.animation.ObjectAnimator? = null
    private var paused = false
    private var pausedTotalMs = 0L
    private var pauseStartMs = 0L
    private lateinit var heroWave: WaveformView
    private lateinit var editor: PitchEditorView
    private lateinit var miniPlayer: SwipeDismissCard
    private lateinit var btnPlay: MaterialButton
    private lateinit var resultWave: WaveformView
    private lateinit var tvResultInfo: TextView
    private lateinit var btnEditorPlay: MaterialButton
    private lateinit var tvEditorTime: TextView

    /** True bila berkas hasil di disk sama dengan yang tergambar di editor (bukan dari riwayat). */
    private var outMatchesEditor = false

    /** Rekaman mentah terakhir (16 kHz), supaya bisa diproses ulang dengan pengaturan pembersih lain. */
    @Volatile private var lastRaw: FloatArray? = null
    private lateinit var switchHw: MaterialSwitch
    private val fxDefaults = mapOf("fx_nr2" to 0f, "fx_gate2" to 0f, "fx_comp2" to 0f, "fx_hp2" to 0f)

    private val outFile get() = File(getExternalFilesDir(null) ?: filesDir, "rvc_output.wav")

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "model.onnx", 0) { f -> engine.loadSynth(f) } }
    }
    private val pickHubert = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "hubert.onnx", 1) { f -> engine.loadHubert(f) } }
    }
    private val pickRmvpe = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it, "rmvpe.onnx", 2) { f -> engine.loadRmvpe(f) } }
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
                note(getString(R.string.msg_saved))
            } catch (e: Throwable) {
                note(getString(R.string.msg_save_failed, e.message ?: ""))
            }
        }
    }
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording() else note(getString(R.string.msg_mic_denied))
    }

    private val timerTick = object : Runnable {
        override fun run() {
            if (!recording) return
            if (!paused) {
                val elapsed = SystemClock.elapsedRealtime() - recordStartMs - pausedTotalMs
                val s = (elapsed / 1000).toInt()
                tvTimer.text = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
                else "%02d:%02d".format(s / 60, s % 60)
            }
            ui.postDelayed(this, 200)
        }
    }

    private val playTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            try {
                val d = p.duration
                val pos = p.currentPosition
                if (d > 0) resultWave.progress = pos / d.toFloat()
                if (outMatchesEditor && !editor.isScrubbing) {
                    editor.setPlayhead(pos, follow = true)
                    updateEditorTime(pos)
                }
            } catch (_: IllegalStateException) { return }
            ui.postDelayed(this, 50)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        setupNavigation()
        setupHome()
        setupTts()
        setupRecord()
        setupCleaner()
        setupEditor()
        setupPlayer()
        setupModels()
        history = AudioHistory(this)
        refreshHistory()
        setupExpressions()
        setupOrientation()

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) setupAccents()
        }
        updatePitchLabels()
        refreshStatus()
    }

    // ---------------------------------------------------------------- setup

    private fun bindViews() {
        root = findViewById(R.id.root)
        bottomNav = findViewById(R.id.bottomNav)
        pages = listOf(
            findViewById(R.id.pageHome), findViewById(R.id.pageTts),
            findViewById(R.id.pageRecord), findViewById(R.id.pageEditor),
            findViewById(R.id.pageModels)
        )
        island = findViewById(R.id.island)
        tvReady = findViewById(R.id.tvReady)
        tvModelState = findViewById(R.id.tvModelState)
        tvHubertState = findViewById(R.id.tvHubertState)
        tvRmvpeState = findViewById(R.id.tvRmvpeState)
        etSr = findViewById(R.id.etSr)
        etText = findViewById(R.id.etText)
        sliderTts = findViewById(R.id.sliderPitchTts)
        sliderRec = findViewById(R.id.sliderPitchRec)
        tvPitchTts = findViewById(R.id.tvPitchTts)
        tvPitchRec = findViewById(R.id.tvPitchRec)
        fabRecord = findViewById(R.id.fabRecord)
        ripple = findViewById(R.id.ripple)
        tvTimer = findViewById(R.id.tvTimer)
        tvRecState = findViewById(R.id.tvRecState)
        waveLive = findViewById(R.id.waveLive)
        btnRecStop = findViewById(R.id.btnRecStop)
        tvRecMainLabel = findViewById(R.id.tvRecMainLabel)
        recDot = findViewById(R.id.recDot)
        heroWave = findViewById(R.id.heroWave)
        editor = findViewById(R.id.pitchEditor)
        miniPlayer = findViewById(R.id.miniPlayer)
        btnPlay = findViewById(R.id.btnPlay)
        resultWave = findViewById(R.id.resultWave)
        tvResultInfo = findViewById(R.id.tvResultInfo)
        btnEditorPlay = findViewById(R.id.btnEditorPlay)
        tvEditorTime = findViewById(R.id.tvEditorTime)
    }

    private fun setupNavigation() {
        bottomNav.setOnItemSelectedListener { item ->
            showPage(
                when (item.itemId) {
                    R.id.nav_home -> 0
                    R.id.nav_tts -> 1
                    R.id.nav_record -> 2
                    R.id.nav_models -> 4
                    else -> 3
                }
            )
            true
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (bottomNav.selectedItemId != R.id.nav_home) goTo(R.id.nav_home) else finish()
            }
        })
    }

    private fun setupHome() {
        heroWave.idleAnimation = true
        findViewById<View>(R.id.btnModel).setOnClickListener { pickModel.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnHubert).setOnClickListener { pickHubert.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnRmvpe).setOnClickListener { pickRmvpe.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.tileTts).setOnClickListener { goTo(R.id.nav_tts) }
        findViewById<View>(R.id.tileRecord).setOnClickListener { goTo(R.id.nav_record) }
    }

    private fun setupTts() {
        for (id in listOf(R.id.chipS1, R.id.chipS2, R.id.chipS3)) {
            findViewById<Chip>(id).setOnClickListener {
                etText.setText((it as Chip).text)
                etText.setSelection(etText.text.length)
            }
        }
        bindPitch(sliderTts, sliderRec)
        bindPitch(sliderRec, sliderTts)
        findViewById<View>(R.id.btnSpeak).setOnClickListener { speak() }
        styleDropdown(findViewById(R.id.ddAccent))
        styleDropdown(findViewById(R.id.ddExpression))
    }

    /** Daftar pilihan ikut membulat seperti kartu dan kolom isiannya. */
    private fun styleDropdown(menu: MaterialAutoCompleteTextView) {
        menu.setDropDownBackgroundDrawable(ContextCompat.getDrawable(this, R.drawable.bg_dropdown))
        menu.dropDownVerticalOffset = (4 * resources.displayMetrics.density).toInt()
    }

    private fun setupRecord() {
        updateRecordUi()
        btnRecStop.setOnClickListener { if (recording) stopRecording() }
        fabRecord.setOnClickListener {
            if (recording) togglePause()
            else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) startRecording()
            else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        findViewById<View>(R.id.btnPick).setOnClickListener {
            pickWav.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*"))
        }
        recorder.onLevel = { rms ->
            val level = sqrt(rms * 8f).coerceIn(0f, 1f)
            runOnUiThread {
                if (recording && !paused) {
                    waveLive.pushLevel(level)
                    ripple.animate().scaleX(1f + level * 0.5f).scaleY(1f + level * 0.5f)
                        .setDuration(70).start()
                }
            }
        }
    }

    // ------------------------------------------------------------ cleaner

    private fun setupCleaner() {
        val prefs = getPreferences(MODE_PRIVATE)
        switchHw = findViewById(R.id.switchHw)
        switchHw.isChecked = prefs.getBoolean("fx_hw2", false)
        switchHw.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("fx_hw2", on).apply() }

        fun bind(sliderId: Int, labelId: Int, key: String, text: (Int) -> String) {
            val slider = findViewById<Slider>(sliderId)
            val label = findViewById<TextView>(labelId)
            slider.value = prefs.getFloat(key, fxDefaults.getValue(key)).coerceIn(slider.valueFrom, slider.valueTo)
            label.text = text(slider.value.toInt())
            slider.addOnChangeListener { _, v, _ ->
                label.text = text(v.toInt())
                prefs.edit().putFloat(key, v).apply()
            }
        }
        bind(R.id.sliderNr, R.id.tvNr, "fx_nr2") { getString(R.string.fx_nr, it) }
        bind(R.id.sliderGate, R.id.tvGate, "fx_gate2") { getString(R.string.fx_gate, it) }
        bind(R.id.sliderComp, R.id.tvComp, "fx_comp2") { getString(R.string.fx_comp, it) }
        bind(R.id.sliderHp, R.id.tvHp, "fx_hp2") {
            if (it == 0) getString(R.string.fx_hp_off) else getString(R.string.fx_hp, it)
        }

        findViewById<View>(R.id.btnFxReset).setOnClickListener {
            findViewById<Slider>(R.id.sliderNr).value = fxDefaults.getValue("fx_nr2")
            findViewById<Slider>(R.id.sliderGate).value = fxDefaults.getValue("fx_gate2")
            findViewById<Slider>(R.id.sliderComp).value = fxDefaults.getValue("fx_comp2")
            findViewById<Slider>(R.id.sliderHp).value = fxDefaults.getValue("fx_hp2")
            switchHw.isChecked = false
        }
        findViewById<View>(R.id.btnReprocess).setOnClickListener {
            val raw = lastRaw ?: return@setOnClickListener note(getString(R.string.msg_no_recording))
            cleanAndProcess(raw)
        }
    }

    /** Pengaturan pembersih saat ini. Harus dibaca di thread UI. */
    private fun currentFx() = AudioFx.Settings(
        noise = findViewById<Slider>(R.id.sliderNr).value / 100f,
        gate = findViewById<Slider>(R.id.sliderGate).value / 100f,
        comp = findViewById<Slider>(R.id.sliderComp).value / 100f,
        highPassHz = findViewById<Slider>(R.id.sliderHp).value
    )

    /** Membersihkan audio 16 kHz di thread kerja, lalu mengubahnya. */
    private fun cleanAndProcess(audio16k: FloatArray) {
        val fx = currentFx()
        if (!fx.active) return process(audio16k)
        status(getString(R.string.msg_cleaning))
        busy(true)
        worker.execute {
            try {
                process(AudioFx.apply(audio16k, fx))
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    private fun setupEditor() {
        findViewById<MaterialButtonToggleGroup>(R.id.chipGroupMode).addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            editor.mode = when (id) {
                R.id.chipDraw -> PitchEditorView.Mode.DRAW
                R.id.chipErase -> PitchEditorView.Mode.ERASE
                R.id.chipSelect -> PitchEditorView.Mode.SELECT
                else -> PitchEditorView.Mode.SCROLL
            }
        }
        findViewById<View>(R.id.btnZoomTimeIn).setOnClickListener { editor.zoomTimeBy(1.5f) }
        findViewById<View>(R.id.btnZoomTimeOut).setOnClickListener { editor.zoomTimeBy(1f / 1.5f) }
        findViewById<View>(R.id.btnZoomPitchIn).setOnClickListener { editor.zoomPitchBy(1.4f) }
        findViewById<View>(R.id.btnZoomPitchOut).setOnClickListener { editor.zoomPitchBy(1f / 1.4f) }
        findViewById<View>(R.id.btnFitPitch).setOnClickListener { editor.fitPitch() }
        findViewById<View>(R.id.btnSmooth).setOnClickListener { editor.applySmooth() }
        findViewById<View>(R.id.btnSnap).setOnClickListener { editor.applySnap() }
        findViewById<View>(R.id.btnFlat).setOnClickListener { editor.applyFlatten() }
        findViewById<View>(R.id.btnUp).setOnClickListener { editor.applyShift(1) }
        findViewById<View>(R.id.btnDown).setOnClickListener { editor.applyShift(-1) }
        findViewById<View>(R.id.btnClearSel).setOnClickListener { editor.clearSelection() }
        findViewById<View>(R.id.btnUndo).setOnClickListener { editor.undo() }
        findViewById<View>(R.id.btnReset).setOnClickListener { editor.reset() }
        findViewById<View>(R.id.btnRender).setOnClickListener { renderEdited() }
        btnEditorPlay.setOnClickListener {
            when {
                player != null -> stopPlayback()
                !outFile.exists() -> note(getString(R.string.msg_nothing))
                !outMatchesEditor -> note(getString(R.string.msg_editor_mismatch))
                else -> startPlayback(if (editor.playheadMs >= editor.totalMs - 80) 0 else editor.playheadMs)
            }
        }
        // Menggeser playhead juga memindahkan suara yang sedang diputar.
        editor.onSeek = { ms ->
            try {
                player?.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST)
            } catch (_: IllegalStateException) {}
            updateEditorTime(ms)
        }
    }

    private fun updateEditorTime(ms: Int) {
        fun fmt(t: Int) = "%d:%02d.%d".format(t / 60000, t / 1000 % 60, t / 100 % 10)
        tvEditorTime.text = "${fmt(ms)} / ${fmt(editor.totalMs)}"
    }

    private fun setupPlayer() {
        btnPlay.setOnClickListener { if (player != null) stopPlayback() else startPlayback() }
        // Geser ke samping atau ke bawah untuk menutup pemutar; suara yang jalan ikut berhenti.
        miniPlayer.onDismissed = { stopPlayback() }
        findViewById<View>(R.id.btnSave).setOnClickListener {
            if (outFile.exists()) saveResult.launch("rvc_voice.wav") else note(getString(R.string.msg_nothing))
        }
    }

    /** Ekspresi ditiru lewat tempo, tinggi suara TTS, dan lebar naik-turun nada. */
    private class Expression(val label: String, val rate: Float, val pitch: Float, val range: Float)

    private val expressions = listOf(
        Expression("Netral", 1.0f, 1.0f, 1.0f),
        Expression("Ceria", 1.1f, 1.15f, 1.35f),
        Expression("Sedih", 0.82f, 0.9f, 0.65f),
        Expression("Tegas", 1.12f, 0.92f, 1.2f),
        Expression("Tenang", 0.9f, 0.97f, 0.8f),
        Expression("Antusias", 1.2f, 1.1f, 1.5f)
    )
    private var expression = expressions[0]
    private var accent = Locale("id", "ID")

    private fun setupExpressions() {
        val menu = findViewById<MaterialAutoCompleteTextView>(R.id.ddExpression)
        menu.setSimpleItems(expressions.map { it.label }.toTypedArray())
        menu.setText(expression.label, false)
        menu.setOnItemClickListener { _, _, index, _ -> expression = expressions[index] }
    }

    /** Hanya logat yang didukung mesin TTS di HP ini yang ditampilkan. */
    private fun setupAccents() {
        val engineTts = tts ?: return
        val prefs = getPreferences(MODE_PRIVATE)
        val all = listOf(
            "Indonesia" to "id-ID", "Jawa" to "jv-ID", "Sunda" to "su-ID", "Melayu" to "ms-MY",
            "Inggris (AS)" to "en-US", "Inggris (UK)" to "en-GB", "Inggris (India)" to "en-IN",
            "Jepang" to "ja-JP", "Korea" to "ko-KR", "Mandarin" to "zh-CN", "Arab" to "ar-XA",
            "Spanyol" to "es-ES", "Prancis" to "fr-FR", "Jerman" to "de-DE"
        )
        val available = all.filter {
            engineTts.isLanguageAvailable(Locale.forLanguageTag(it.second)) >= TextToSpeech.LANG_AVAILABLE
        }
        if (available.none { it.second == "id-ID" }) note(getString(R.string.msg_tts_no_indonesian))
        val saved = prefs.getString("accent", "id-ID")
        val selected = available.firstOrNull { it.second == saved } ?: available.firstOrNull() ?: return
        accent = Locale.forLanguageTag(selected.second)
        val menu = findViewById<MaterialAutoCompleteTextView>(R.id.ddAccent)
        menu.setSimpleItems(available.map { it.first }.toTypedArray())
        menu.setText(selected.first, false)
        menu.setOnItemClickListener { _, _, index, _ ->
            val tag = available[index].second
            accent = Locale.forLanguageTag(tag)
            prefs.edit().putString("accent", tag).apply()
        }
    }

    /** Titik dijadikan jeda (koma) agar tidak dibaca "dot". Angka seperti 3.5 atau 1.000 tetap. */
    private fun toSpoken(text: String): String = text
        .replace(Regex("""(?<!\d)\.+|\.+(?!\d)"""), ", ")
        .replace(Regex("""([!?,;:])\s*,"""), "$1")
        .replace(Regex("""[ \t]+"""), " ")
        .trim(' ', ',', '\n')

    /** Melebarkan atau meratakan naik-turun nada di sekitar nada tengahnya. */
    private fun shapePitch(f0: FloatArray, range: Float): FloatArray {
        val voiced = f0.filter { it > 0f }.sorted()
        if (range == 1f || voiced.isEmpty()) return f0
        val median = voiced[voiced.size / 2]
        return FloatArray(f0.size) { if (f0[it] > 0f) median * (f0[it] / median).pow(range) else 0f }
    }

    // ------------------------------------------------------------- models

    /** Pilihan algoritma ekstraksi nada; disimpan di preferensi. */
    private fun setupF0Method() {
        val prefs = getPreferences(MODE_PRIVATE)
        val chips = mapOf(
            F0Method.RMVPE to findViewById<Chip>(R.id.chipF0Rmvpe),
            F0Method.YIN to findViewById<Chip>(R.id.chipF0Yin),
            F0Method.AUTOCORR to findViewById<Chip>(R.id.chipF0Ac)
        )
        val hint = findViewById<TextView>(R.id.tvF0Hint)
        fun apply(m: F0Method) {
            engine.f0Method = m
            hint.setText(when (m) {
                F0Method.RMVPE -> R.string.f0_hint_rmvpe
                F0Method.YIN -> R.string.f0_hint_yin
                F0Method.AUTOCORR -> R.string.f0_hint_ac
            })
            refreshStatus()
        }
        val saved = F0Method.fromName(prefs.getString("f0_method", null))
        chips.getValue(saved).isChecked = true
        apply(saved)
        chips.forEach { (m, chip) ->
            chip.setOnCheckedChangeListener { _, on ->
                if (!on) return@setOnCheckedChangeListener
                prefs.edit().putString("f0_method", m.name).apply()
                apply(m)
            }
        }
    }

    private fun setupModels() {
        store = ModelStore(this)
        findViewById<View>(R.id.btnIndex).setOnClickListener { pickIndex.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnIndexClear).setOnClickListener {
            worker.execute {
                engine.clearIndex()
                currentIndex = null
                runOnUiThread { updateIndexLabel() }
            }
        }
        findViewById<Slider>(R.id.sliderIndex).addOnChangeListener { _, value, _ ->
            engine.indexRate = value
            updateIndexLabel()
        }
        findViewById<Slider>(R.id.sliderProtect).addOnChangeListener { _, value, _ ->
            engine.protect = value
            updateIndexLabel()
        }
        updateIndexLabel()
        setupF0Method()
        findViewById<View>(R.id.btnSaveModel).setOnClickListener { saveModel() }
        refreshModels()
        store.lastUsed?.let { useModel(it) }
    }

    private fun saveModel() {
        val name = findViewById<EditText>(R.id.etModelName).text.toString().trim()
        if (name.isEmpty()) return note(getString(R.string.model_need_name))
        val sr = modelSr().toString()
        val rate = findViewById<Slider>(R.id.sliderIndex).value
        val protectV = findViewById<Slider>(R.id.sliderProtect).value
        busy(true)
        worker.execute {
            try {
                val files = current.filterNotNull()
                if (files.size < 3) {
                    runOnUiThread { note(getString(R.string.msg_need_models)) }
                } else {
                    val saved = store.save(name, files, sr, currentIndex, rate, protectV)
                    saved.files.forEachIndexed { i, f -> current[i] = f }
                    currentIndex = saved.index
                    runOnUiThread { refreshModels(); note(getString(R.string.model_saved, name)) }
                }
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    private fun useModel(name: String) {
        busy(true)
        worker.execute {
            try {
                val profile = store.get(name) ?: return@execute
                val loaders = listOf(engine::loadSynth, engine::loadHubert, engine::loadRmvpe)
                profile.files.forEachIndexed { i, f ->
                    if (current[i] != f) {
                        loaders[i](f)
                        current[i] = f
                    }
                }
                if (currentIndex != profile.index) {
                    engine.clearIndex()
                    currentIndex = null
                    profile.index?.let { engine.loadIndex(it); currentIndex = it }
                }
                store.lastUsed = name
                runOnUiThread {
                    etSr.setText(profile.sampleRate)
                    findViewById<Slider>(R.id.sliderIndex).value = profile.indexRate
                    findViewById<Slider>(R.id.sliderProtect).value = profile.protect.coerceIn(0f, 0.5f)
                    updateIndexLabel()
                    refreshStatus()
                    refreshModels()
                    note(getString(R.string.model_active, name))
                }
            } catch (e: Throwable) {
                runOnUiThread { refreshStatus(); note(getString(R.string.msg_load_failed, name, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    private fun refreshHistory() {
        val stack = findViewById<HistoryStackView>(R.id.historyStack)
        val empty = findViewById<TextView>(R.id.historyEmpty)
        val files = history.files()
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        stack.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
        val time = SimpleDateFormat("d MMM HH:mm", Locale("id", "ID"))
        stack.submit(files.map { file ->
            HistoryStackView.Item(
                title = time.format(Date(file.nameWithoutExtension.toLong())),
                subtitle = history.label(file),
                onPlay = { playHistory(file) },
                onDelete = { history.delete(file); refreshHistory() }
            )
        })
    }

    /** Menjadikan audio lama sebagai hasil aktif, jadi bisa diputar dan disimpan. */
    private fun playHistory(file: File) {
        stopPlayback()
        worker.execute {
            try {
                file.copyTo(outFile, overwrite = true)
                val pcm = AudioUtils.readWav(outFile)
                val peaks = computePeaks(pcm.samples, 96)
                val seconds = pcm.samples.size / pcm.sampleRate
                runOnUiThread {
                    outMatchesEditor = false
                    showMiniPlayer()
                    resultWave.setPeaks(peaks)
                    tvResultInfo.text = "%d:%02d".format(seconds / 60, seconds % 60)
                    startPlayback()
                }
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
            }
        }
    }

    private fun updateIndexLabel() {
        val state = if (currentIndex != null) "aktif" else "tidak dipakai"
        findViewById<TextView>(R.id.tvIndex).text =
            "Index (opsional): $state, rate %.2f".format(engine.indexRate)
        findViewById<TextView>(R.id.tvProtect).text = if (engine.protect >= 0.5f)
            "Protect (konsonan/napas): mati"
        else "Protect (konsonan/napas): %.2f".format(engine.protect)
    }

    private fun refreshModels() {
        val list = findViewById<LinearLayout>(R.id.modelList)
        list.removeAllViews()
        val names = store.names()
        if (names.isEmpty()) {
            list.addView(TextView(this).apply { setText(R.string.library_empty) })
            return
        }
        val outlined = com.google.android.material.R.attr.materialButtonOutlinedStyle
        for (name in names) {
            val row = LinearLayout(this)
            val use = MaterialButton(this, null, outlined).apply {
                isAllCaps = false
                text = if (name == store.lastUsed) "✓ $name" else name
                setOnClickListener { useModel(name) }
            }
            val remove = MaterialButton(this, null, outlined).apply {
                setText(R.string.model_delete)
                setOnClickListener { confirmDelete(name) }
            }
            row.addView(use, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(remove, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (8 * resources.displayMetrics.density).toInt() })
            list.addView(row)
        }
    }

    private fun confirmDelete(name: String) {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.model_delete_ask, name))
            .setNegativeButton(R.string.model_cancel, null)
            .setPositiveButton(R.string.model_delete) { _, _ ->
                worker.execute {
                    store.delete(name, current.toList() + currentIndex)
                    runOnUiThread { refreshModels() }
                }
            }
            .show()
    }

    private fun setupOrientation() {
        fun page(id: Int) = findViewById<ScrollView>(id)
        // Urutan harus sama dengan menu: Beranda, TTS, Rekam, Editor.
        splitPages = listOf(
            SplitPage(page(R.id.pageHome), left = setOf(0, 1, 2)),
            SplitPage(page(R.id.pageTts), left = setOf(0, 1, 2)),
            SplitPage(page(R.id.pageRecord), left = setOf(0, 1, 2)),
            SplitPage(page(R.id.pageEditor), left = setOf(2, 3, 4), leftWeight = 1.6f, fill = 2),
            SplitPage(page(R.id.pageModels), left = setOf(0, 1, 2))
        )
        pages = splitPages.map { it.host }
        // Cegah keyboard layar penuh saat mengetik di landscape.
        etText.imeOptions = etText.imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        applyOrientation(resources.configuration)
        unclip(root)
    }

    private fun applyOrientation(config: Configuration) {
        val landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        splitPages.forEach { it.apply(landscape) }
        unclip(root)
        bottomNav.setCompact(landscape)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation(newConfig)
    }

    // ------------------------------------------------------- swipe antar tab

    private val tabIds = listOf(R.id.nav_home, R.id.nav_tts, R.id.nav_record, R.id.nav_editor, R.id.nav_models)
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeOk = false

    /**
     * Geser horizontal di area kosong pindah tab (kiri = berikutnya, kanan = sebelumnya).
     * Hanya mengamati sentuhan, tidak mengambilnya. Gesture yang dimulai di slider, kolom teks, area
     * gulir horizontal (editor pitch), mini player, atau bilah navigasi tidak dihitung.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.rawX; swipeDownY = ev.rawY
                swipeOk = !hitsSwipeBlocker(root, ev.rawX, ev.rawY)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> swipeOk = false
        }
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP && swipeOk) {
            swipeOk = false
            val dx = ev.rawX - swipeDownX
            val dy = ev.rawY - swipeDownY
            if (abs(dx) > 72f * resources.displayMetrics.density && abs(dx) > abs(dy) * 2f) {
                val next = tabIds.indexOf(bottomNav.selectedItemId) + if (dx < 0) 1 else -1
                if (next in tabIds.indices) bottomNav.selectedItemId = tabIds[next]
            }
        }
        return handled
    }

    private fun hitsSwipeBlocker(v: View, x: Float, y: Float): Boolean {
        if (v.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        if (x < loc[0] || x > loc[0] + v.width || y < loc[1] || y > loc[1] + v.height) return false
        if (v is HorizontalScrollView || v is Slider || v is EditText || v is SwipeDismissCard ||
            v is BottomNavigationView || v is PitchEditorView) return true
        if (v is ViewGroup) for (i in 0 until v.childCount) {
            if (hitsSwipeBlocker(v.getChildAt(i), x, y)) return true
        }
        return false
    }

    // ---------------------------------------------------------- navigation

    private fun goTo(itemId: Int) { bottomNav.selectedItemId = itemId }

    private fun showPage(index: Int) {
        currentFocus?.let {
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0)
        }
        pages.forEachIndexed { i, v ->
            if (i == index) {
                if (v.visibility != View.VISIBLE) {
                    v.alpha = 0f
                    v.visibility = View.VISIBLE
                    v.animate().alpha(1f).setDuration(180).start()
                }
            } else {
                v.animate().cancel()
                v.alpha = 1f
                v.visibility = View.GONE
            }
        }
    }

    // --------------------------------------------------------------- state

    private fun refreshStatus() {
        fun set(tv: TextView, loaded: Boolean) {
            tv.text = getString(if (loaded) R.string.state_loaded else R.string.state_not_loaded)
            tv.setTextColor(
                ContextCompat.getColor(this, if (loaded) R.color.on_success_container else R.color.on_surface_variant)
            )
        }
        set(tvModelState, engine.hasSynth)
        set(tvHubertState, engine.hasHubert)
        set(tvRmvpeState, engine.hasRmvpe)
        val ok = engine.ready
        tvReady.text = getString(if (ok) R.string.ready_yes else R.string.ready_no)
        tvReady.setTextColor(
            ContextCompat.getColor(this, if (ok) R.color.on_success_container else R.color.on_secondary_container)
        )
        tvReady.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (ok) R.color.success_container else R.color.secondary_container)
        )
    }

    private fun busy(on: Boolean) = runOnUiThread {
        busyCount = max(0, busyCount + if (on) 1 else -1)
        island.setBusy(busyCount > 0)
    }

    /** Toast singkat di Dynamic Island. Bisa dipanggil dari thread mana pun. */
    private fun note(s: String) = runOnUiThread { island.toast(s) }

    /** Keterangan tahap proses; tampil di island selama proses berjalan, lalu hilang sendiri. */
    private fun status(s: String) = runOnUiThread { island.setProgressLabel(s) }

    /** Pemutar muncul dari bawah dengan pantulan. */
    private fun showMiniPlayer() {
        if (miniPlayer.visibility == View.VISIBLE) return
        miniPlayer.animate().cancel()
        miniPlayer.translationX = 0f
        miniPlayer.alpha = 0f
        miniPlayer.translationY = 96 * resources.displayMetrics.density
        miniPlayer.visibility = View.VISIBLE
        miniPlayer.animate().alpha(1f).setStartDelay(0).setDuration(160)
            .setInterpolator(DecelerateInterpolator()).start()
        SpringAnimation(miniPlayer, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            getSpring().setDampingRatio(0.55f).setStiffness(SpringForce.STIFFNESS_LOW + 100f)
            start()
        }
    }

    private fun requireModels(): Boolean {
        if (engine.ready) return true
        note(getString(R.string.msg_need_models))
        goTo(R.id.nav_models)
        return false
    }

    // --------------------------------------------------------------- pitch

    private fun bindPitch(self: Slider, other: Slider) {
        self.addOnChangeListener { _, v, _ ->
            if (syncingPitch) return@addOnChangeListener
            syncingPitch = true
            if (other.value != v) other.value = v
            syncingPitch = false
            updatePitchLabels()
        }
    }

    private fun updatePitchLabels() {
        val v = sliderTts.value.toInt()
        val s = getString(R.string.pitch_value, if (v > 0) "+$v" else "$v")
        tvPitchTts.text = s
        tvPitchRec.text = s
    }

    private fun pitchShift() = sliderTts.value.toInt()
    private fun modelSr() = etSr.text.toString().toIntOrNull() ?: 48000

    // -------------------------------------------------------------- models

    private fun importModel(uri: Uri, name: String, slot: Int, loader: (File) -> Unit) {
        status(getString(R.string.msg_loading, name))
        busy(true)
        worker.execute {
            try {
                // Muat dari berkas sementara dulu agar file rusak tidak menimpa yang lama.
                val temp = File(filesDir, "$name.tmp")
                val dest = File(filesDir, name)
                try {
                    contentResolver.openInputStream(uri)!!.use { i ->
                        temp.outputStream().use { o -> i.copyTo(o) }
                    }
                    loader(temp)
                    check(temp.renameTo(dest)) { "Gagal menyimpan $name" }
                    if (slot < 0) currentIndex = dest else current[slot] = dest
                    // Model RVC baru: index lama belum tentu cocok.
                    if (slot == 0) { engine.clearIndex(); currentIndex = null }
                    runOnUiThread { updateIndexLabel() }
                } finally {
                    temp.delete()
                }
                runOnUiThread { refreshStatus(); note(getString(R.string.msg_loaded, name)) }
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_load_failed, name, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    // ----------------------------------------------------------- recording

    private fun startRecording() {
        if (!requireModels()) return
        stopPlayback()
        waveLive.clear()
        recorder.start(switchHw.isChecked)
        recording = true
        paused = false
        pausedTotalMs = 0L
        recordStartMs = SystemClock.elapsedRealtime()
        tvTimer.text = "00:00"
        updateRecordUi()
        ui.post(timerTick)
    }

    /** Jeda atau lanjutkan rekaman; waktu saat dijeda tidak dihitung dan suaranya tidak disimpan. */
    private fun togglePause() {
        if (!recording) return
        paused = !paused
        recorder.paused = paused
        val now = SystemClock.elapsedRealtime()
        if (paused) {
            pauseStartMs = now
            waveLive.clear()
            ripple.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
        } else {
            pausedTotalMs += now - pauseStartMs
        }
        updateRecordUi()
    }

    /** Menyelaraskan tombol, label, titik status, dan gelombang dengan keadaan rekaman. */
    private fun updateRecordUi() {
        val dotColor: Int
        when {
            !recording -> {
                fabRecord.setImageResource(R.drawable.ic_mic)
                tvRecState.setText(R.string.rec_idle)
                tvRecMainLabel.setText(R.string.rec_label_start)
                dotColor = ContextCompat.getColor(this, R.color.outline)
            }
            paused -> {
                fabRecord.setImageResource(R.drawable.ic_mic)
                tvRecState.setText(R.string.rec_paused)
                tvRecMainLabel.setText(R.string.rec_label_resume)
                dotColor = ContextCompat.getColor(this, R.color.secondary)
            }
            else -> {
                fabRecord.setImageResource(R.drawable.ic_pause)
                tvRecState.setText(R.string.rec_active)
                tvRecMainLabel.setText(R.string.rec_label_pause)
                dotColor = ContextCompat.getColor(this, R.color.error)
            }
        }
        recDot.backgroundTintList = android.content.res.ColorStateList.valueOf(dotColor)
        btnRecStop.isEnabled = recording
        btnRecStop.alpha = if (recording) 1f else 0.4f
        recDotAnim?.cancel()
        recDot.alpha = 1f
        if (recording && !paused) {
            recDotAnim = android.animation.ObjectAnimator.ofFloat(recDot, View.ALPHA, 1f, 0.25f).apply {
                duration = 700
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
        }
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        paused = false
        recorder.paused = false
        ui.removeCallbacks(timerTick)
        updateRecordUi()
        ripple.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
        val audio = recorder.stop()
        waveLive.clear()
        lastRaw = audio
        cleanAndProcess(audio)
    }

    private fun convertWavUri(uri: Uri) {
        if (!requireModels()) return
        val fx = currentFx()
        status(getString(R.string.msg_cleaning))
        busy(true)
        worker.execute {
            try {
                val tmp = File(cacheDir, "input.wav")
                contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val pcm = AudioUtils.readWav(tmp)
                val raw = AudioUtils.resample(pcm.samples, pcm.sampleRate, 16000)
                lastRaw = raw
                process(AudioFx.apply(raw, fx))
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    // ------------------------------------------------------- text to speech

    private fun speak() {
        val text = etText.text.toString().trim()
        if (text.isEmpty()) return note(getString(R.string.msg_empty_text))
        if (!ttsReady) return note(getString(R.string.msg_tts_not_ready))
        if (!requireModels()) return
        status(getString(R.string.msg_tts_gen))
        busy(true)
        val ttsFile = File(cacheDir, "tts.wav")
        val style = expression
        tts?.setLanguage(accent)
        tts?.setSpeechRate(style.rate)
        tts?.setPitch(style.pitch)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                runOnUiThread { note(getString(R.string.msg_tts_failed)) }
                busy(false)
            }
            override fun onDone(id: String?) {
                worker.execute {
                    try {
                        val pcm = AudioUtils.readWav(ttsFile)
                        process(AudioUtils.resample(pcm.samples, pcm.sampleRate, 16000), style.range, text)
                    } catch (e: Throwable) {
                        runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
                    } finally {
                        busy(false)
                    }
                }
            }
        })
        tts?.synthesizeToFile(toSpoken(text), Bundle(), ttsFile, "rvc_tts")
    }

    // ----------------------------------------------------------- conversion

    /** Analyses 16 kHz mono audio, loads its pitch into the editor, renders and plays. */
    private fun process(audio16k: FloatArray, range: Float = 1f, label: String = "Rekaman / file") {
        if (!engine.ready) {
            runOnUiThread { requireModels() }
            return
        }
        if (audio16k.size < 16000 / 4) {
            runOnUiThread { note(getString(R.string.msg_too_short)) }
            return
        }
        status(getString(R.string.msg_analysing, audio16k.size / 16000f))
        busy(true)
        worker.execute {
            try {
                val a = engine.analyze(audio16k) { i, n ->
                    if (n > 1) status(getString(R.string.msg_chunk_analyse, i, n))
                }
                lastAnalysis = a
                sourceLabel = label
                val curve = shapePitch(a.f0, range)
                runOnUiThread { editor.setCurve(curve); updateEditorTime(0) }
                render(a, curve, 0)
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    private fun renderEdited() {
        val a = lastAnalysis ?: return note(getString(R.string.msg_convert_first))
        val curve = editor.getCurve()
        val resumeAt = editor.playheadMs
        status(getString(R.string.msg_render_edit))
        busy(true)
        worker.execute {
            try {
                render(a, curve, resumeAt)
            } catch (e: Throwable) {
                runOnUiThread { note(getString(R.string.msg_error, e.message ?: "")) }
            } finally {
                busy(false)
            }
        }
    }

    /** @param playFromMs posisi awal pemutaran hasil; setelah edit, lanjut dari penanda editor. */
    private fun render(a: RvcEngine.Analysis, curve: FloatArray, playFromMs: Int) {
        val t0 = System.currentTimeMillis()
        val sr = modelSr()
        val out = engine.synthesize(a, curve, pitchShift()) { i, n ->
            if (n > 1) status(getString(R.string.msg_chunk_synth, i, n))
        }
        AudioFx.limitPeak(out)
        AudioUtils.writeWav(outFile, out, sr)
        history.add(outFile, sourceLabel)
        val dt = (System.currentTimeMillis() - t0) / 1000f
        val peaks = computePeaks(out, 96)
        val framePeaks = computePeaks(out, curve.size)
        val seconds = (out.size / sr.toFloat()).toInt()
        runOnUiThread {
            note(getString(R.string.msg_rendered, dt))
            showMiniPlayer()
            resultWave.setPeaks(peaks)
            tvResultInfo.text = if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
            else "%d:%02d".format(seconds / 60, seconds % 60)
            editor.setWave(framePeaks)
            outMatchesEditor = true
            refreshHistory()
            startPlayback(if (playFromMs >= editor.totalMs - 80) 0 else playFromMs)
        }
    }

    private fun computePeaks(x: FloatArray, count: Int): FloatArray {
        val out = FloatArray(count)
        if (x.isEmpty()) return out
        val step = x.size.toFloat() / count
        var top = 1e-6f
        for (i in 0 until count) {
            val from = (i * step).toInt()
            val to = min(x.size, max(from + 1, ((i + 1) * step).toInt()))
            var m = 0f
            for (j in from until to) m = max(m, abs(x[j]))
            out[i] = m
            top = max(top, m)
        }
        for (i in 0 until count) out[i] = sqrt(out[i] / top)
        return out
    }

    // ------------------------------------------------------------- playback

    private fun startPlayback(fromMs: Int = 0) {
        if (!outFile.exists()) return note(getString(R.string.msg_nothing))
        stopPlayback()
        try {
            player = MediaPlayer().apply {
                setDataSource(outFile.absolutePath)
                setOnCompletionListener {
                    stopPlayback()
                    if (outMatchesEditor) { editor.setPlayhead(0); updateEditorTime(0) }
                }
                prepare()
                if (fromMs > 0 && fromMs < duration - 50) seekTo(fromMs.toLong(), MediaPlayer.SEEK_CLOSEST)
                start()
            }
            setPlayIcons(true)
            if (outMatchesEditor) editor.revealPlayhead()
            ui.post(playTick)
        } catch (e: Throwable) {
            player?.release()
            player = null
            note(getString(R.string.msg_error, e.message ?: ""))
        }
    }

    private fun stopPlayback() {
        ui.removeCallbacks(playTick)
        player?.release()
        player = null
        setPlayIcons(false)
        resultWave.progress = 0f
    }

    private fun setPlayIcons(playing: Boolean) {
        val icon = if (playing) R.drawable.ic_stop else R.drawable.ic_play
        btnPlay.setIconResource(icon)
        btnEditorPlay.setIconResource(icon)
    }

    override fun onStop() {
        super.onStop()
        if (recording) stopRecording()
        stopPlayback()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        tts?.shutdown()
        player?.release()
        engine.close()
        worker.shutdown()
    }

}
