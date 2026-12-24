package com.example.engine.train

import com.example.engine.export.DictionaryPatcher
import com.example.engine.train.TrainingEngine.TrainingResult
import com.example.engine.processing.SystemMessageFilter
import com.example.engine.processing.TextProcessor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class QualityItem(
    val id: String,
    val status: String,
    val summary: String,
    val count: Int = 0,
    val examples: List<String> = emptyList()
) {
    val passed: Boolean get() = status == QualityStatus.PASS

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("status", status)
        put("summary", summary)
        put("count", count)
        put("examples", JSONArray(examples))
    }

    companion object {
        fun fromJson(o: JSONObject): QualityItem = QualityItem(
            id = o.optString("id"),
            status = o.optString("status", QualityStatus.NOT_RUN),
            summary = o.optString("summary"),
            count = o.optInt("count", 0),
            examples = o.optJSONArray("examples")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            } ?: emptyList()
        )
    }
}

object QualityStatus {
    const val PASS = "pass"
    const val FAIL = "fail"
    const val NOT_RUN = "not_run"
}

data class LangQuality(
    val lang: String,
    val newWords: Int,
    val newBigrams: Int,
    val newTrigrams: Int,
    val existingBigrams: Int,
    val existingTrigrams: Int,
    val bigramRangeMin: Int,
    val bigramRangeMax: Int,
    val trigramRangeMin: Int,
    val trigramRangeMax: Int,
    val evalBeforeTop1: Double,
    val evalBeforeTop3: Double,
    val evalAfterTop1: Double,
    val evalAfterTop3: Double,
    val evalSamples: Int
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("lang", lang)
        put("newWords", newWords)
        put("newBigrams", newBigrams)
        put("newTrigrams", newTrigrams)
        put("existingBigrams", existingBigrams)
        put("existingTrigrams", existingTrigrams)
        put("bigramRangeMin", bigramRangeMin)
        put("bigramRangeMax", bigramRangeMax)
        put("trigramRangeMin", trigramRangeMin)
        put("trigramRangeMax", trigramRangeMax)
        put("evalBeforeTop1", evalBeforeTop1)
        put("evalBeforeTop3", evalBeforeTop3)
        put("evalAfterTop1", evalAfterTop1)
        put("evalAfterTop3", evalAfterTop3)
        put("evalSamples", evalSamples)
    }

    companion object {
        fun fromJson(o: JSONObject): LangQuality = LangQuality(
            lang = o.optString("lang"),
            newWords = o.optInt("newWords"),
            newBigrams = o.optInt("newBigrams"),
            newTrigrams = o.optInt("newTrigrams"),
            existingBigrams = o.optInt("existingBigrams"),
            existingTrigrams = o.optInt("existingTrigrams"),
            bigramRangeMin = o.optInt("bigramRangeMin"),
            bigramRangeMax = o.optInt("bigramRangeMax"),
            trigramRangeMin = o.optInt("trigramRangeMin"),
            trigramRangeMax = o.optInt("trigramRangeMax"),
            evalBeforeTop1 = o.optDouble("evalBeforeTop1", 0.0),
            evalBeforeTop3 = o.optDouble("evalBeforeTop3", 0.0),
            evalAfterTop1 = o.optDouble("evalAfterTop1", 0.0),
            evalAfterTop3 = o.optDouble("evalAfterTop3", 0.0),
            evalSamples = o.optInt("evalSamples")
        )
    }
}

