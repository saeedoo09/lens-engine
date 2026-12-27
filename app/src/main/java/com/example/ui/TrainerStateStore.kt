package com.example.ui

import android.content.Context
import com.example.data.ImportedFileEntity
import com.example.data.TrainingHistoryEntity
import com.example.engine.lens.ProjectInspector
import com.example.engine.processing.ChatImporter
import com.example.engine.processing.SenderScanner
import com.example.engine.train.QualityReport
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Persists all Trainer state, language, edition, inspection results, DB summaries, and preferences
 * locally so every setting and screen survives app restarts cleanly.
 */
class TrainerStateStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "lens_trainer_state"
        private const val KEY_STATE_JSON = "state_json"
        private const val KEY_PROJECT_NAME = "project_name"
        private const val KEY_EDITION = "selected_edition"
        private const val KEY_LANG = "ui_lang"
        private const val KEY_OPT_PREFIX = "opt_"
        private const val KEY_THEME = "ui_theme"

        private val ALLOWED_OPTIONS = setOf(
            "cleanText",
            "removeEmpty",
            "removeDuplicates",
            "keepDiacritics",
            "haptics"
        )
    }

    var projectName: String?
        get() = prefs.getString(KEY_PROJECT_NAME, null)
        set(value) { prefs.edit().putString(KEY_PROJECT_NAME, value).apply() }

    var selectedEdition: String?
        get() = prefs.getString(KEY_EDITION, null)
        set(value) { prefs.edit().putString(KEY_EDITION, value).apply() }

    var language: String
        get() {
            val saved = prefs.getString(KEY_LANG, null)
            if (saved == "ar" || saved == "en") return saved
            return if (Locale.getDefault().language.startsWith("ar")) "ar" else "en"
        }
        set(value) {
            if (value == "ar" || value == "en") {
                prefs.edit().putString(KEY_LANG, value).apply()
            }
        }

    var theme: String
        get() = prefs.getString(KEY_THEME, "system") ?: "system"
        set(value) {
            if (value in setOf("system", "light", "dark")) {
                prefs.edit().putString(KEY_THEME, value).apply()
            }
        }

    fun getOption(key: String, default: Boolean = true): Boolean =
        prefs.getBoolean(KEY_OPT_PREFIX + key, default)

    fun setOption(key: String, value: Boolean) {
        if (key !in ALLOWED_OPTIONS) return
        prefs.edit().putBoolean(KEY_OPT_PREFIX + key, value).apply()
    }

    fun optionsJson(): JSONObject = JSONObject().apply {
        for (k in ALLOWED_OPTIONS) put(k, getOption(k, true))
    }

    fun saveInspection(report: ProjectInspector.InspectionReport) {
        projectName = report.projectName
        selectedEdition = report.selectedEdition

        val totalWords = report.builtLexicons.sumOf { it.wordCount }
        val totalPairs = report.builtLexicons.sumOf { it.pairCount }
        val totalTriples = report.builtLexicons.sumOf { it.tripleCount }

        val engineFiles = JSONArray().apply {
            for (f in report.files) {
                put(JSONObject().apply {
                    put("name", f.name)
                    put("found", f.found)
                    put("statusCode", f.statusCode)
                    put("detail", f.detail)
                    put("sizeBytes", f.sizeBytes)
                    put("wordCount", f.wordCount)
                    put("buildMs", f.buildMs)
                    put("count", f.count)
                    put("category", f.category)
                })
            }
        }
        val langs = JSONArray().apply {
            for (b in report.builtLexicons) {
                put(JSONObject().apply {
                    put("code", b.lang)
                    put("name", b.lang.uppercase(Locale.US))
                    put("words", b.wordCount)
                    put("pairs", b.pairCount)
                    put("triples", b.tripleCount)
                    put("binBytes", b.binBytes)
                    put("buildMs", b.buildTimeMs)
                    put("loadMs", b.loadTimeMs)
                    put("heapBytes", b.heapDeltaBytes)
                })
            }
        }
        val editions = JSONArray().apply {
            for (ed in report.availableEditions) put(ed)
        }

        synchronized(this) {
            val state = loadRawState()
            state.put("engine", report.projectName)
            state.put("words", formatInt(totalWords))
            state.put("pairs", formatInt(totalPairs + totalTriples))
            state.put("lexPairs", formatInt(totalPairs))
            state.put("lexTriples", formatInt(totalTriples))
            state.put("langCount", report.builtLexicons.size)
            state.put("engineFiles", engineFiles)
            state.put("engineLangs", langs)
            state.put("availableEditions", editions)
            if (report.selectedEdition != null) state.put("selectedEdition", report.selectedEdition)
            else state.remove("selectedEdition")
            state.put("projectFileCount", report.fileCount)
            state.put("projectBytes", report.totalExtractedBytes)
            saveRawState(state)
        }
    }

    fun saveSystemFiltered(byFileName: Map<String, Int>) {
        synchronized(this) {
            val state = loadRawState()
            val cleaned = byFileName.filterValues { it > 0 }
            val obj = JSONObject()
            for ((name, count) in cleaned) obj.put(name, count)
            state.put("systemFiltered", obj)
            state.put("systemFilteredTotal", cleaned.values.sum())
            saveRawState(state)
        }
    }

    fun systemFiltered(): Map<String, Int> = synchronized(this) {
        val obj = loadRawState().optJSONObject("systemFiltered") ?: return emptyMap()
        val out = LinkedHashMap<String, Int>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val c = obj.optInt(k, 0)
            if (c > 0) out[k] = c
        }
        out
    }

    fun clearSystemFiltered() {
        synchronized(this) {
            val state = loadRawState()
            state.remove("systemFiltered")
            state.remove("systemFilteredTotal")
            saveRawState(state)
        }
    }

    fun saveQualityReport(report: QualityReport) {
        synchronized(this) {
            val state = loadRawState()
            state.put("qualityReport", report.toJson())
            saveRawState(state)
        }
    }

    fun qualityReport(): QualityReport? = synchronized(this) {
        QualityReport.fromJson(loadRawState().optJSONObject("qualityReport"))
    }

    fun clearQualityReport() {
        synchronized(this) {
            val state = loadRawState()
            state.remove("qualityReport")
            saveRawState(state)
        }
    }

    fun updateProcessingSummary(
        files: List<ImportedFileEntity>,
        messages: Int,
        duplicates: Int,
        extractedWords: Int,
        extractedPairs: Int,
        holdoutCount: Int,
        newWords: Int?,
        oldWords: Int?,
        newBigrams: Int,
        newTrigrams: Int,
        arPercent: Int?,
        enPercent: Int?,
        chatLangStats: JSONArray,
        history: List<TrainingHistoryEntity>
    ) {
        synchronized(this) {
            val state = loadRawState()
            val skipped = systemFiltered()
            val filesJson = JSONArray().apply {
                for (f in files) {
                    put(JSONObject().apply {
                        put("id", f.id)
                        put("name", f.fileName)
                        put("sizeBytes", f.sizeBytes)
                        put("format", f.format)
                        put("encoding", f.encoding)
                        put("status", f.status)
                        put("messages", f.messageCount)
                        put("duplicates", f.duplicateCount)
                        put("words", f.wordCount)
                        put("systemSkipped", skipped[f.fileName] ?: 0)
                        put("errorCode", f.errorCode ?: "")
                    })
                }
            }
            state.put("importedFiles", filesJson)
            state.put("fileCount", files.size)
            state.put("totalImportBytes", files.sumOf { it.sizeBytes })
            state.put("messages", formatInt(messages))
            state.put("duplicates", formatInt(duplicates))
            state.put("extracted", formatInt(extractedWords))
            state.put("extractedPairs", formatInt(extractedPairs))
            state.put("holdoutCount", formatInt(holdoutCount))
            if (newWords != null) state.put("newWords", formatInt(newWords)) else state.remove("newWords")
            if (oldWords != null) state.put("oldWords", formatInt(oldWords)) else state.remove("oldWords")
            state.put("newPairs", formatInt(newBigrams + newTrigrams))
            state.put("newBigrams", formatInt(newBigrams))
            state.put("newTrigrams", formatInt(newTrigrams))
            if (arPercent != null && enPercent != null) {
                state.put("split", "$arPercent% / $enPercent%")
                state.put("arPct", arPercent)
                state.put("enPct", enPercent)
            } else {
                state.remove("split")
                state.remove("arPct")
                state.remove("enPct")
            }
            state.put("chatLangs", chatLangStats)

            val histJson = JSONArray().apply {
                for (h in history) {
                    put(JSONObject().apply {
                        put("date", h.dateLabel)
                        put("mode", h.mode)
                        put("words", h.wordsAdded)
                        put("bigrams", h.bigramsAdded)
                        put("trigrams", h.trigramsAdded)
                        put("resultCode", h.resultCode)
                    })
                }
            }
            state.put("history", histJson)
            if (history.isNotEmpty()) {
                state.put("lastTraining", history.first().dateLabel)
            } else {
                state.remove("lastTraining")
            }
            saveRawState(state)
        }
    }

    fun saveTrainingSummary(
        dryRun: Boolean,
        wordsAdded: Int,
        bigramsAdded: Int,
        trigramsAdded: Int,
        loadMs: Long,
        heapDeltaBytes: Long,
        evalTotal: Int,
        beforeTop1Pct: Double,
        beforeTop3Pct: Double,
        afterTop1Pct: Double,
        afterTop3Pct: Double,
        hasBackup: Boolean
    ) {
        synchronized(this) {
            val state = loadRawState()
            state.put("hasBackup", hasBackup)
            if (!dryRun) state.put("hasTrainedOutput", true)
            state.put("lastTrainingSummary", JSONObject().apply {
                put("dryRun", dryRun)
                put("words", wordsAdded)
                put("bigrams", bigramsAdded)
                put("trigrams", trigramsAdded)
                put("loadMs", loadMs)
                put("heapDeltaBytes", heapDeltaBytes)
                put("evalTotal", evalTotal)
                put("beforeTop1", String.format(Locale.US, "%.1f", beforeTop1Pct))
                put("beforeTop3", String.format(Locale.US, "%.1f", beforeTop3Pct))
                put("afterTop1", String.format(Locale.US, "%.1f", afterTop1Pct))
                put("afterTop3", String.format(Locale.US, "%.1f", afterTop3Pct))
            })
            saveRawState(state)
        }
    }

    fun setHasBackup(hasBackup: Boolean) {
        synchronized(this) {
            val state = loadRawState()
            state.put("hasBackup", hasBackup)
            saveRawState(state)
        }
    }

    fun saveSkippedFiles(skipped: List<ChatImporter.SkippedFile>) {
        synchronized(this) {
            val state = loadRawState()
            val arr = JSONArray()
            for (s in skipped) {
                arr.put(JSONObject().apply {
                    put("name", s.name)
                    put("reasonCode", s.reasonCode)
                })
            }
            state.put("skippedFiles", arr)
            saveRawState(state)
        }
    }

    fun clearSkippedFiles() {
        saveSkippedFiles(emptyList())
    }

    fun saveSenderScan(scan: SenderScanner.ScanResult) {
        synchronized(this) {
            val state = loadRawState()
            val sendersArr = JSONArray()
            for (s in scan.senders) {
                sendersArr.put(JSONObject().apply {
                    put("name", s.name)
                    put("count", s.count)
                })
            }
            val noSenderArr = JSONArray()
            for (f in scan.filesWithoutSenders) {
                noSenderArr.put(JSONObject().apply {
                    put("id", f.id)
                    put("name", f.name)
                    put("format", f.format)
                    put("messages", f.messageCount)
                })
            }
            state.put("detectedSenders", sendersArr)
            state.put("filesWithoutSenders", noSenderArr)
            saveRawState(state)
        }
    }

    fun setSenderFilter(
        enabled: Boolean,
        allowedSenders: Set<String>,
        excludedFileIds: Set<Long>,
        onlyMyMessages: Boolean = enabled
    ) {
        synchronized(this) {
            val state = loadRawState()
            state.put("senderFilterEnabled", onlyMyMessages)
            state.put("onlyMyMessages", onlyMyMessages)
            state.put("allowedSenders", JSONArray().apply { allowedSenders.sorted().forEach { put(it) } })
            state.put("excludedFileIds", JSONArray().apply { excludedFileIds.sorted().forEach { put(it) } })
            saveRawState(state)
        }
    }

    fun clearSenderData() {
        synchronized(this) {
            val state = loadRawState()
            state.remove("detectedSenders")
            state.remove("filesWithoutSenders")
            state.put("senderFilterEnabled", false)
            state.put("onlyMyMessages", false)
            state.put("allowedSenders", JSONArray())
            state.put("excludedFileIds", JSONArray())
            state.put("skippedFiles", JSONArray())
            saveRawState(state)
        }
    }

    fun isOnlyMyMessages(): Boolean = synchronized(this) {
        val state = loadRawState()
        state.optBoolean("onlyMyMessages", state.optBoolean("senderFilterEnabled", false))
    }

    /** Returns the user's selected sender name(s), or null if none have been chosen yet. */
    fun getMySendersOrNull(): Set<String>? = synchronized(this) {
        val state = loadRawState()
        val arr = state.optJSONArray("allowedSenders") ?: return null
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out += s
        }
        out.takeIf { it.isNotEmpty() }
    }

    fun getAllowedSendersOrNull(): Set<String>? = synchronized(this) {
        if (!isOnlyMyMessages()) return null
        val state = loadRawState()
        val arr = state.optJSONArray("allowedSenders") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out += s
        }
        out
    }

    fun getExcludedFileIds(): Set<Long> = synchronized(this) {
        val arr = loadRawState().optJSONArray("excludedFileIds") ?: return emptySet()
        val out = HashSet<Long>()
        for (i in 0 until arr.length()) {
            out += arr.optLong(i)
        }
        out
    }

    fun buildStateJson(workJson: JSONObject? = null): String = synchronized(this) {
        val state = loadRawState()
        state.put("lang", language)
        state.put("theme", theme)
        state.put("options", optionsJson())
        if (workJson != null) state.put("work", workJson)
        state.toString()
    }

    private fun loadRawState(): JSONObject {
        val raw = prefs.getString(KEY_STATE_JSON, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun saveRawState(obj: JSONObject) {
        prefs.edit().putString(KEY_STATE_JSON, obj.toString()).apply()
    }

    private fun formatInt(value: Int): String = String.format(Locale.US, "%,d", value)
}
