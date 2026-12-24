package com.example.engine.export

import com.example.engine.train.QualityReport
import com.example.engine.train.TrainingCaps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports one self-contained ZIP ready to drop into GlassKeyboard:
 * - assets/seed_{lang}.tsv (existing seed verbatim + trained bigrams/trigrams)
 * - assets/trained_{lang}.tsv (separate trained map, never mixed into user learned)
 * - patched/Dictionary.kt (when Dictionary.kt is present in the imported project)
 * - patches/Dictionary.kt.diff (minimal unified diff preview)
 * - manifest.json (approved caps, SHA-256 checksums, counts, eval/impact summary)
 */
object ExportManager {
    class QualityGateException(
        val qualityReport: QualityReport?,
        message: String
    ) : IllegalStateException(message)

    data class ExportSummary(
        val entryNames: List<String>,
        val totalBytes: Long,
        val patchAppliedHunks: Int,
        val hasPatchedDictionary: Boolean,
        val alreadyPatchedDictionary: Boolean = false,
        val unifiedDiff: String
    )

    fun writeExportZip(
        output: OutputStream,
        trainedDir: File,
        dictionaryFile: File?,
        extraMetadata: JSONObject = JSONObject(),
        qualityReport: QualityReport? = null,
        allowQualityOverride: Boolean = false
    ): ExportSummary {
        if (qualityReport == null || !qualityReport.allPassed) {
            if (!allowQualityOverride) {
                val reason = when {
                    qualityReport == null -> "no Quality check report is available"
                    qualityReport.notRunCount > 0 -> "the Quality check has ${qualityReport.notRunCount} item(s) not run"
                    else -> "the Quality check failed ${qualityReport.failedCount} item(s)"
                }
                throw QualityGateException(
                    qualityReport,
                    "Export blocked: $reason. Run a real training with Quality check or explicitly choose Export anyway."
                )
            }
        }
        val overrideApplied = allowQualityOverride && (qualityReport == null || !qualityReport.allPassed)

        val entries = ArrayList<Pair<String, ByteArray>>()

        val tsvFiles = trainedDir.listFiles()
            ?.filter { it.isFile && (it.name.startsWith("trained_") || it.name.startsWith("seed_")) && it.name.endsWith(".tsv") }
            ?.sortedBy { it.name }
            ?: emptyList()

        for (f in tsvFiles) {
            val bytes = f.readBytes()
            entries += "assets/${f.name}" to bytes
        }

        var patchHunks = 0
        var hasPatchedDict = false
        var alreadyPatchedDict = false
        var diffText = ""
        if (dictionaryFile != null && dictionaryFile.isFile) {
            // strict = true throws UnsupportedDictionaryException if < 14 hunks match
            val patchResult = DictionaryPatcher.patch(dictionaryFile.readText(Charsets.UTF_8), strict = true)
            patchHunks = patchResult.appliedHunks
            alreadyPatchedDict = patchResult.alreadyPatched
            hasPatchedDict = true
            diffText = patchResult.unifiedDiff
            entries += "patched/Dictionary.kt" to patchResult.patchedSource.toByteArray(Charsets.UTF_8)
            if (diffText.isNotEmpty()) {
                entries += "patches/Dictionary.kt.diff" to diffText.toByteArray(Charsets.UTF_8)
            }
        }

        val manifest = JSONObject().apply {
            put("schema", "lens-trainer-export-v1")
            put("createdAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            put("contract", JSONObject().apply {
                put("separateTrainedMap", true)
                put("minWordCount", TrainingCaps.MIN_WORD_COUNT)
                put("maxTrainedWords", TrainingCaps.MAX_TRAINED_WORDS)
                put("wordScaleRange", "${TrainingCaps.TRAINED_WORD_MIN_SCALED}..${TrainingCaps.TRAINED_WORD_MAX_SCALED}")
                put("minNgramCount", TrainingCaps.MIN_NGRAM_COUNT)
                put("maxBigrams", TrainingCaps.MAX_BIGRAMS)
                put("maxTrigrams", TrainingCaps.MAX_TRIGRAMS)
                put("ngramScaleRange", "${TrainingCaps.NGRAM_MIN_SCALED}..${TrainingCaps.NGRAM_MAX_SCALED}")
                put("capMode", "new_per_language")
                put("ngramScaling", "seed_relative")
            })
            put("qualityGatePassed", qualityReport?.allPassed == true)
            put("qualityOverrideApplied", overrideApplied)
            if (qualityReport != null) {
                put("qualityCheck", qualityReport.toJson())
            } else {
                put("qualityCheck", JSONObject.NULL)
            }
            put("hasPatchedDictionary", hasPatchedDict)
            put("alreadyPatchedDictionary", alreadyPatchedDict)
            put("patchAppliedHunks", patchHunks)
            put("patchExpectedHunks", DictionaryPatcher.EXPECTED_HUNKS)
            if (extraMetadata.length() > 0) {
                put("summary", extraMetadata)
            }
            put("files", JSONArray().apply {
                for ((name, bytes) in entries) {
                    put(JSONObject().apply {
                        put("path", name)
                        put("sizeBytes", bytes.size)
                        put("sha256", sha256(bytes))
                    })
                }
            })
        }
        entries += "manifest.json" to manifest.toString(2).toByteArray(Charsets.UTF_8)

        var totalBytes = 0L
        ZipOutputStream(output).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
                totalBytes += bytes.size
            }
        }

        return ExportSummary(
            entryNames = entries.map { it.first },
            totalBytes = totalBytes,
            patchAppliedHunks = patchHunks,
            hasPatchedDictionary = hasPatchedDict,
            alreadyPatchedDictionary = alreadyPatchedDict,
            unifiedDiff = diffText
        )
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