data class QualityReport(
    val generatedAt: String,
    val items: List<QualityItem>,
    val perLang: List<LangQuality> = emptyList(),
    val systemFiltered: Map<String, Int> = emptyMap()
) {
    val allPassed: Boolean get() = items.isNotEmpty() && items.all { it.passed }
    val failedCount: Int get() = items.count { it.status == QualityStatus.FAIL }
    val notRunCount: Int get() = items.count { it.status == QualityStatus.NOT_RUN }

    fun toJson(): JSONObject = JSONObject().apply {
        put("generatedAt", generatedAt)
        put("allPassed", allPassed)
        put("failedCount", failedCount)
        put("notRunCount", notRunCount)
        put("items", JSONArray().apply {
            for (item in items) put(item.toJson())
        })
        put("perLang", JSONArray().apply {
            for (l in perLang) put(l.toJson())
        })
        put("systemFiltered", JSONObject().apply {
            for ((name, count) in systemFiltered) put(name, count)
        })
    }

    companion object {
        fun fromJson(o: JSONObject?): QualityReport? {
            if (o == null) return null
            val items = o.optJSONArray("items")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx -> arr.optJSONObject(idx)?.let { QualityItem.fromJson(it) } }
            } ?: emptyList()
            if (items.isEmpty()) return null
            val perLang = o.optJSONArray("perLang")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx -> arr.optJSONObject(idx)?.let { LangQuality.fromJson(it) } }
            } ?: emptyList()
            val filtered = LinkedHashMap<String, Int>()
            o.optJSONObject("systemFiltered")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    filtered[k] = obj.optInt(k, 0)
                }
            }
            return QualityReport(
                generatedAt = o.optString("generatedAt"),
                items = items,
                perLang = perLang,
                systemFiltered = filtered
            )
        }

        fun fromJson(raw: String?): QualityReport? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
        }
    }
}

/**
 * Post-training quality gate. It always inspects the real output files in [Request.trainedDir]
 * and records explicit `not_run` for checks that could not execute (never a fake pass).
 */
object QualityCheckEngine {
    private const val MAX_EXAMPLES = 10

    private val URL_LIKE = Regex("""(?i)(?:https?://|www\.|t\.me/|telegram\.me/|bit\.ly/|\.(?:com|net|org|io|me|co|app|eg)(?:[/\s]|$))""")
    private val EMAIL_LIKE = Regex("""(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}""")
    private val PHONE_LIKE = Regex("""\+?\d[\d\s\-().]{6,}\d""")

    data class Request(
        val trainedDir: File,
        val langs: List<String>,
        val originalSeedLines: Map<String, List<String>>,
        val trainingResult: TrainingResult,
        val systemSkippedByFile: Map<String, Int> = emptyMap(),
        val dictionaryFile: File? = null,
        val generatedAt: String? = null
    )

    fun run(request: Request): QualityReport {
        val dir = request.trainedDir
        val tsvFiles = if (dir.isDirectory) {
            dir.listFiles()
                ?.filter { it.isFile && (it.name.startsWith("trained_") || it.name.startsWith("seed_")) && it.name.endsWith(".tsv") }
                ?.sortedBy { it.name }
                ?: emptyList()
        } else {
            emptyList()
        }

        val outputCache = HashMap<String, List<String>>()
        fun output(file: File): List<String> {
            return outputCache.getOrPut(file.name) {
                runCatching {
                    file.readLines(Charsets.UTF_8)
                        .map { it.removePrefix("\uFEFF").trimEnd('\r') }
                        .filter { it.isNotBlank() }
                }.getOrDefault(emptyList())
            }
        }

        fun langOf(fileName: String): String =
            fileName.removePrefix("trained_").removePrefix("seed_").removeSuffix(".tsv")

        val activeLangs = request.langs.distinct().filter { it.isNotBlank() }
        val systemFiltered = request.systemSkippedByFile.filterValues { it > 0 }
        val generatedAt = request.generatedAt ?: SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())

