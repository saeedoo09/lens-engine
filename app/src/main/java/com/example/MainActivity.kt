package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.HapticFeedbackConstants
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.data.TrainerDatabase
import com.example.engine.export.DictionaryPatcher
import com.example.engine.export.ExportManager
import com.example.engine.export.GlassBackupExporter
import com.example.engine.io.SafeZipExtractor
import com.example.engine.lens.LexBuilder
import com.example.engine.lens.LexReader
import com.example.engine.lens.ProjectInspector
import com.example.engine.lens.StreamingLexBuilder
import com.example.engine.port.EnginePort
import com.example.engine.port.TrainedLexiconStore
import com.example.engine.processing.ChatImporter
import com.example.engine.processing.ProcessingService
import com.example.engine.processing.SenderScanner
import com.example.engine.train.BackupManager
import com.example.engine.train.QualityCheckEngine
import com.example.engine.train.QualityItem
import com.example.engine.train.QualityReport
import com.example.engine.train.QualityStatus
import com.example.engine.train.TrainingCaps
import com.example.engine.train.TrainingEngine
import com.example.ui.TrainerBridge
import com.example.ui.TrainerStateStore
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity(), TrainerBridge.Callbacks {
    companion object {
        private val trainingRunning = AtomicBoolean(false)
        private val trainingCancelled = AtomicBoolean(false)
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var stateStore: TrainerStateStore
    private lateinit var inspector: ProjectInspector
    private lateinit var database: TrainerDatabase
    private lateinit var chatImporter: ChatImporter
    private lateinit var trainedDir: File
    private lateinit var backupManager: BackupManager

    private val workCancelled = AtomicBoolean(false)
    private var workActive = false
    private var pendingMissingFileName: String? = null
    private var pendingStartProcessingAfterPermission = false
    private var currentResetProcessing = false
    private var pendingExportOverride = false
    private var pendingRetrainAfterProcessing = false

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            evalJs("window.Lens&&window.Lens.back&&window.Lens.back()")
        }
    }

    private val pickEngineZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) handleEngineZip(uri)
    }

    private val pickMissingFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val name = pendingMissingFileName
        pendingMissingFileName = null
        if (uri != null && !name.isNullOrBlank()) handleMissingFile(name, uri)
    }

    private val pickChatsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) handleChatImport(uris)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (pendingStartProcessingAfterPermission) {
            pendingStartProcessingAfterPermission = false
            launchProcessingService(currentResetProcessing)
        }
    }

    private val exportZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        val override = pendingExportOverride
        pendingExportOverride = false
        if (uri != null) handleExportZip(uri, override)
    }

    private val exportGlassBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null) handleExportGlassBackup(uri)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        onBackPressedDispatcher.addCallback(this, backCallback)

        stateStore = TrainerStateStore(this)
        database = TrainerDatabase.get(this)
        inspector = ProjectInspector(
            projectDir = File(filesDir, "engine_project"),
            overridesDir = File(filesDir, "engine_overrides"),
            lexOutDir = File(noBackupFilesDir, "lex"),
            workDir = File(cacheDir, "lex_work")
        )
        chatImporter = ChatImporter(
            chatsDir = File(filesDir, "imported_chats"),
            database = database
        )
        trainedDir = File(filesDir, "trained_output")
        backupManager = BackupManager(
            backupsDir = File(filesDir, "trained_backups"),
            activeDir = trainedDir
        )

        val isDark = resolveIsDark()
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(getColor(if (isDark) R.color.lens_bg_dark else R.color.lens_bg_light))
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(getColor(if (isDark) R.color.lens_bg_dark else R.color.lens_bg_light))
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean = request?.url?.toString()?.startsWith("file:///android_asset/") != true
            }
            addJavascriptInterface(TrainerBridge(this@MainActivity), "Android")
        }

        rootContainer.addView(webView)
        // Apply real WindowInsets to the native wrapper container (WebView ignores its own padding)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        applySystemBarsTheme(isDark)
        setContentView(rootContainer)
        webView.loadUrl("file:///android_asset/lens-trainer.html")

        // Observe live foreground processing service progress
        lifecycleScope.launch {
            ProcessingService.status.collect { st ->
                if (st.active) {
                    pushWork(active = true, pct = st.pct, stage = st.stage, detail = st.detail)
                } else if (st.stage == "done" || st.stage == "cancelled" || st.stage == "error") {
                    refreshDatabaseSummary()
                    pushWork(active = false, pct = st.pct, stage = st.stage, detail = st.detail)
                    if (st.error != null) pushError(st.error)
                    if (st.stage == "done" && pendingRetrainAfterProcessing) {
                        pendingRetrainAfterProcessing = false
                        onStartTraining(dryRun = false)
                    } else if (st.stage == "cancelled" || st.stage == "error") {
                        pendingRetrainAfterProcessing = false
                    }
                }
            }
        }
    }

    override fun onUiReady() {
        lifecycleScope.launch {
            refreshDatabaseSummary()
            pushState()
        }
    }

    override fun onPickEngine() {
        runOnUiThread {
            pickEngineZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed"))
        }
    }

    override fun onPickMissingFile(exactName: String) {
        pendingMissingFileName = exactName
        runOnUiThread {
            pickMissingFileLauncher.launch(arrayOf("*/*"))
        }
    }

    override fun onSelectEdition(edition: String) {
        val projectName = stateStore.projectName ?: return
        if (workActive || ProcessingService.isBusy()) return
        workCancelled.set(false)
        workActive = true
        pushWork(true, 10, "building_lex", edition.uppercase(Locale.US))
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    inspector.switchEdition(
                        projectName = projectName,
                        preferredEdition = edition,
                        isCancelled = { workCancelled.get() },
                        onProgress = { lang, idx, total, sub ->
                            val pct = (((idx + sub) / maxOf(total, 1)) * 95f).toInt().coerceIn(5, 95)
                            pushWork(true, pct, "building_lex", lang.uppercase(Locale.US))
                        }
                    )
                }
                stateStore.saveInspection(report)
                refreshDatabaseSummary()
                pushWork(false, 100, "done", "")
            } catch (_: StreamingLexBuilder.CancelledException) {
                pushWork(false, 0, "cancelled", "")
            } catch (_: ProjectInspector.InvalidEngineException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("lex_build_failed"))
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("lex_build_failed"))
            } finally {
                workActive = false
            }
        }
    }

    override fun onPickChats() {
        runOnUiThread {
            pickChatsLauncher.launch(
                arrayOf(
                    "application/zip",
                    "application/x-zip-compressed",
                    "text/plain",
                    "application/json"
                )
            )
        }
    }

    override fun onRemoveChatFile(fileId: Long) {
        if (ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        lifecycleScope.launch {
            val remaining = withContext(Dispatchers.IO) {
                val dao = database.dao()
                val target = dao.getFileById(fileId)
                if (target != null) {
                    File(target.storedPath).delete()
                    dao.deleteFileById(fileId)
                }
                dao.getAllFiles()
            }
            if (remaining.isEmpty()) {
                withContext(Dispatchers.IO) {
                    database.dao().clearWordCounts()
                    database.dao().clearBigramCounts()
                    database.dao().clearTrigramCounts()
                    database.dao().clearSeenMessages()
                    database.dao().clearHoldout()
                }
                stateStore.clearSenderData()
                refreshDatabaseSummary()
                pushState()
            } else {
                val scan = withContext(Dispatchers.IO) { SenderScanner.scan(remaining) }
                stateStore.saveSenderScan(scan)
                refreshDatabaseSummary()
                pushState()
                startProcessingWithPermission(resetFirst = true)
            }
        }
    }

    override fun onClearImportedData() {
        if (ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        ProcessingService.cancel()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val dao = database.dao()
                dao.clearFiles()
                dao.clearWordCounts()
                dao.clearBigramCounts()
                dao.clearTrigramCounts()
                dao.clearSeenMessages()
                dao.clearHoldout()
                File(filesDir, "imported_chats").deleteRecursively()
            }
            stateStore.clearSenderData()
            stateStore.clearSystemFiltered()
            refreshDatabaseSummary()
            pushState()
        }
    }

    override fun onStartProcessing() {
        startProcessingWithPermission(resetFirst = true)
    }

    override fun onStartTraining(dryRun: Boolean) {
        if (workActive || ProcessingService.isBusy() || !trainingRunning.compareAndSet(false, true)) {
            pushError(localizeError("busy_processing"))
            return
        }
        trainingCancelled.set(false)
        workCancelled.set(false)
        workActive = true
        if (!dryRun) stateStore.clearQualityReport()
        pushWork(true, 5, "training", if (dryRun) "DRY RUN" else "REAL")
        lifecycleScope.launch {
            var committed = false
            try {
                val seedFiles = withContext(Dispatchers.IO) {
                    collectProjectSeedFiles()
                }
                val engine = TrainingEngine(
                    database = database,
                    lexDir = File(noBackupFilesDir, "lex"),
                    projectSeedFiles = seedFiles,
                    activeOutDir = trainedDir,
                    backupManager = backupManager
                )
                val result = withContext(Dispatchers.IO) {
                    engine.run(
                        dryRun = dryRun,
                        isCancelled = { trainingCancelled.get() || workCancelled.get() },
                        onProgress = { pct, detail -> pushWork(true, pct, "training", detail) }
                    )
                }
                if (result.cancelled) {
                    pushWork(false, 0, "cancelled", "")
                } else {
                    if (!result.dryRun) committed = true
                    var qualityReport: QualityReport? = null
                    if (!result.dryRun) {
                        pushWork(true, 96, "quality_check", "Quality check")
                        qualityReport = withContext(Dispatchers.IO) {
                            runCatching {
                                QualityCheckEngine.run(
                                    QualityCheckEngine.Request(
                                        trainedDir = trainedDir,
                                        langs = result.perLang.map { it.lang },
                                        originalSeedLines = result.originalSeedLines,
                                        trainingResult = result,
                                        systemSkippedByFile = stateStore.systemFiltered(),
                                        dictionaryFile = findProjectDictionaryFile(),
                                        generatedAt = result.dateLabel
                                    )
                                )
                            }.getOrElse { t ->
                                QualityReport(
                                    generatedAt = result.dateLabel,
                                    items = listOf(
                                        QualityItem(
                                            id = "quality_engine",
                                            status = QualityStatus.FAIL,
                                            summary = "Quality check crashed before completing: ${t.message ?: t.javaClass.simpleName}",
                                            count = 1,
                                            examples = listOf(t.message ?: t.javaClass.simpleName)
                                        )
                                    )
                                )
                            }
                        }
                        stateStore.saveQualityReport(qualityReport)
                    }
                    stateStore.saveTrainingSummary(
                        dryRun = result.dryRun,
                        wordsAdded = result.wordsAdded,
                        bigramsAdded = result.bigramsAdded,
                        trigramsAdded = result.trigramsAdded,
                        loadMs = result.totalLoadMs,
                        heapDeltaBytes = result.totalHeapDeltaBytes,
                        evalTotal = result.totalEvalAfter.total,
                        beforeTop1Pct = result.totalEvalBefore.top1Rate,
                        beforeTop3Pct = result.totalEvalBefore.top3Rate,
                        afterTop1Pct = result.totalEvalAfter.top1Rate,
                        afterTop3Pct = result.totalEvalAfter.top3Rate,
                        hasBackup = backupManager.latestManifest() != null
                    )
                    refreshDatabaseSummary()
                    pushWork(false, 100, "done", "")
                    val summaryJson = JSONObject().apply {
                        put("dryRun", result.dryRun)
                        put("words", result.wordsAdded)
                        put("bigrams", result.bigramsAdded)
                        put("trigrams", result.trigramsAdded)
                        put("loadMs", result.totalLoadMs)
                        put("heapDeltaBytes", result.totalHeapDeltaBytes)
                        put("hasQuality", qualityReport != null)
                        put("qualityPassed", qualityReport?.allPassed == true)
                    }
                    evalJs("window.Lens&&window.Lens.done($summaryJson)")
                }
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                val errKey = if (committed) "training_saved_ui_error" else "training_failed"
                pushError(localizeError(errKey))
            } finally {
                trainingRunning.set(false)
                workActive = false
            }
        }
    }

    override fun onRetrainFromScratch() {
        if (workActive || ProcessingService.isBusy() || trainingRunning.get()) {
            pushError(localizeError("busy_processing"))
            return
        }
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { database.dao().getAllFiles() }
            if (files.isEmpty()) {
                pushError(localizeError("retrain_no_files"))
                return@launch
            }
            pendingRetrainAfterProcessing = true
            startProcessingWithPermission(resetFirst = true)
        }
    }

    override fun onCancelTraining() {
        trainingCancelled.set(true)
        workCancelled.set(true)
    }

    override fun onCancelWork() {
        trainingCancelled.set(true)
        workCancelled.set(true)
        ProcessingService.cancel()
    }

    override fun onRestoreBackup() {
        if (workActive || ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { backupManager.restoreLatest() }
                stateStore.setHasBackup(backupManager.latestManifest() != null)
                stateStore.clearQualityReport()
                pushState()
                pushError(localizeError("backup_restored"))
            } catch (_: Throwable) {
                pushError(localizeError("backup_missing"))
            }
        }
    }

    override fun onExportEngine() {
        if (workActive || ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        if (!trainedDir.isDirectory || trainedDir.listFiles().isNullOrEmpty()) {
            pushError(localizeError("export_no_training"))
            return
        }
        val report = stateStore.qualityReport()
        if (report == null || !report.allPassed) {
            pushError(localizeError(if (report == null) "quality_blocked_not_run" else "quality_blocked"))
            evalJs("window.Lens&&window.Lens.nav&&window.Lens.nav('quality')")
            return
        }
        pendingExportOverride = false
        runOnUiThread {
            exportZipLauncher.launch("lens-trained-export.zip")
        }
    }

    override fun onExportEngineAnyway() {
        if (workActive || ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        if (!trainedDir.isDirectory || trainedDir.listFiles().isNullOrEmpty()) {
            pushError(localizeError("export_no_training"))
            return
        }
        pendingExportOverride = true
        runOnUiThread {
            exportZipLauncher.launch("lens-trained-export.zip")
        }
    }

    override fun onExportGlassBackup() {
        if (workActive || ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        lifecycleScope.launch {
            val allFiles = withContext(Dispatchers.IO) { database.dao().getAllFiles() }
            if (allFiles.isEmpty()) {
                pushError(localizeError("backup_export_no_chats"))
                return@launch
            }
            val detected = stateStore.buildStateJson().let {
                runCatching { JSONObject(it).optJSONArray("detectedSenders")?.length() ?: 0 }.getOrDefault(0)
            }
            if (detected > 0 && stateStore.getMySendersOrNull() == null) {
                pushError(localizeError("backup_export_pick_sender"))
                return@launch
            }
            runOnUiThread {
                exportGlassBackupLauncher.launch(GlassBackupExporter.FILE_NAME)
            }
        }
    }

    override fun onTryEngine() {
        evalJs("window.Lens&&window.Lens.nav&&window.Lens.nav('try')")
    }

    override fun onTryPredict(lang: String, prefix: String, prev2: String, prev: String) {
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                val safeLang = if (lang == "ar" || lang == "en") lang else "ar"
                val lexFile = File(File(noBackupFilesDir, "lex"), "lex_$safeLang.bin")
                val lex = if (lexFile.isFile) LexReader.map(lexFile) else LexReader(ByteBuffer.wrap(LexBuilder(safeLang).build()))
                val seedFile = collectProjectSeedFiles()[safeLang]?.takeIf { it.isFile }
                val baseSeed = if (seedFile != null) TrainedLexiconStore.loadSeedTsv(safeLang, seedFile) else TrainedLexiconStore.SeedData()
                val beforeOverlay = TrainedLexiconStore(safeLang, seedBigrams = baseSeed.bigrams, seedTrigrams = baseSeed.trigrams, seedWords = baseSeed.words)
                // R4: fall back to original project seed if trained output does not exist for this language yet
                val afterOverlay = if (trainedDir.isDirectory) {
                    TrainedLexiconStore.loadFromDirWithFallback(safeLang, trainedDir, baseSeed)
                } else {
                    beforeOverlay
                }

                val beforePort = EnginePort(safeLang, lex, beforeOverlay)
                val afterPort = EnginePort(safeLang, lex, afterOverlay)
                val beforeList = if (prefix.isBlank()) beforePort.predictions(prev.ifBlank { null }, 3, prev2.ifBlank { null }) else beforePort.candidates(prefix, prev.ifBlank { null }, 3, prev2.ifBlank { null })
                val afterList = if (prefix.isBlank()) afterPort.predictions(prev.ifBlank { null }, 3, prev2.ifBlank { null }) else afterPort.candidates(prefix, prev.ifBlank { null }, 3, prev2.ifBlank { null })
                JSONObject().apply {
                    put("lang", safeLang)
                    put("before", JSONArray(beforeList))
                    put("after", JSONArray(afterList))
                    put("hasTrained", File(trainedDir, "trained_$safeLang.tsv").isFile || File(trainedDir, "seed_$safeLang.tsv").isFile)
                }
            }
            evalJs("window.Lens&&window.Lens.tryResult&&window.Lens.tryResult($payload)")
        }
    }

    override fun onRunEval() {
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                val dao = database.dao()
                val seedFiles = collectProjectSeedFiles()
                val langs = dao.holdoutLangs().ifEmpty { listOf("ar", "en") }

                var bTotal = 0; var b1 = 0; var b3 = 0
                var aTotal = 0; var a1 = 0; var a3 = 0
                var availableTotal = 0
                val perLang = JSONArray()
                for (lang in langs) {
                    // R3: fair per-language holdout sampling (all rows <= 5k, evenly strided > 5k)
                    val (langSamples, langTotal) = TrainingEngine.loadFairHoldoutForLang(dao, lang)
                    availableTotal += langTotal
                    if (langSamples.isEmpty()) continue
                    val lexFile = File(File(noBackupFilesDir, "lex"), "lex_$lang.bin")
                    val lex = if (lexFile.isFile) LexReader.map(lexFile) else LexReader(ByteBuffer.wrap(LexBuilder(lang).build()))
                    val origSeed = seedFiles[lang]?.takeIf { it.isFile }?.let { TrainedLexiconStore.loadSeedTsv(lang, it) } ?: TrainedLexiconStore.SeedData()
                    val before = EnginePort(lang, lex, TrainedLexiconStore(lang, seedBigrams = origSeed.bigrams, seedTrigrams = origSeed.trigrams, seedWords = origSeed.words)).evaluate(langSamples)
                    // R4: fall back to original seed for untrained languages
                    val afterOverlay = if (trainedDir.isDirectory) {
                        TrainedLexiconStore.loadFromDirWithFallback(lang, trainedDir, origSeed)
                    } else {
                        TrainedLexiconStore(lang, seedBigrams = origSeed.bigrams, seedTrigrams = origSeed.trigrams, seedWords = origSeed.words)
                    }
                    val after = EnginePort(lang, lex, afterOverlay).evaluate(langSamples)
                    bTotal += before.total; b1 += before.top1Hits; b3 += before.top3Hits
                    aTotal += after.total; a1 += after.top1Hits; a3 += after.top3Hits
                    if (before.total > 0) {
                        perLang.put(JSONObject().apply {
                            put("lang", lang.uppercase(Locale.US))
                            put("total", before.total)
                            put("available", langTotal)
                            put("beforeTop1", String.format(Locale.US, "%.1f", before.top1Rate))
                            put("beforeTop3", String.format(Locale.US, "%.1f", before.top3Rate))
                            put("afterTop1", String.format(Locale.US, "%.1f", after.top1Rate))
                            put("afterTop3", String.format(Locale.US, "%.1f", after.top3Rate))
                        })
                    }
                }
                val bEval = EnginePort.EvalResult(bTotal, b1, b3)
                val aEval = EnginePort.EvalResult(aTotal, a1, a3)
                JSONObject().apply {
                    put("total", bTotal)
                    put("availableTotal", availableTotal)
                    put("beforeTop1", String.format(Locale.US, "%.1f", bEval.top1Rate))
                    put("beforeTop3", String.format(Locale.US, "%.1f", bEval.top3Rate))
                    put("afterTop1", String.format(Locale.US, "%.1f", aEval.top1Rate))
                    put("afterTop3", String.format(Locale.US, "%.1f", aEval.top3Rate))
                    put("perLang", perLang)
                }
            }
            evalJs("window.Lens&&window.Lens.evalResult&&window.Lens.evalResult($payload)")
        }
    }

    override fun onGetDiff() {
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                val dictFile = findProjectDictionaryFile()
                if (dictFile == null || !dictFile.isFile) {
                    JSONObject().apply {
                        put("found", false)
                        put("unsupported", false)
                        put("diff", "")
                        put("hunks", 0)
                    }
                } else {
                    try {
                        val res = DictionaryPatcher.patch(dictFile.readText(Charsets.UTF_8), strict = true)
                        JSONObject().apply {
                            put("found", true)
                            put("unsupported", false)
                            put("diff", res.unifiedDiff)
                            put("hunks", res.appliedHunks)
                            put("alreadyPatched", res.alreadyPatched)
                        }
                    } catch (e: DictionaryPatcher.UnsupportedDictionaryException) {
                        JSONObject().apply {
                            put("found", true)
                            put("unsupported", true)
                            put("diff", "")
                            put("hunks", e.appliedHunks)
                            put("expectedHunks", e.expectedHunks)
                            put("error", e.message.orEmpty())
                        }
                    }
                }
            }
            evalJs("window.Lens&&window.Lens.diffResult&&window.Lens.diffResult($payload)")
        }
    }

    override fun onSetOption(key: String, value: Boolean) {
        stateStore.setOption(key, value)
    }

    override fun onSetLang(lang: String) {
        stateStore.language = lang
        pushState()
    }

    override fun onSetTheme(theme: String) {
        stateStore.theme = theme
        runOnUiThread {
            val isDark = resolveIsDark()
            val bg = getColor(if (isDark) R.color.lens_bg_dark else R.color.lens_bg_light)
            rootContainer.setBackgroundColor(bg)
            webView.setBackgroundColor(bg)
            applySystemBarsTheme(isDark)
        }
    }

    override fun onSetScreen(screen: String, canGoBack: Boolean) {
        runOnUiThread {
            backCallback.isEnabled = canGoBack
        }
    }

    override fun onHaptic() {
        if (!stateStore.getOption("haptics", true)) return
        runOnUiThread {
            webView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    override fun onScanSenders() {
        if (workActive || ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        workActive = true
        workCancelled.set(false)
        pushWork(true, 10, "scanning_senders", "")
        lifecycleScope.launch {
            try {
                val scan = withContext(Dispatchers.IO) {
                    SenderScanner.scan(database.dao().getAllFiles()) { workCancelled.get() }
                }
                stateStore.saveSenderScan(scan)
                pushWork(false, 100, "done", "")
                pushState()
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("import_failed"))
            } finally {
                workActive = false
            }
        }
    }

    override fun onSetSenderFilter(enabled: Boolean, sendersJson: String, excludedIdsJson: String) {
        val senders = LinkedHashSet<String>()
        runCatching {
            val arr = JSONArray(sendersJson)
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty()) senders += s
            }
        }
        val excludedIds = HashSet<Long>()
        runCatching {
            val arr = JSONArray(excludedIdsJson)
            for (i in 0 until arr.length()) {
                excludedIds += arr.optLong(i)
            }
        }
        stateStore.setSenderFilter(enabled, senders, excludedIds)
        pushState()
    }

    override fun onClearSkippedFiles() {
        stateStore.clearSkippedFiles()
        pushState()
    }

    private fun handleEngineZip(uri: Uri) {
        if (workActive) return
        workCancelled.set(false)
        workActive = true
        val displayName = queryDisplayName(uri) ?: "project.zip"
        val sizeBytes = queryFileSize(uri)

        val lowerName = displayName.lowercase(Locale.US)
        if (lowerName.contains('.') && !lowerName.endsWith(".zip")) {
            workActive = false
            pushError(localizeError("not_zip"))
            return
        }

        pushWork(true, 1, "extracting", displayName)
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        inspector.importProjectZip(
                            input = stream,
                            projectName = displayName,
                            archiveSizeBytes = sizeBytes,
                            preferredEdition = stateStore.selectedEdition,
                            isCancelled = { workCancelled.get() },
                            onProgress = { pct, stage, detail ->
                                pushWork(true, pct, stage, detail)
                            }
                        )
                    } ?: throw ProjectInspector.InvalidEngineException("open_failed", "Could not open file")
                }
                stateStore.saveInspection(report)
                refreshDatabaseSummary()
                pushWork(false, 100, "done", "")
                if (report.errors.isNotEmpty()) {
                    pushError(localizeError("lex_build_failed"))
                }
            } catch (_: StreamingLexBuilder.CancelledException) {
                pushWork(false, 0, "cancelled", "")
            } catch (e: ProjectInspector.InvalidEngineException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError(e.errorCode))
            } catch (_: SafeZipExtractor.ZipSlipException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("zip_slip"))
            } catch (_: SafeZipExtractor.ZipBombException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("zip_bomb"))
            } catch (_: OutOfMemoryError) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("oom"))
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("zip_invalid"))
            } finally {
                workActive = false
            }
        }
    }

    private fun handleMissingFile(exactName: String, uri: Uri) {
        if (workActive || ProcessingService.isBusy()) return
        workCancelled.set(false)
        workActive = true
        val projectName = stateStore.projectName ?: "GlassKeyboard"
        pushWork(true, 15, "building_lex", exactName)
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        inspector.addMissingFileAndRebuild(
                            exactName = exactName,
                            input = stream,
                            projectName = projectName,
                            preferredEdition = stateStore.selectedEdition ?: "v2",
                            isCancelled = { workCancelled.get() },
                            onProgress = { lang, idx, total, sub ->
                                val pct = (20f + ((idx + sub) / maxOf(total, 1)) * 75f).toInt().coerceIn(20, 95)
                                pushWork(true, pct, "building_lex", lang.uppercase(Locale.US))
                            }
                        )
                    } ?: throw ProjectInspector.InvalidEngineException("open_failed", "Could not open file")
                }
                stateStore.saveInspection(report)
                refreshDatabaseSummary()
                pushWork(false, 100, "done", "")
                if (report.errors.isNotEmpty()) {
                    pushError(localizeError("lex_build_failed"))
                }
            } catch (_: StreamingLexBuilder.CancelledException) {
                pushWork(false, 0, "cancelled", "")
            } catch (e: ProjectInspector.InvalidEngineException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError(e.errorCode))
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("add_file_failed"))
            } finally {
                workActive = false
            }
        }
    }

    private fun handleChatImport(uris: List<Uri>) {
        if (workActive) return
        workCancelled.set(false)
        workActive = true
        pushWork(true, 2, "importing_chats", "${uris.size}")
        lifecycleScope.launch {
            try {
                val items = uris.map { uri ->
                    Triple(
                        queryDisplayName(uri) ?: "chat.txt",
                        queryFileSize(uri),
                        { contentResolver.openInputStream(uri) }
                    )
                }
                val summary = withContext(Dispatchers.IO) {
                    chatImporter.importStreams(
                        items = items,
                        isCancelled = { workCancelled.get() },
                        onProgress = { pct, detail -> pushWork(true, pct, "importing_chats", detail) }
                    )
                }
                stateStore.saveSkippedFiles(summary.skippedFiles)
                if (summary.addedFiles.isNotEmpty() && !workCancelled.get()) {
                    pushWork(true, 92, "scanning_senders", "")
                    val allFiles = withContext(Dispatchers.IO) { database.dao().getAllFiles() }
                    val scan = withContext(Dispatchers.IO) {
                        SenderScanner.scan(allFiles) { workCancelled.get() }
                    }
                    stateStore.saveSenderScan(scan)
                }
                refreshDatabaseSummary()
                if (workCancelled.get()) {
                    pushWork(false, 0, "cancelled", "")
                } else {
                    pushWork(false, 100, "done", "")
                    if (summary.skippedInvalid > 0 && summary.addedFiles.isEmpty()) {
                        pushError(localizeError("invalid_chat_files"))
                    } else if (summary.addedFiles.isNotEmpty()) {
                        startProcessingWithPermission(resetFirst = false)
                    }
                }
            } catch (e: ChatImporter.ImportValidationException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError(e.code))
            } catch (_: SafeZipExtractor.ZipSlipException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("zip_slip"))
            } catch (_: SafeZipExtractor.ZipBombException) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("chat_limit"))
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("import_failed"))
            } finally {
                workActive = false
            }
        }
    }

    private fun startProcessingWithPermission(resetFirst: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingStartProcessingAfterPermission = true
                currentResetProcessing = resetFirst
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchProcessingService(resetFirst)
    }

    private fun launchProcessingService(resetFirst: Boolean) {
        ProcessingService.start(this, resetFirst)
    }

    private suspend fun refreshDatabaseSummary() = withContext(Dispatchers.IO) {
        val dao = database.dao()
        val files = dao.getAllFiles()
        val messages = dao.totalMessages()
        val duplicates = dao.totalDuplicates()
        val extractedWords = dao.totalExtractedWords()
        val extractedPairs = dao.totalExtractedPairs()
        val holdoutCount = dao.countHoldout()
        val activeLangs = dao.activeLangs()
        val history = dao.getHistory()

        val lexDir = File(noBackupFilesDir, "lex")
        var totalNewWords = 0
        var totalOldWords = 0
        var hasLexForComparison = false
        var totalNewBigrams = 0
        var totalNewTrigrams = 0
        var arTotal = 0
        var enTotal = 0

        val chatLangs = JSONArray()
        for (lang in activeLangs) {
            val uWords = dao.countUniqueWords(lang)
            val sWords = dao.sumWords(lang)
            val eligibleWords = dao.countEligibleTrainedWords(lang)
            val uBigrams = dao.countUniqueBigrams(lang)
            val eligibleBigrams = dao.countEligibleBigrams(lang).coerceAtMost(TrainingCaps.MAX_BIGRAMS)
            val uTrigrams = dao.countUniqueTrigrams(lang)
            val eligibleTrigrams = dao.countEligibleTrigrams(lang).coerceAtMost(TrainingCaps.MAX_TRIGRAMS)

            totalNewBigrams += eligibleBigrams
            totalNewTrigrams += eligibleTrigrams
            if (lang == "ar") arTotal += sWords
            if (lang == "en") enTotal += sWords

            val lexFile = File(lexDir, "lex_$lang.bin")
            if (lexFile.isFile) {
                hasLexForComparison = true
                runCatching {
                    val reader = LexReader.map(lexFile)
                    val sample = dao.sampleEligibleWords(
                        lang = lang,
                        minCount = TrainingCaps.MIN_WORD_COUNT,
                        limit = TrainingCaps.MAX_TRAINED_WORDS
                    )
                    var existing = 0
                    var novel = 0
                    for (w in sample) {
                        if (reader.exact(w.lowercase(Locale.US)) >= 0) existing++ else novel++
                    }
                    totalOldWords += existing
                    totalNewWords += novel
                }
            } else {
                totalNewWords += eligibleWords.coerceAtMost(TrainingCaps.MAX_TRAINED_WORDS)
            }

            chatLangs.put(JSONObject().apply {
                put("code", lang)
                put("name", lang.uppercase(Locale.US))
                put("words", uWords)
                put("pairs", uBigrams)
                put("triples", uTrigrams)
                put("eligibleWords", eligibleWords)
                put("eligibleBigrams", eligibleBigrams)
                put("eligibleTrigrams", eligibleTrigrams)
            })
        }

        val sumBoth = arTotal + enTotal
        val arPct = if (sumBoth > 0) ((arTotal * 100.0) / sumBoth).toInt() else null
        val enPct = if (arPct != null) (100 - arPct) else null

        stateStore.updateProcessingSummary(
            files = files,
            messages = messages,
            duplicates = duplicates,
            extractedWords = extractedWords,
            extractedPairs = extractedPairs,
            holdoutCount = holdoutCount,
            newWords = if (messages > 0 && (hasLexForComparison || totalNewWords > 0)) totalNewWords else null,
            oldWords = if (messages > 0 && hasLexForComparison) totalOldWords else null,
            newBigrams = totalNewBigrams,
            newTrigrams = totalNewTrigrams,
            arPercent = arPct,
            enPercent = enPct,
            chatLangStats = chatLangs,
            history = history
        )
    }

    private fun pushWork(active: Boolean, pct: Int, stage: String, detail: String) {
        val obj = JSONObject().apply {
            put("active", active)
            put("pct", pct)
            put("stage", stage)
            put("detail", detail)
        }
        evalJs("window.Lens&&window.Lens.state(${stateStore.buildStateJson(obj)})")
    }

    private fun pushState() {
        evalJs("window.Lens&&window.Lens.state(${stateStore.buildStateJson()})")
    }

    private fun pushError(message: String) {
        evalJs("window.Lens&&window.Lens.error(${JSONObject.quote(message)})")
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun localizeError(code: String): String {
        val ar = stateStore.language == "ar"
        return when (code) {
            "not_zip" -> if (ar) "الملف المختار ليس أرشيف ZIP صالح." else "The selected file is not a valid ZIP archive."
            "not_engine_zip" -> if (ar) "هذا الـ ZIP لا يحتوي على ملفات محرك Lens." else "This ZIP does not contain Lens engine files."
            "zip_slip" -> if (ar) "تم حظر مسار غير آمن داخل الملف المضغوط." else "Blocked an unsafe path inside the ZIP archive."
            "zip_bomb" -> if (ar) "حجم الملف المضغوط يتجاوز حد الأمان المسموح." else "This archive exceeds the safety limits."
            "chat_limit", "limit_bytes" -> if (ar) "تجاوزت الحد الأقصى: 100 ميجا بعد فك الضغط." else "Limit exceeded: 100 MB maximum after extraction."
            "limit_files" -> if (ar) "تجاوزت الحد الأقصى: 200 ملف." else "Limit exceeded: 200 files maximum."
            "oom" -> if (ar) "الذاكرة غير كافية لمعالجة هذا الملف على الجهاز." else "Not enough memory to process this file on device."
            "lex_build_failed" -> if (ar) "تعذر بناء أحد ملفات القاموس. تأكد من صحة ملفات المصدر." else "Could not build one of the lexicons. Check the source files."
            "file_too_large" -> if (ar) "حجم الملف أكبر من الحد الأقصى المسموح (200 ميجا)." else "File exceeds the 200 MB limit."
            "add_file_failed" -> if (ar) "تعذرت إضافة الملف المحدد." else "Could not add the selected file."
            "invalid_chat_files" -> if (ar) "لا توجد ملفات TXT أو JSON أو ZIP صالحة." else "No valid TXT, JSON, or ZIP chat files were found."
            "import_failed" -> if (ar) "تعذر استيراد ملفات المحادثات." else "Could not import the selected chat files."
            "busy_processing" -> if (ar) "المعالجة شغالة حاليًا. الغيها الأول قبل الحذف أو المسح." else "Processing is running. Cancel it first before removing or clearing files."
            "training_failed" -> if (ar) "تعذر إكمال التدريب. لم تتغير ملفاتك السابقة." else "Could not finish training. Previous files are unchanged."
            "training_saved_ui_error" -> if (ar) "تم حفظ ملفات التدريب، لكن تعذر تحديث الملخص المعروض. أعد فتح التطبيق." else "Training files were saved, but the summary could not refresh. Reopen the app."
            "backup_restored" -> if (ar) "تمت استعادة النسخة الاحتياطية والتحقق منها." else "Backup restored and checksum-verified."
            "backup_missing" -> if (ar) "لا توجد نسخة احتياطية صالحة للاستعادة." else "No valid backup snapshot is available to restore."
            "export_no_training" -> if (ar) "نفّذ تدريب فعلي (ليس Dry Run) أولًا قبل التصدير." else "Run a real training pass (not Dry Run) before exporting."
            "export_ok" -> if (ar) "تم تصدير حزمة التدريب والفرق بنجاح." else "Exported the trained bundle and patch diff."
            "export_ok_no_dict" -> if (ar) "تم التصدير (ملفات TSV فقط — لم يُعثر على Dictionary.kt)." else "Exported TSVs only (Dictionary.kt was not found in the project)."
            "unsupported_dictionary" -> if (ar) "إصدار Dictionary.kt غير مطابق — لم يتم التصدير لتجنب تعديل ناقص." else "Unsupported Dictionary.kt version — export cancelled to avoid a partial patch."
            "export_failed" -> if (ar) "تعذر تصدير ملف ZIP." else "Could not export the ZIP bundle."
            "backup_export_no_chats" -> if (ar) "استورد محادثات أولًا قبل تصدير glass-keyboard-backup.txt." else "Import chats first before exporting glass-keyboard-backup.txt."
            "backup_export_pick_sender" -> if (ar) "اختر اسمك من فلتر المرسلين أولًا لضمان تصدير رسائلك فقط." else "Select your name(s) in the sender filter first so only your messages are exported."
            "backup_export_ok" -> if (ar) "تم تصدير glass-keyboard-backup.txt بنجاح." else "Exported glass-keyboard-backup.txt successfully."
            "backup_export_failed" -> if (ar) "تعذر تصدير glass-keyboard-backup.txt." else "Could not export glass-keyboard-backup.txt."
            "quality_blocked" -> if (ar) "فشل فحص الجودة. أصلح المشاكل أو اختر «تصدير على أي حال»." else "Quality check failed. Fix the issues or choose Export anyway."
            "quality_blocked_not_run" -> if (ar) "فحص الجودة لم يُشغّل بعد. نفّذ تدريبًا فعليًا أولًا أو اختر «تصدير على أي حال»." else "Quality check has not run. Run a real training first or choose Export anyway."
            "export_ok_override" -> if (ar) "تم التصدير مع تجاهل فشل فحص الجودة (تصدير على أي حال)." else "Exported using Export anyway (Quality check was not fully passing)."
            "retrain_no_files" -> if (ar) "لا توجد ملفات محادثات مستوردة لإعادة المعالجة والتدريب من جديد." else "No imported chat files are available to reprocess and retrain from scratch."
            else -> if (ar) "تعذر قراءة الملف. تأكد أنه ملف ZIP سليم." else "Could not read the file. Make sure it is a valid ZIP."
        }
    }

    private fun handleExportZip(uri: Uri, allowQualityOverride: Boolean) {
        val report = stateStore.qualityReport()
        lifecycleScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val dictFile = findProjectDictionaryFile()
                    contentResolver.openOutputStream(uri)?.use { out ->
                        ExportManager.writeExportZip(
                            output = out,
                            trainedDir = trainedDir,
                            dictionaryFile = dictFile,
                            qualityReport = report,
                            allowQualityOverride = allowQualityOverride
                        )
                    } ?: error("open_out_failed")
                }
                val overridden = allowQualityOverride && (report == null || !report.allPassed)
                val key = when {
                    overridden -> "export_ok_override"
                    summary.hasPatchedDictionary -> "export_ok"
                    else -> "export_ok_no_dict"
                }
                pushError("${localizeError(key)} (${summary.entryNames.size})")
            } catch (e: ExportManager.QualityGateException) {
                pushError(localizeError(if (e.qualityReport == null) "quality_blocked_not_run" else "quality_blocked"))
            } catch (_: DictionaryPatcher.UnsupportedDictionaryException) {
                pushError(localizeError("unsupported_dictionary"))
            } catch (_: Throwable) {
                pushError(localizeError("export_failed"))
            }
        }
    }

    private fun handleExportGlassBackup(uri: Uri) {
        if (workActive || ProcessingService.isBusy()) {
            pushError(localizeError("busy_processing"))
            return
        }
        workActive = true
        workCancelled.set(false)
        pushWork(true, 15, "exporting_backup", GlassBackupExporter.FILE_NAME)
        lifecycleScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val files = database.dao().getAllFiles()
                    contentResolver.openOutputStream(uri)?.use { out ->
                        GlassBackupExporter.export(
                            output = out,
                            files = files,
                            mySenders = stateStore.getMySendersOrNull(),
                            excludedFileIds = stateStore.getExcludedFileIds(),
                            keepDiacritics = stateStore.getOption("keepDiacritics", true),
                            cleanText = stateStore.getOption("cleanText", true),
                            removeEmpty = stateStore.getOption("removeEmpty", true),
                            isCancelled = { workCancelled.get() }
                        )
                    } ?: error("open_out_failed")
                }
                pushWork(false, 100, "done", "")
                pushError(
                    "${localizeError("backup_export_ok")} " +
                        "(msgs=${summary.messagesUsed}, AR=${summary.arWords}, EN=${summary.enWords})"
                )
            } catch (_: Throwable) {
                pushWork(false, 0, "error", "")
                pushError(localizeError("backup_export_failed"))
            } finally {
                workActive = false
            }
        }
    }

    private fun collectProjectSeedFiles(): Map<String, File> {
        val out = LinkedHashMap<String, File>()
        val projectDir = File(filesDir, "engine_project")
        val overridesDir = File(filesDir, "engine_overrides")
        if (projectDir.isDirectory) {
            for (f in projectDir.walkTopDown().filter { it.isFile && it.name.startsWith("seed_") && it.name.endsWith(".tsv") }) {
                val lang = f.name.removePrefix("seed_").removeSuffix(".tsv")
                out.putIfAbsent(lang, f)
            }
        }
        if (overridesDir.isDirectory) {
            for (f in overridesDir.walkTopDown().filter { it.isFile && it.name.startsWith("seed_") && it.name.endsWith(".tsv") }) {
                val lang = f.name.removePrefix("seed_").removeSuffix(".tsv")
                out[lang] = f
            }
        }
        return out
    }

    private fun findProjectDictionaryFile(): File? {
        val overrides = File(filesDir, "engine_overrides/Dictionary.kt")
        if (overrides.isFile) return overrides
        val projectDir = File(filesDir, "engine_project")
        if (!projectDir.isDirectory) return null
        return projectDir.walkTopDown().firstOrNull { it.isFile && it.name == "Dictionary.kt" }
    }

    private fun resolveIsDark(): Boolean = when (stateStore.theme) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun applySystemBarsTheme(isDark: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun queryFileSize(uri: Uri): Long = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
