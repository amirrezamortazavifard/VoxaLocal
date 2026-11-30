package com.voxlocal.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.voxlocal.android.asr.AsrEngine
import com.voxlocal.android.audio.AudioDecoder
import com.voxlocal.android.data.HistoryDbHelper
import com.voxlocal.android.data.TranscriptEntry
import com.voxlocal.android.databinding.ActivityMainBinding
import com.voxlocal.android.network.AppUpdateInfo
import com.voxlocal.android.network.ExecutionMode
import com.voxlocal.android.network.GeminiClient
import com.voxlocal.android.network.GeminiPreset
import com.voxlocal.android.network.GitHubUpdater
import com.voxlocal.android.network.ModelRepository
import com.voxlocal.android.network.RemoteModelItem
import com.voxlocal.android.util.PersianTypography
import com.voxlocal.android.util.SrtFormatter
import com.voxlocal.android.util.WordTiming
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var historyDb: HistoryDbHelper
    private val executor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var uiLang = "fa"
    private var activeTab = 0
    private var execMode = ExecutionMode.OFFLINE
    private var beamWidth = 4 // Default accurate re-decode
    private val isRecording = AtomicBoolean(false)
    private val isFileTranscribing = AtomicBoolean(false)
    private var recordingStartMs = 0L
    private var rawBeforeRefine: String? = null
    private var selectedAudioUri: Uri? = null
    private var pendingUpdate: AppUpdateInfo? = null
    private var modelsReady = false

    private var filePlainText = ""
    private var fileSrtText = ""
    private var fileViewMode = 0 // 0=text, 1=srt
    private var remoteModels: List<RemoteModelItem> = emptyList()

    private val historyItems = mutableListOf<TranscriptEntry>()
    private lateinit var historyAdapter: HistoryAdapter

    private val timerTicker = object : Runnable {
        override fun run() {
            if (isRecording.get()) {
                val secs = ((System.currentTimeMillis() - recordingStartMs) / 1000L).coerceAtLeast(0L)
                binding.tvDictateTimer.text = "%02d:%02d".format(secs / 60, secs % 60)
                mainHandler.postDelayed(this, 500)
            }
        }
    }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startDictation()
            else toast(if (uiLang == "fa") "دسترسی میکروفون لازم است." else "Microphone permission is required.")
        }

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                selectedAudioUri = uri
                binding.tvFileSelected.text = resolveFileName(uri)
                binding.tvFileError.visibility = View.GONE
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        val uiPrefs = getSharedPreferences("voxalocal_ui", MODE_PRIVATE)
        val isDark = uiPrefs.getBoolean("dark_theme", true)
        AppCompatDelegate.setDefaultNightMode(
            if (isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val pkgVersion = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        if (!pkgVersion.isNullOrBlank()) {
            binding.tvVersionBadge.text = "v$pkgVersion"
        }

        historyDb = HistoryDbHelper(this)
        uiLang = uiPrefs.getString("lang", "fa") ?: "fa"
        binding.btnToggleTheme.text = if (isDark) "☀️" else "🌙"
        execMode = GeminiClient.getExecutionMode(this)

        setupSpinners()
        setupHistoryList()
        setupListeners()
        applyLocalization()
        updateModePills()
        selectTab(0)

        executor.execute {
            val ok = AsrEngine.ensureModelsUnpacked(applicationContext)
            if (ok) AsrEngine.getHandle(applicationContext)
            runOnUiThread {
                modelsReady = ok
                refreshEngineStatus()
                refreshOfflineModelsCard()
            }
        }

        checkUpdates(silent = true)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (uri != null) {
                selectedAudioUri = uri
                binding.tvFileSelected.text = resolveFileName(uri)
                selectTab(1)
            }
        }
    }

    private fun setupSpinners() {
        val dictateLangs = arrayOf("FA", "EN", "FA+EN")
        binding.spinnerDictateLang.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, dictateLangs
        )

        val models = arrayOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.5-flash-lite")
        binding.spinnerGeminiModel.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, models
        )
        binding.spinnerGeminiModel.setSelection(models.indexOf(GeminiClient.getModel(this)).coerceAtLeast(0))

        val presets = arrayOf(
            "grammar" to "اصلاح نگارش و نیم‌فاصله (Grammar)",
            "formal" to "لحن رسمی و اداری (Formal)",
            "summarize" to "خلاصه‌سازی بولت‌پوینتی (Summarize)",
            "translate_fa_en" to "ترجمه هوشمند فارسی/انگلیسی (Translate)",
            "custom" to "دستور دلخواه (Custom)"
        )
        binding.spinnerGeminiPreset.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, presets.map { it.second }
        )
        val savedPresetIdx = presets.indexOfFirst { it.first == GeminiClient.getPreset(this).id }.coerceAtLeast(0)
        binding.spinnerGeminiPreset.setSelection(savedPresetIdx)
        binding.etCustomPrompt.setText(GeminiClient.getCustomPrompt(this))
        binding.spinnerGeminiPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                binding.etCustomPrompt.visibility = if (pos == 4) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
    }

    private fun setupHistoryList() {
        historyAdapter = HistoryAdapter(
            items = historyItems,
            onCopy = { entry -> copyToClipboard(entry.text) },
            onDelete = { entry ->
                historyDb.deleteById(entry.id)
                loadHistory(binding.etSearchHistory.text.toString())
            }
        )
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = historyAdapter
        loadHistory()
    }

    private fun setupListeners() {
        binding.btnToggleTheme.setOnClickListener {
            val prefs = getSharedPreferences("voxalocal_ui", MODE_PRIVATE)
            val nextDark = !prefs.getBoolean("dark_theme", true)
            prefs.edit().putBoolean("dark_theme", nextDark).apply()
            AppCompatDelegate.setDefaultNightMode(
                if (nextDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
            recreate()
        }

        binding.btnToggleLang.setOnClickListener {
            uiLang = if (uiLang == "fa") "en" else "fa"
            getSharedPreferences("voxalocal_ui", MODE_PRIVATE).edit().putString("lang", uiLang).apply()
            applyLocalization()
        }

        binding.btnToggleBeam.setOnClickListener {
            beamWidth = if (beamWidth == 4) 1 else 4
            applyLocalization()
        }

        binding.btnModeOffline.setOnClickListener {
            GeminiClient.setExecutionMode(this, ExecutionMode.OFFLINE)
            execMode = ExecutionMode.OFFLINE
            updateModePills()
            refreshEngineStatus()
        }

        binding.btnModeOnline.setOnClickListener {
            val res = GeminiClient.setExecutionMode(this, ExecutionMode.ONLINE)
            if (res.isFailure) {
                toast(if (uiLang == "fa") "ابتدا کلید Gemini API را در تنظیمات ثبت کنید." else "Add a Gemini API key in Settings first.")
                selectTab(3)
            } else {
                execMode = ExecutionMode.ONLINE
                updateModePills()
                refreshEngineStatus()
            }
        }

        binding.navDictate.setOnClickListener { selectTab(0) }
        binding.navFiles.setOnClickListener { selectTab(1) }
        binding.navHistory.setOnClickListener {
            selectTab(2)
            loadHistory(binding.etSearchHistory.text.toString())
        }
        binding.navSettings.setOnClickListener {
            selectTab(3)
            refreshGeminiCard()
            refreshOfflineModelsCard()
            renderModelsExplorer()
        }

        binding.btnMicToggle.setOnClickListener {
            if (isRecording.get()) {
                isRecording.set(false)
            } else {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    startDictation()
                } else {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        binding.btnRefineGemini.setOnClickListener {
            if (rawBeforeRefine != null) {
                binding.etTranscript.setText(rawBeforeRefine)
                rawBeforeRefine = null
                applyLocalization()
                return@setOnClickListener
            }
            val current = binding.etTranscript.text.toString().trim()
            if (current.isEmpty()) return@setOnClickListener
            if (!GeminiClient.hasApiKey(this)) {
                toast(if (uiLang == "fa") "کلید جمنای ثبت نشده است." else "No Gemini API key configured.")
                selectTab(3)
                return@setOnClickListener
            }
            binding.btnRefineGemini.isEnabled = false
            rawBeforeRefine = current
            executor.execute {
                try {
                    val refined = GeminiClient.enhanceText(applicationContext, current)
                    runOnUiThread {
                        binding.etTranscript.setText(refined)
                        binding.btnRefineGemini.isEnabled = true
                        applyLocalization()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        rawBeforeRefine = null
                        binding.btnRefineGemini.isEnabled = true
                        toast(e.message ?: "Gemini error")
                    }
                }
            }
        }

        binding.btnCopyTranscript.setOnClickListener {
            val txt = binding.etTranscript.text.toString().trim()
            if (txt.isNotEmpty()) copyToClipboard(txt)
        }

        binding.btnShareTranscript.setOnClickListener {
            val txt = binding.etTranscript.text.toString().trim()
            if (txt.isNotEmpty()) shareText(txt)
        }

        binding.btnSaveTranscript.setOnClickListener {
            val txt = binding.etTranscript.text.toString().trim()
            if (txt.isNotEmpty()) {
                saveTranscript(txt, if (execMode == ExecutionMode.ONLINE) "Gemini" else "Offline")
                toast(if (uiLang == "fa") "در تاریخچه ذخیره شد." else "Saved to history.")
            }
        }

        binding.btnPickAudioFile.setOnClickListener {
            filePickerLauncher.launch(arrayOf("audio/*", "video/*", "application/ogg"))
        }

        binding.btnStartFileTranscribe.setOnClickListener {
            if (isFileTranscribing.get()) {
                isFileTranscribing.set(false)
                return@setOnClickListener
            }
            val uri = selectedAudioUri
            if (uri == null) {
                toast(if (uiLang == "fa") "ابتدا یک فایل صوتی انتخاب کنید." else "Select an audio file first.")
                return@setOnClickListener
            }
            startFileTranscription(uri)
        }

        binding.btnFileViewText.setOnClickListener {
            fileViewMode = 0
            updateFileResultView()
        }

        binding.btnFileViewSrt.setOnClickListener {
            fileViewMode = 1
            updateFileResultView()
        }

        binding.btnFileCopy.setOnClickListener {
            val txt = binding.etFileResult.text.toString().trim()
            if (txt.isNotEmpty()) copyToClipboard(txt)
        }

        binding.btnFileShare.setOnClickListener {
            val txt = binding.etFileResult.text.toString().trim()
            if (txt.isNotEmpty()) shareText(txt)
        }

        binding.btnFileSave.setOnClickListener {
            val txt = filePlainText.trim().ifEmpty { binding.etFileResult.text.toString().trim() }
            if (txt.isNotEmpty()) {
                saveTranscript(txt, if (execMode == ExecutionMode.ONLINE) "File • Gemini" else "File • Offline")
                toast(if (uiLang == "fa") "در تاریخچه ذخیره شد." else "Saved to history.")
            }
        }

        binding.etSearchHistory.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) = Unit
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                loadHistory(s?.toString().orEmpty())
            }
        })

        binding.btnClearHistory.setOnClickListener {
            historyDb.clearAll()
            loadHistory()
        }

        binding.btnGetGeminiKey.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
        }

        binding.btnSaveGemini.setOnClickListener {
            val model = binding.spinnerGeminiModel.selectedItem.toString()
            val presetIds = arrayOf("grammar", "formal", "summarize", "translate_fa_en", "custom")
            val preset = GeminiPreset.fromId(presetIds[binding.spinnerGeminiPreset.selectedItemPosition])
            val res = GeminiClient.saveSettings(
                this,
                binding.etGeminiKey.text.toString(),
                model,
                preset,
                binding.etCustomPrompt.text.toString()
            )
            if (res.isSuccess) {
                binding.etGeminiKey.setText("")
                refreshGeminiCard()
                toast(if (uiLang == "fa") "تنظیمات Gemini ذخیره شد." else "Gemini settings saved.")
            } else {
                toast(res.exceptionOrNull()?.message ?: "Invalid key")
            }
        }

        binding.btnDeleteGeminiKey.setOnClickListener {
            GeminiClient.deleteApiKey(this)
            execMode = ExecutionMode.OFFLINE
            updateModePills()
            refreshGeminiCard()
            refreshEngineStatus()
            toast(if (uiLang == "fa") "کلید حذف شد و حالت آفلاین فعال شد." else "Key removed; switched to Offline.")
        }

        binding.btnTestGemini.setOnClickListener {
            binding.tvGeminiTestResult.visibility = View.VISIBLE
            binding.tvGeminiTestResult.setTextColor(ContextCompat.getColor(this, R.color.voxa_text_secondary))
            binding.tvGeminiTestResult.text = if (uiLang == "fa") "در حال تست اتصال..." else "Testing connection..."
            val candidate = binding.etGeminiKey.text.toString()
            val model = binding.spinnerGeminiModel.selectedItem.toString()
            executor.execute {
                val res = GeminiClient.testConnection(applicationContext, candidate, model)
                runOnUiThread {
                    binding.tvGeminiTestResult.setTextColor(
                        ContextCompat.getColor(this, if (res.ok) R.color.voxa_emerald else R.color.voxa_rose)
                    )
                    binding.tvGeminiTestResult.text = "${res.latencyMs}ms • ${res.message}"
                }
            }
        }

        binding.btnFetchRemoteModels.setOnClickListener {
            fetchRemoteModelsList()
        }

        binding.btnCheckUpdates.setOnClickListener {
            toast(if (uiLang == "fa") "در حال بررسی نسخه جدید..." else "Checking GitHub Releases...")
            checkUpdates(silent = false)
        }

        binding.btnInstallUpdate.setOnClickListener {
            val upd = pendingUpdate ?: return@setOnClickListener
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(upd.apkUrl)))
        }
    }

    private fun selectedDictateLangSpec(): String = when (binding.spinnerDictateLang.selectedItemPosition) {
        1 -> "en"
        2 -> "fa,en"
        else -> "fa"
    }

    private fun renderLiveStyledTranscript(committed: String, partial: String, langSpec: String) {
        val cNorm = formatOut(committed, langSpec)
        val pNorm = formatOut(partial, langSpec)
        val ssb = SpannableStringBuilder()
        if (cNorm.isNotEmpty()) {
            ssb.append(cNorm)
            ssb.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(this, R.color.voxa_text_primary)),
                0,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (pNorm.isNotEmpty()) {
            if (ssb.isNotEmpty()) ssb.append(' ')
            val start = ssb.length
            ssb.append(pNorm)
            ssb.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(this, R.color.voxa_cyan)),
                start,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.etTranscript.setText(ssb)
        binding.etTranscript.setSelection(ssb.length)
    }

    private fun startDictation() {
        val langSpec = selectedDictateLangSpec()
        val useOnline = execMode == ExecutionMode.ONLINE
        if (!useOnline && !modelsReady) {
            toast(if (uiLang == "fa") "مدل آفلاین هنوز در حال آماده‌سازی است..." else "Offline model is preparing...")
            return
        }

        isRecording.set(true)
        recordingStartMs = System.currentTimeMillis()
        rawBeforeRefine = null
        binding.tvDictateTimer.text = "00:00"
        binding.btnMicToggle.setBackgroundResource(R.drawable.bg_mic_recording)
        binding.glowingWaveView.setRecording(true)
        binding.tvReDecodeBadge.visibility = View.GONE
        binding.etTranscript.setText("")
        mainHandler.post(timerTicker)

        executor.execute {
            val minBuf = AudioRecord.getMinBufferSize(
                AsrEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                AsrEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )

            val sessionHandle = if (!useOnline) AsrEngine.startSession(applicationContext, langSpec, beamWidth) else 0L
            val committed = StringBuilder()
            val onlinePcm = if (useOnline) mutableListOf<Float>() else null

            try {
                recorder.startRecording()
                val shortBuf = ShortArray(1600)
                val floatBuf = FloatArray(1600)
                while (isRecording.get()) {
                    val read = recorder.read(shortBuf, 0, shortBuf.size)
                    if (read <= 0) continue
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = shortBuf[i] / 32768f
                        floatBuf[i] = v
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    runOnUiThread { binding.glowingWaveView.setEnergy(rms * 6.5f) }

                    val slice = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)
                    if (useOnline) {
                        if ((onlinePcm?.size ?: 0) < AsrEngine.SAMPLE_RATE * 180) {
                            for (s in slice) onlinePcm?.add(s)
                        }
                    } else {
                        val json = JSONObject(AsrEngine.pushAudio(sessionHandle, slice))
                        val c = json.optString("commit")
                        val p = json.optString("partial")
                        if (c.isNotEmpty()) {
                            if (committed.isNotEmpty()) committed.append(' ')
                            committed.append(c)
                        }
                        if (c.isNotEmpty() || p.isNotEmpty()) {
                            runOnUiThread {
                                renderLiveStyledTranscript(committed.toString(), p, langSpec)
                                binding.tvReDecodeBadge.visibility = if (p.isNotEmpty()) View.VISIBLE else View.GONE
                                binding.tvReDecodeBadge.text = if (uiLang == "fa") "در حال بازرمزگشایی..." else "Re-decoding..."
                            }
                        }
                    }
                }

                runOnUiThread {
                    binding.glowingWaveView.setRecording(false)
                    binding.tvReDecodeBadge.visibility = View.VISIBLE
                    binding.tvReDecodeBadge.text = if (useOnline) {
                        if (uiLang == "fa") "در حال تبدیل صدا با Gemini..." else "Transcribing with Gemini..."
                    } else {
                        if (uiLang == "fa") "بازرمزگشایی نهایی (Re-decode)..." else "Final Re-decode..."
                    }
                }

                if (useOnline) {
                    val samples = onlinePcm?.toFloatArray() ?: FloatArray(0)
                    if (samples.size >= 3200) {
                        val result = GeminiClient.transcribeAudioPcm(
                            applicationContext, samples, AsrEngine.SAMPLE_RATE, langSpec
                        )
                        val formatted = formatOut(result, langSpec)
                        runOnUiThread { binding.etTranscript.setText(formatted) }
                    }
                } else {
                    val endJson = JSONObject(AsrEngine.finishSession(sessionHandle))
                    val tail = endJson.optString("commit")
                    if (tail.isNotEmpty()) {
                        if (committed.isNotEmpty()) committed.append(' ')
                        committed.append(tail)
                    }
                    val finalTxt = formatOut(committed.toString(), langSpec)
                    runOnUiThread {
                        binding.etTranscript.setText(finalTxt)
                        binding.etTranscript.setTextColor(ContextCompat.getColor(this, R.color.voxa_text_primary))
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { toast(e.message ?: "Recording failed") }
            } finally {
                isRecording.set(false)
                mainHandler.removeCallbacks(timerTicker)
                runCatching { recorder.stop() }
                recorder.release()
                if (sessionHandle != 0L) AsrEngine.freeSession(sessionHandle)
                runOnUiThread {
                    binding.glowingWaveView.setRecording(false)
                    binding.btnMicToggle.setBackgroundResource(R.drawable.bg_mic_idle)
                    binding.tvReDecodeBadge.visibility = View.GONE
                }
            }
        }
    }

    private fun startFileTranscription(uri: Uri) {
        val langSpec = selectedDictateLangSpec()
        val useOnline = execMode == ExecutionMode.ONLINE
        isFileTranscribing.set(true)
        filePlainText = ""
        fileSrtText = ""
        binding.etFileResult.setText("")
        binding.tvFileError.visibility = View.GONE
        binding.fileWaveformBox.visibility = View.VISIBLE
        binding.fileWaveformView.setProgress(0f)
        binding.tvFileProgressPct.text = "0%"
        binding.tvFileProgressLabel.text = if (uiLang == "fa") "در حال استخراج امواج صوتی..." else "Decoding audio waveform..."
        binding.btnStartFileTranscribe.text = if (uiLang == "fa") "توقف" else "Cancel"

        executor.execute {
            var jobHandle = 0L
            try {
                if (useOnline) {
                    val mime = contentResolver.getType(uri) ?: "audio/mpeg"
                    val bytes = contentResolver.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: error("Cannot read selected file.")

                    runOnUiThread {
                        binding.tvFileProgressLabel.text = if (uiLang == "fa") "ارسال به Gemini AI..." else "Transcribing via Gemini..."
                        binding.fileWaveformView.setProgress(0.35f)
                        binding.tvFileProgressPct.text = "35%"
                    }
                    val text = GeminiClient.transcribeAudioFileBytes(applicationContext, bytes, mime, langSpec)
                    filePlainText = formatOut(text, langSpec)
                    fileSrtText = ""
                    runOnUiThread {
                        binding.fileWaveformView.setProgress(1f)
                        binding.tvFileProgressPct.text = "100%"
                        binding.tvFileProgressLabel.text = if (uiLang == "fa") "تکمیل شد" else "Completed"
                        updateFileResultView()
                    }
                } else {
                    val pcm = AudioDecoder.decodeTo16kMono(applicationContext, uri)
                    val peaks = AudioDecoder.computeWaveformPeaks(pcm, 56)
                    runOnUiThread {
                        binding.fileWaveformView.setPeaks(peaks)
                        binding.tvFileProgressLabel.text = if (uiLang == "fa") "در حال رمزگشایی و Re-decode..." else "Transcribing & Re-decoding..."
                    }

                    jobHandle = AsrEngine.startFileTranscription(applicationContext, pcm, langSpec, beamWidth)
                    if (jobHandle == 0L) error("Offline ASR model failed to load.")

                    val allWords = mutableListOf<WordTiming>()
                    while (isFileTranscribing.get()) {
                        val pieceJson = JSONObject(AsrEngine.nextFilePiece(jobHandle))
                        val done = pieceJson.optBoolean("done", true)
                        val progress = pieceJson.optDouble("progress", 0.0).toFloat()
                        val wordsArr = pieceJson.optJSONArray("words")
                        if (wordsArr != null) {
                            for (i in 0 until wordsArr.length()) {
                                val w = wordsArr.getJSONObject(i)
                                allWords.add(
                                    WordTiming(
                                        text = w.optString("text"),
                                        start = w.optDouble("start", 0.0).toFloat(),
                                        end = w.optDouble("end", 0.0).toFloat(),
                                        join = w.optBoolean("join", false)
                                    )
                                )
                            }
                        }
                        val livePlain = formatOut(SrtFormatter.wordsToString(allWords), langSpec)
                        filePlainText = livePlain
                        runOnUiThread {
                            binding.fileWaveformView.setProgress(progress)
                            binding.tvFileProgressPct.text = "${(progress * 100).toInt()}%"
                            if (fileViewMode == 0) {
                                binding.etFileResult.setText(livePlain)
                            }
                        }
                        if (done) break
                    }

                    fileSrtText = SrtFormatter.generateSrt(allWords)
                    runOnUiThread {
                        binding.fileWaveformView.setProgress(1f)
                        binding.tvFileProgressPct.text = "100%"
                        binding.tvFileProgressLabel.text = if (uiLang == "fa") "تکمیل شد" else "Completed"
                        updateFileResultView()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    binding.tvFileError.visibility = View.VISIBLE
                    binding.tvFileError.text = e.message ?: "File transcription failed"
                }
            } finally {
                if (jobHandle != 0L) AsrEngine.freeFileJob(jobHandle)
                isFileTranscribing.set(false)
                runOnUiThread {
                    binding.btnStartFileTranscribe.text = if (uiLang == "fa") "شروع تبدیل" else "Transcribe"
                }
            }
        }
    }

    private fun updateFileResultView() {
        val cyan = ContextCompat.getColor(this, R.color.voxa_cyan)
        val muted = ContextCompat.getColor(this, R.color.voxa_text_secondary)
        if (fileViewMode == 0) {
            binding.btnFileViewText.setBackgroundResource(R.drawable.bg_voxa_input)
            binding.btnFileViewText.setTextColor(cyan)
            binding.btnFileViewSrt.setBackgroundColor(Color.TRANSPARENT)
            binding.btnFileViewSrt.setTextColor(muted)
            binding.etFileResult.setText(filePlainText)
        } else {
            binding.btnFileViewSrt.setBackgroundResource(R.drawable.bg_voxa_input)
            binding.btnFileViewSrt.setTextColor(cyan)
            binding.btnFileViewText.setBackgroundColor(Color.TRANSPARENT)
            binding.btnFileViewText.setTextColor(muted)
            binding.etFileResult.setText(
                fileSrtText.ifBlank { if (uiLang == "fa") "زیرنویس SRT در حالت آفلاین تولید می‌شود." else "SRT is generated in Offline mode." }
            )
        }
    }

    private fun formatOut(raw: String, langSpec: String): String =
        if (langSpec.contains("fa")) PersianTypography.normalize(raw) else raw.trim()

    private fun saveTranscript(text: String, modeLabel: String) {
        val stamp = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date())
        historyDb.insert(
            TranscriptEntry(
                id = UUID.randomUUID().toString(),
                title = "VoxaLocal",
                text = text,
                mode = modeLabel,
                wordCount = text.trim().split(Regex("\\s+")).size,
                createdAt = stamp
            )
        )
        loadHistory(binding.etSearchHistory.text.toString())
    }

    private fun loadHistory(query: String = "") {
        historyItems.clear()
        historyItems.addAll(historyDb.getAll(query))
        historyAdapter.notifyDataSetChanged()
    }

    private fun checkUpdates(silent: Boolean) {
        val currentVer = packageManager.getPackageInfo(packageName, 0).versionName ?: "2.0.0"
        executor.execute {
            val info = GitHubUpdater.checkLatest(currentVer)
            runOnUiThread {
                if (info != null) {
                    pendingUpdate = info
                    binding.updateBanner.visibility = View.VISIBLE
                    binding.tvUpdateBanner.text = if (uiLang == "fa") "نسخه جدید v${info.latestVersion} منتشر شد!" else "VoxaLocal v${info.latestVersion} is available!"
                    binding.btnInstallUpdate.text = if (uiLang == "fa") "دانلود APK" else "Download APK"
                } else if (!silent) {
                    toast(if (uiLang == "fa") "شما از آخرین نسخه استفاده می‌کنید (v$currentVer)" else "Up to date (v$currentVer)")
                }
            }
        }
    }

    private fun selectTab(idx: Int) {
        activeTab = idx
        binding.tabDictate.visibility = if (idx == 0) View.VISIBLE else View.GONE
        binding.tabFiles.visibility = if (idx == 1) View.VISIBLE else View.GONE
        binding.tabHistory.visibility = if (idx == 2) View.VISIBLE else View.GONE
        binding.tabSettings.visibility = if (idx == 3) View.VISIBLE else View.GONE

        val cyan = ContextCompat.getColor(this, R.color.voxa_cyan)
        val muted = ContextCompat.getColor(this, R.color.voxa_text_secondary)
        binding.navDictate.setTextColor(if (idx == 0) cyan else muted)
        binding.navFiles.setTextColor(if (idx == 1) cyan else muted)
        binding.navHistory.setTextColor(if (idx == 2) cyan else muted)
        binding.navSettings.setTextColor(if (idx == 3) cyan else muted)
    }

    private fun updateModePills() {
        val activeBg = ContextCompat.getColor(this, R.color.voxa_surface_elevated)
        val cyan = ContextCompat.getColor(this, R.color.voxa_cyan)
        val emerald = ContextCompat.getColor(this, R.color.voxa_emerald)
        val muted = ContextCompat.getColor(this, R.color.voxa_text_secondary)

        if (execMode == ExecutionMode.OFFLINE) {
            binding.btnModeOffline.setBackgroundColor(activeBg)
            binding.btnModeOffline.setTextColor(emerald)
            binding.btnModeOnline.setBackgroundColor(Color.TRANSPARENT)
            binding.btnModeOnline.setTextColor(muted)
        } else {
            binding.btnModeOnline.setBackgroundColor(activeBg)
            binding.btnModeOnline.setTextColor(cyan)
            binding.btnModeOffline.setBackgroundColor(Color.TRANSPARENT)
            binding.btnModeOffline.setTextColor(muted)
        }
    }

    private fun refreshEngineStatus() {
        binding.tvEngineStatus.text = when {
            execMode == ExecutionMode.ONLINE ->
                if (uiLang == "fa") "آنلاین • Gemini AI" else "Online • Gemini AI"
            modelsReady ->
                if (uiLang == "fa") "آفلاین • TinyASR آماده" else "Offline • TinyASR Ready"
            else ->
                if (uiLang == "fa") "در حال آماده‌سازی مدل..." else "Preparing model..."
        }
    }

    private fun refreshGeminiCard() {
        val masked = GeminiClient.getMaskedApiKey(this)
        if (masked.isNotEmpty()) {
            binding.tvGeminiKeyStatus.setTextColor(ContextCompat.getColor(this, R.color.voxa_emerald))
            binding.tvGeminiKeyStatus.text = if (uiLang == "fa") "کلید ذخیره شده: $masked" else "Saved Key: $masked"
            binding.btnDeleteGeminiKey.visibility = View.VISIBLE
        } else {
            binding.tvGeminiKeyStatus.setTextColor(ContextCompat.getColor(this, R.color.voxa_amber))
            binding.tvGeminiKeyStatus.text = if (uiLang == "fa") "هنوز کلیدی ثبت نشده است" else "No API key configured"
            binding.btnDeleteGeminiKey.visibility = View.GONE
        }
    }

    private fun refreshOfflineModelsCard() {
        val ready = AsrEngine.areModelsUnpacked(this)
        val activeModel = AsrEngine.getActiveModelFilename(this)
        binding.tvOfflineModelsStatus.text = if (uiLang == "fa") {
            if (ready) "مدل فعال آفلاین ($activeModel + Silero VAD v5): نصب و آماده"
            else "در حال استخراج مدل‌های آفلاین..."
        } else {
            if (ready) "Active Offline Model ($activeModel + Silero VAD v5): Ready"
            else "Extracting bundled offline models..."
        }
    }

    private fun fetchRemoteModelsList() {
        val fa = uiLang == "fa"
        binding.btnFetchRemoteModels.isEnabled = false
        binding.tvModelDownloadStatus.visibility = View.VISIBLE
        binding.tvModelDownloadStatus.text = if (fa) "در حال دریافت لیست مدل‌ها از گیت‌هاب..." else "Fetching online models from GitHub..."
        executor.execute {
            try {
                val list = ModelRepository.fetchRemoteModels(applicationContext)
                mainHandler.post {
                    binding.btnFetchRemoteModels.isEnabled = true
                    remoteModels = list
                    binding.tvModelDownloadStatus.visibility = View.GONE
                    renderModelsExplorer()
                }
            } catch (err: Exception) {
                mainHandler.post {
                    binding.btnFetchRemoteModels.isEnabled = true
                    binding.tvModelDownloadStatus.text = if (fa) {
                        "خطا در دریافت لیست مدل‌ها: ${err.message ?: ""}"
                    } else {
                        "Failed to fetch models: ${err.message ?: ""}"
                    }
                    renderModelsExplorer()
                }
            }
        }
    }

    private fun renderModelsExplorer() {
        val fa = uiLang == "fa"
        val container = binding.modelsContainer
        container.removeAllViews()

        val installed = AsrEngine.listInstalledModels(this)
        val activeName = AsrEngine.getActiveModelFilename(this)

        val entries = linkedMapOf<String, Pair<com.voxlocal.android.asr.InstalledModel?, RemoteModelItem?>>()
        for (inst in installed) {
            entries[inst.filename] = inst to null
        }
        for (remote in remoteModels) {
            val existing = entries[remote.cleanName]
            entries[remote.cleanName] = (existing?.first) to remote
        }

        val inflater = android.view.LayoutInflater.from(this)
        for ((cleanName, pair) in entries) {
            val inst = pair.first
            val remote = pair.second
            val row = inflater.inflate(R.layout.item_model, container, false)
            val tvTitle = row.findViewById<android.widget.TextView>(R.id.tvModelTitle)
            val tvMeta = row.findViewById<android.widget.TextView>(R.id.tvModelMeta)
            val btnAction = row.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnModelAction)
            val btnDelete = row.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnModelDelete)

            val langLabel = if (remote != null) {
                if (fa) remote.titleFa else remote.titleEn
            } else {
                if (fa) "مدل آفلاین" else "Offline Model"
            }
            tvTitle.text = "$cleanName — $langLabel"

            if (inst != null) {
                val mb = String.format(java.util.Locale.US, "%.1f MB", inst.sizeBytes / (1024.0 * 1024.0))
                val isActive = inst.isActive || cleanName == activeName
                tvMeta.text = if (fa) {
                    if (isActive) "نصب‌شده • فعال • $mb" else "نصب‌شده • $mb"
                } else {
                    if (isActive) "Installed • Active • $mb" else "Installed • $mb"
                }

                btnAction.text = if (fa) (if (isActive) "فعال" else "فعال‌سازی") else (if (isActive) "Active" else "Activate")
                btnAction.isEnabled = !isActive
                btnAction.setOnClickListener {
                    btnAction.isEnabled = false
                    executor.execute {
                        AsrEngine.setActiveModel(applicationContext, cleanName)
                        mainHandler.post {
                            refreshOfflineModelsCard()
                            renderModelsExplorer()
                            Toast.makeText(
                                this,
                                if (fa) "مدل $cleanName فعال شد" else "Activated $cleanName",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }

                if (installed.size > 1 && !isActive) {
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = if (fa) "حذف" else "Del"
                    btnDelete.setOnClickListener {
                        AsrEngine.deleteInstalledModel(applicationContext, cleanName)
                        refreshOfflineModelsCard()
                        renderModelsExplorer()
                    }
                } else {
                    btnDelete.visibility = View.GONE
                }
            } else if (remote != null) {
                val mb = String.format(java.util.Locale.US, "%.1f MB", remote.sizeBytes / (1024.0 * 1024.0))
                tvMeta.text = if (fa) "آنلاین در گیت‌هاب • $mb" else "Available on GitHub • $mb"
                btnAction.text = if (fa) "دانلود" else "Download"
                btnAction.isEnabled = true
                btnDelete.visibility = View.GONE
                btnAction.setOnClickListener {
                    downloadModel(remote)
                }
            }
            container.addView(row)
        }
    }

    private fun downloadModel(item: RemoteModelItem) {
        val fa = uiLang == "fa"
        binding.modelDownloadProgress.visibility = View.VISIBLE
        binding.modelDownloadProgress.progress = 0
        binding.tvModelDownloadStatus.visibility = View.VISIBLE
        binding.tvModelDownloadStatus.text = if (fa) {
            "در حال دانلود ${item.cleanName}..."
        } else {
            "Downloading ${item.cleanName}..."
        }
        binding.btnFetchRemoteModels.isEnabled = false

        executor.execute {
            try {
                ModelRepository.downloadAndInstall(applicationContext, item) { pct ->
                    mainHandler.post {
                        binding.modelDownloadProgress.progress = pct
                        binding.tvModelDownloadStatus.text = if (fa) {
                            "در حال دانلود ${item.cleanName}... $pct%"
                        } else {
                            "Downloading ${item.cleanName}... $pct%"
                        }
                    }
                }
                mainHandler.post {
                    binding.modelDownloadProgress.visibility = View.GONE
                    binding.btnFetchRemoteModels.isEnabled = true
                    binding.tvModelDownloadStatus.text = if (fa) {
                        "مدل ${item.cleanName} با موفقیت نصب شد"
                    } else {
                        "Installed ${item.cleanName}"
                    }
                    refreshOfflineModelsCard()
                    renderModelsExplorer()
                }
            } catch (err: Exception) {
                mainHandler.post {
                    binding.modelDownloadProgress.visibility = View.GONE
                    binding.btnFetchRemoteModels.isEnabled = true
                    binding.tvModelDownloadStatus.text = if (fa) {
                        "خطا در دانلود مدل: ${err.message ?: ""}"
                    } else {
                        "Download failed: ${err.message ?: ""}"
                    }
                }
            }
        }
    }

    private fun applyLocalization() {
        val fa = uiLang == "fa"
        binding.rootContainer.layoutDirection = if (fa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        binding.btnToggleLang.text = if (fa) "FA" else "EN"
        binding.btnModeOffline.text = if (fa) "آفلاین" else "Offline"

        binding.btnToggleBeam.text = if (beamWidth == 4) {
            if (fa) "دقیق (B4)" else "Accurate"
        } else {
            if (fa) "سریع (B1)" else "Fast"
        }

        binding.navDictate.text = if (fa) "دیکته" else "Dictate"
        binding.navFiles.text = if (fa) "فایل" else "Files"
        binding.navHistory.text = if (fa) "تاریخچه" else "History"
        binding.navSettings.text = if (fa) "تنظیمات" else "Settings"

        binding.etTranscript.hint = if (fa) "دکمه میکروفون را بزنید؛ گفتار شما با موج آبی به‌صورت زنده تبدیل و بازرمزگشایی می‌شود..." else "Tap the mic; your speech streams live with full-context re-decoding..."
        binding.btnRefineGemini.text = if (rawBeforeRefine != null) {
            if (fa) "بازگشت" else "Undo"
        } else {
            if (fa) "پالایش" else "Refine"
        }
        binding.btnCopyTranscript.text = if (fa) "کپی" else "Copy"
        binding.btnShareTranscript.text = if (fa) "اشتراک" else "Share"
        binding.btnSaveTranscript.text = if (fa) "ذخیره" else "Save"

        binding.tvFileTitle.text = if (fa) "رونویسی فایل صوتی (MP3 / OGG / WAV / M4A)" else "Audio File Transcription"
        if (selectedAudioUri == null) {
            binding.tvFileSelected.text = if (fa) "فایلی انتخاب نشده (یا از برنامه دیگر Share کنید)" else "No file selected (or Share from another app)"
        }
        binding.btnPickAudioFile.text = if (fa) "انتخاب فایل" else "Pick Audio"
        if (!isFileTranscribing.get()) {
            binding.btnStartFileTranscribe.text = if (fa) "شروع تبدیل" else "Transcribe"
        }
        binding.btnFileViewText.text = if (fa) "متن کامل" else "Transcript"
        binding.btnFileViewSrt.text = if (fa) "زیرنویس SRT" else "SRT"
        binding.btnFileCopy.text = if (fa) "کپی" else "Copy"
        binding.btnFileShare.text = if (fa) "اشتراک" else "Share"
        binding.btnFileSave.text = if (fa) "ذخیره" else "Save"

        binding.etSearchHistory.hint = if (fa) "جستجو در تاریخچه..." else "Search transcripts..."
        binding.btnClearHistory.text = if (fa) "پاکسازی" else "Clear"

        binding.tvGeminiHeading.text = if (fa) "اتصال Google Gemini API" else "Google Gemini API"
        binding.btnGetGeminiKey.text = if (fa) "دریافت کلید از AI Studio" else "Get Key (AI Studio)"
        binding.btnDeleteGeminiKey.text = if (fa) "حذف کلید" else "Delete"
        binding.btnTestGemini.text = if (fa) "تست اتصال" else "Test Connection"
        binding.btnSaveGemini.text = if (fa) "ذخیره تنظیمات" else "Save Settings"
        binding.etCustomPrompt.hint = if (fa) "دستور سفارشی برای Gemini..." else "Custom Gemini instruction..."
        binding.btnFetchRemoteModels.text = if (fa) "دریافت مدل‌های زبان‌ها از گیت‌هاب" else "Browse Online Language Models"
        binding.btnCheckUpdates.text = if (fa) "بررسی آپدیت از گیت‌هاب" else "Check GitHub Updates"

        refreshEngineStatus()
        refreshGeminiCard()
        refreshOfflineModelsCard()
        renderModelsExplorer()
        updateFileResultView()
    }

    private fun resolveFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return uri.lastPathSegment ?: "audio"
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("VoxaLocal", text))
        toast(if (uiLang == "fa") "کپی شد." else "Copied.")
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "VoxaLocal"))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private class HistoryAdapter(
        private val items: List<TranscriptEntry>,
        private val onCopy: (TranscriptEntry) -> Unit,
        private val onDelete: (TranscriptEntry) -> Unit
    ) : RecyclerView.Adapter<HistoryAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val badge: TextView = v.findViewById(R.id.itemModeBadge)
            val meta: TextView = v.findViewById(R.id.itemMeta)
            val text: TextView = v.findViewById(R.id.itemText)
            val copyBtn: ImageButton = v.findViewById(R.id.btnItemCopy)
            val delBtn: ImageButton = v.findViewById(R.id.btnItemDelete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.badge.text = item.mode
            holder.meta.text = "${item.createdAt} • ${item.wordCount}w"
            holder.text.text = item.text
            holder.copyBtn.setOnClickListener { onCopy(item) }
            holder.delBtn.setOnClickListener { onDelete(item) }
        }
    }
}