        // Per-language metrics are gathered first so later checks and UI can reuse them.
        val langMetrics = activeLangs.map { lang ->
            val seedFile = File(dir, "seed_$lang.tsv")
            val trainedFile = File(dir, "trained_$lang.tsv")
            val orig = request.originalSeedLines[lang] ?: emptyList()
            val seedLines = if (seedFile.isFile) output(seedFile) else emptyList()
            val trainedLines = if (trainedFile.isFile) output(trainedFile) else emptyList()
            val newSeedLines = if (seedLines.size > orig.size) seedLines.drop(orig.size) else emptyList()
            val newBi = newSeedLines.count { it.split('\t').size == 3 }
            val newTri = newSeedLines.count { it.split('\t').size == 4 }
            val biRange = TrainingCaps.seedRelativeNgramRange(TrainingCaps.extractBigramCounts(orig))
            val triRange = TrainingCaps.seedRelativeNgramRange(TrainingCaps.extractTrigramCounts(orig))
            val eval = request.trainingResult.perLang.firstOrNull { it.lang == lang }?.evalAfter
            val evalBefore = request.trainingResult.perLang.firstOrNull { it.lang == lang }?.evalBefore
            LangQuality(
                lang = lang,
                newWords = trainedLines.size,
                newBigrams = newBi,
                newTrigrams = newTri,
                existingBigrams = TrainingCaps.extractBigramCounts(orig).size,
                existingTrigrams = TrainingCaps.extractTrigramCounts(orig).size,
                bigramRangeMin = biRange.min,
                bigramRangeMax = biRange.max,
                trigramRangeMin = triRange.min,
                trigramRangeMax = triRange.max,
                evalBeforeTop1 = evalBefore?.top1Rate ?: 0.0,
                evalBeforeTop3 = evalBefore?.top3Rate ?: 0.0,
                evalAfterTop1 = eval?.top1Rate ?: 0.0,
                evalAfterTop3 = eval?.top3Rate ?: 0.0,
                evalSamples = eval?.total ?: 0
            )
        }

        val items = ArrayList<QualityItem>()

        // 1. HTML entities left anywhere in the real output files.
        run {
            val examples = ArrayList<String>()
            var offending = 0
            for (file in tsvFiles) {
                for ((idx, line) in output(file).withIndex()) {
                    if (TextProcessor.containsHtmlEntityArtifact(line)) {
                        offending++
                        if (examples.size < MAX_EXAMPLES) {
                            examples += "${file.name}:${idx + 1}: ${line.take(140)}"
                        }
                    }
                }
            }
            items += QualityItem(
                id = "html_entities",
                status = when {
                    tsvFiles.isEmpty() -> QualityStatus.NOT_RUN
                    offending == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    tsvFiles.isEmpty() -> "No output TSV files were found to inspect for HTML entity artifacts."
                    offending == 0 -> "No HTML entity artifacts (quot, apos, amp, #39) in ${tsvFiles.size} output file(s)."
                    else -> "HTML entity artifacts found in output files: $offending line(s)."
                },
                count = offending,
                examples = examples
            )
        }

        // 2. System/service messages that got trained.
        run {
            val examples = ArrayList<String>()
            var offending = 0
            for (file in tsvFiles) {
                val lang = langOf(file.name)
                for ((idx, line) in output(file).withIndex()) {
                    val parts = line.split('\t')
                    val tokens = if (parts.isNotEmpty() && parts.last().toIntOrNull() != null) parts.dropLast(1) else parts
                    if (SystemMessageFilter.isSystemTrainedTokens(lang, tokens)) {
                        offending++
                        if (examples.size < MAX_EXAMPLES) {
                            examples += "${file.name}:${idx + 1}: ${line.take(140)}"
                        }
                    }
                }
            }
            val sourceSummary = if (systemFiltered.isEmpty()) {
                "No system/service messages found in output; 0 filtered during processing."
            } else {
                val list = systemFiltered.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" }
                "No system/service messages found in output. Filtered before training: $list."
            }
            items += QualityItem(
                id = "system_messages",
                status = when {
                    tsvFiles.isEmpty() -> QualityStatus.NOT_RUN
                    offending == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    tsvFiles.isEmpty() -> "No output TSV files were found to inspect for system/service message fragments."
                    offending == 0 -> sourceSummary
                    else -> "System/service message fragments were trained: $offending line(s). $sourceSummary"
                },
                count = offending,
                examples = examples
            )
        }

        // 3. Wrong-script words per language.
        run {
            val examples = ArrayList<String>()
            var offending = 0
            for (file in tsvFiles) {
                val lang = langOf(file.name)
                for ((idx, line) in output(file).withIndex()) {
                    val parts = line.split('\t')
                    val tokens = if (parts.isNotEmpty() && parts.last().toIntOrNull() != null) parts.dropLast(1) else parts
                    for (tok in tokens) {
                        if (TextProcessor.hasWrongScript(lang, tok)) {
                            offending++
                            if (examples.size < MAX_EXAMPLES) {
                                examples += "${file.name}:${idx + 1}: '${tok.take(60)}' is not ${lang.uppercase(Locale.US)} script"
                            }
                        }
                    }
                }
            }
            items += QualityItem(
                id = "wrong_script",
                status = when {
                    tsvFiles.isEmpty() -> QualityStatus.NOT_RUN
                    offending == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    tsvFiles.isEmpty() -> "No output TSV files were found to inspect for script purity."
                    offending == 0 -> "All output tokens match their language script."
                    else -> "Wrong-script tokens in output: $offending."
                },
                count = offending,
                examples = examples
            )
        }

        // 4. Links, emails, phone numbers, digits and overlong words.
        run {
            val examples = ArrayList<String>()
            var offending = 0
            fun flag(reason: String, file: File, lineNo: Int, sample: String) {
                offending++
                if (examples.size < MAX_EXAMPLES) {
                    examples += "${file.name}:$lineNo: $reason: ${sample.take(100)}"
                }
            }
            for (file in tsvFiles) {
                for ((idx, line) in output(file).withIndex()) {
                    val parts = line.split('\t')
                    val tokens = if (parts.isNotEmpty() && parts.last().toIntOrNull() != null) parts.dropLast(1) else parts
                    val joined = tokens.joinToString(" ")
                    if (URL_LIKE.containsMatchIn(line) || tokens.any { it.lowercase() in setOf("http", "https", "www") }) {
                        flag("link", file, idx + 1, line)
                    }
                    if (EMAIL_LIKE.containsMatchIn(line) || tokens.any { it.contains('@') }) {
                        flag("email", file, idx + 1, line)
                    }
                    if (PHONE_LIKE.containsMatchIn(joined) && tokens.any { tok -> tok.any { it.isDigit() } }) {
                        flag("phone", file, idx + 1, line)
                    }
                    if (tokens.any { tok -> tok.any { it.isDigit() } }) {
                        flag("digits", file, idx + 1, line)
                    }
                    val longToken = tokens.firstOrNull { it.length > TextProcessor.MAX_WORD_LEN }
                    if (longToken != null) {
                        flag(">40 chars", file, idx + 1, longToken)
                    }
                    val linkToken = tokens.firstOrNull {
                        it.contains("://") || it.startsWith("http", ignoreCase = true) ||
                            it.lowercase().startsWith("www.") || it.contains('/')
                    }
                    if (linkToken != null && !URL_LIKE.containsMatchIn(line)) {
                        flag("link", file, idx + 1, linkToken)
                    }
                }
            }
            items += QualityItem(
                id = "unsafe_tokens",
                status = when {
                    tsvFiles.isEmpty() -> QualityStatus.NOT_RUN
                    offending == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    tsvFiles.isEmpty() -> "No output TSV files were found to inspect for links/emails/phones/digits/long words."
                    offending == 0 -> "No links, emails, phone numbers, digits or words longer than 40 chars."
                    else -> "Unsafe content found in output: $offending occurrence(s)."
                },
                count = offending,
                examples = examples
            )
        }

        // 5. New-entry caps and count ranges.
        run {
            val examples = ArrayList<String>()
            var violations = 0
            fun violation(msg: String) {
                violations++
                if (examples.size < MAX_EXAMPLES) examples += msg
            }
            for (lang in activeLangs) {
                val metric = langMetrics.first { it.lang == lang }
                val trainedFile = File(dir, "trained_$lang.tsv")
                val seedFile = File(dir, "seed_$lang.tsv")
                if (!trainedFile.isFile) violation("trained_$lang.tsv is missing")
                if (!seedFile.isFile) violation("seed_$lang.tsv is missing")
                if (trainedFile.isFile) {
                    val lines = output(trainedFile)
                    if (lines.size > TrainingCaps.MAX_TRAINED_WORDS) {
                        violation("$lang: trained words ${lines.size} exceed NEW word cap ${TrainingCaps.MAX_TRAINED_WORDS}")
                    }
                    for ((idx, line) in lines.withIndex()) {
                        val p = line.split('\t')
                        val c = p.getOrNull(1)?.toIntOrNull()
                        if (p.size != 2 || c == null) {
                            violation("trained_${lang}.tsv:${idx + 1}: malformed line")
                        } else if (c !in TrainingCaps.TRAINED_WORD_MIN_SCALED..TrainingCaps.TRAINED_WORD_MAX_SCALED) {
                            violation("trained_${lang}.tsv:${idx + 1}: word count $c outside 2..4")
                        }
                    }
                }
                if (seedFile.isFile) {
                    if (metric.newBigrams > TrainingCaps.MAX_BIGRAMS) {
                        violation("$lang: NEW bigrams ${metric.newBigrams} exceed cap ${TrainingCaps.MAX_BIGRAMS}")
                    }
                    if (metric.newTrigrams > TrainingCaps.MAX_TRIGRAMS) {
                        violation("$lang: NEW trigrams ${metric.newTrigrams} exceed cap ${TrainingCaps.MAX_TRIGRAMS}")
                    }
                    val orig = request.originalSeedLines[lang] ?: emptyList()
                    val out = output(seedFile)
                    val newLines = if (out.size > orig.size) out.drop(orig.size) else emptyList()
                    val biRange = TrainingCaps.NgramRange(metric.bigramRangeMin, metric.bigramRangeMax, "seed")
                    val triRange = TrainingCaps.NgramRange(metric.trigramRangeMin, metric.trigramRangeMax, "seed")
                    for ((idx, line) in newLines.withIndex()) {
                        val p = line.split('\t')
                        val c = p.lastOrNull()?.toIntOrNull()
                        when (p.size) {
                            3 -> if (c == null || !biRange.contains(c)) {
                                violation("seed_${lang}.tsv new bigram line ${orig.size + idx + 1}: count ${c ?: "?"} outside ${biRange.min}..${biRange.max} (${biRange.source})")
                            }
                            4 -> if (c == null || !triRange.contains(c)) {
                                violation("seed_${lang}.tsv new trigram line ${orig.size + idx + 1}: count ${c ?: "?"} outside ${triRange.min}..${triRange.max} (${triRange.source})")
                            }
                            else -> violation("seed_${lang}.tsv new line ${orig.size + idx + 1}: expected 3 or 4 columns")
                        }
                    }
                }
            }
            items += QualityItem(
                id = "caps_and_ranges",
                status = when {
                    activeLangs.isEmpty() -> QualityStatus.NOT_RUN
                    violations == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    activeLangs.isEmpty() -> "No active language outputs were available to check caps and count ranges."
                    violations == 0 -> "NEW-entry caps (10k words / 30k bigrams / 20k trigrams) and seed-relative count ranges respected."
                    else -> "Cap/range violations: $violations."
                },
                count = violations,
                examples = examples
            )
        }

        // 6. Existing seed lines unchanged verbatim.
        run {
            val examples = ArrayList<String>()
            var changed = 0
            var checkedLines = 0
            for (lang in activeLangs) {
                val orig = request.originalSeedLines[lang] ?: emptyList()
                checkedLines += orig.size
                val seedFile = File(dir, "seed_$lang.tsv")
                if (!seedFile.isFile) {
                    changed++
                    if (examples.size < MAX_EXAMPLES) examples += "seed_$lang.tsv: missing"
                    continue
                }
                val out = output(seedFile)
                if (out.size < orig.size) {
                    changed += orig.size - out.size
                    if (examples.size < MAX_EXAMPLES) {
                        examples += "seed_$lang.tsv: expected ${orig.size} original lines, found only ${out.size}"
                    }
                }
                for (i in 0 until minOf(orig.size, out.size)) {
                    if (orig[i] != out[i]) {
                        changed++
                        if (examples.size < MAX_EXAMPLES) {
                            examples += "seed_$lang.tsv:${i + 1}: expected '${orig[i].take(80)}' but got '${out[i].take(80)}'"
                        }
                    }
                }
            }
            items += QualityItem(
                id = "existing_seed_unchanged",
                status = when {
                    activeLangs.isEmpty() -> QualityStatus.NOT_RUN
                    changed == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    activeLangs.isEmpty() -> "No active language seed outputs were available to compare with the original seed."
                    changed == 0 -> "Existing seed lines preserved verbatim ($checkedLines line(s) checked)."
                    else -> "Existing seed lines changed or missing: $changed."
                },
                count = changed,
                examples = examples
            )
        }

        // 7. Actual NEW words/bigrams/trigrams added per language.
        run {
            val examples = ArrayList<String>()
            var mismatches = 0
            for (lang in activeLangs) {
                val metric = langMetrics.first { it.lang == lang }
                val expected = request.trainingResult.perLang.firstOrNull { it.lang == lang }
                val actual = "newWords=${metric.newWords}, newBigrams=${metric.newBigrams}, newTrigrams=${metric.newTrigrams}"
                val trainedFile = File(dir, "trained_$lang.tsv")
                val seedFile = File(dir, "seed_$lang.tsv")
                if (!trainedFile.isFile || !seedFile.isFile) {
                    mismatches++
                    examples += "${lang.uppercase(Locale.US)}: missing output file(s) (trained=${trainedFile.isFile}, seed=${seedFile.isFile}); $actual"
                } else if (expected == null) {
                    mismatches++
                    examples += "${lang.uppercase(Locale.US)}: $actual (no training result entry)"
                } else {
                    val matches = metric.newWords == expected.trainedWords &&
                        metric.newBigrams == expected.bigramsAdded &&
                        metric.newTrigrams == expected.trigramsAdded
                    if (!matches) {
                        mismatches++
                        examples += "${lang.uppercase(Locale.US)}: actual $actual != reported words=${expected.trainedWords}, bigrams=${expected.bigramsAdded}, trigrams=${expected.trigramsAdded}"
                    } else {
                        examples += "${lang.uppercase(Locale.US)}: +${metric.newWords} words, +${metric.newBigrams} bigrams, +${metric.newTrigrams} trigrams added"
                    }
                }
            }
            val countsText = langMetrics.joinToString("; ") { m ->
                "${m.lang.uppercase(Locale.US)}: +${m.newWords} words / +${m.newBigrams} bigrams / +${m.newTrigrams} trigrams"
            }.ifBlank { "no active languages" }
            items += QualityItem(
                id = "new_counts",
                status = when {
                    activeLangs.isEmpty() -> QualityStatus.NOT_RUN
                    mismatches == 0 -> QualityStatus.PASS
                    else -> QualityStatus.FAIL
                },
                summary = when {
                    activeLangs.isEmpty() -> "No active language outputs were available to recount NEW entries."
                    mismatches == 0 -> "Actual NEW entries: $countsText."
                    else -> "Reported NEW counts do not match output files."
                },
                count = mismatches,
                examples = examples.take(MAX_EXAMPLES)
            )
        }

        // 8. Before/After top-3 next-word accuracy on 5% held-out messages.
        run {
            val before = request.trainingResult.totalEvalBefore
            val after = request.trainingResult.totalEvalAfter
            val total = after.total
            if (total <= 0) {
                items += QualityItem(
                    id = "holdout_eval",
                    status = QualityStatus.NOT_RUN,
                    summary = "No 5% holdout samples were available; Before/After accuracy could not be measured.",
                    count = 0,
                    examples = emptyList()
                )
            } else {
                val examples = ArrayList<String>()
                for (l in langMetrics) {
                    examples += "${l.lang.uppercase(Locale.US)}: samples=${l.evalSamples}, Top-3 ${fmtPct(l.evalBeforeTop3)}% -> ${fmtPct(l.evalAfterTop3)}% (Top-1 ${fmtPct(l.evalBeforeTop1)}% -> ${fmtPct(l.evalAfterTop1)}%)"
                }
                items += QualityItem(
                    id = "holdout_eval",
                    status = QualityStatus.PASS,
                    summary = "Holdout 5% evaluation: Top-3 ${fmtPct(before.top3Rate)}% -> ${fmtPct(after.top3Rate)}% across ${after.total} sample(s).",
                    count = after.total,
                    examples = examples.take(MAX_EXAMPLES)
                )
            }
        }

        // 9. Dictionary patcher: all required hunks applied.
        run {
            val dict = request.dictionaryFile
            if (dict == null || !dict.isFile) {
                items += QualityItem(
                    id = "patcher",
                    status = QualityStatus.NOT_RUN,
                    summary = "Dictionary.kt was not found; patch compatibility could not be checked.",
                    count = 0,
                    examples = emptyList()
                )
            } else {
                try {
                    val result = DictionaryPatcher.patch(dict.readText(Charsets.UTF_8), strict = true)
                    if (result.alreadyPatched) {
                        items += QualityItem(
                            id = "patcher",
                            status = QualityStatus.PASS,
                            summary = "Dictionary.kt is already patched; all ${DictionaryPatcher.EXPECTED_HUNKS}/${DictionaryPatcher.EXPECTED_HUNKS} required hunks/snippets are present (0 new hunks needed).",
                            count = DictionaryPatcher.EXPECTED_HUNKS,
                            examples = emptyList()
                        )
                    } else if (result.appliedHunks == DictionaryPatcher.EXPECTED_HUNKS) {
                        items += QualityItem(
                            id = "patcher",
                            status = QualityStatus.PASS,
                            summary = "Dictionary.kt patcher matched and applied all ${DictionaryPatcher.EXPECTED_HUNKS}/${DictionaryPatcher.EXPECTED_HUNKS} hunks.",
                            count = result.appliedHunks,
                            examples = emptyList()
                        )
                    } else {
                        items += QualityItem(
                            id = "patcher",
                            status = QualityStatus.FAIL,
                            summary = "Dictionary.kt patcher applied only ${result.appliedHunks}/${DictionaryPatcher.EXPECTED_HUNKS} hunks.",
                            count = DictionaryPatcher.EXPECTED_HUNKS - result.appliedHunks,
                            examples = listOf("Matched ${result.appliedHunks} of ${DictionaryPatcher.EXPECTED_HUNKS} expected hunks")
                        )
                    }
                } catch (e: DictionaryPatcher.UnsupportedDictionaryException) {
                    items += QualityItem(
                        id = "patcher",
                        status = QualityStatus.FAIL,
                        summary = "Dictionary.kt is unsupported: matched ${e.appliedHunks}/${e.expectedHunks} hunks.",
                        count = e.expectedHunks - e.appliedHunks,
                        examples = listOf(e.message ?: "Unsupported Dictionary.kt version")
                    )
                } catch (t: Throwable) {
                    items += QualityItem(
                        id = "patcher",
                        status = QualityStatus.FAIL,
                        summary = "Dictionary.kt patcher failed: ${t.message ?: t.javaClass.simpleName}",
                        count = 1,
                        examples = listOf(t.message ?: t.javaClass.simpleName)
                    )
                }
            }
        }

        return QualityReport(
            generatedAt = generatedAt,
            items = items,
            perLang = langMetrics,
            systemFiltered = systemFiltered
        )
    }

    private fun fmtPct(v: Double): String = String.format(Locale.US, "%.1f", v)
}
