package com.example.engine.export

/**
 * Applies the approved idempotent Stage 3 patch to Lens's `Dictionary.kt` using a SEPARATE
 * read-only `trained` ConcurrentHashMap (never mixing offline trained words into `learned`,
 * `MAX_LEARNED`, `trimLearned()`, `save()`, `forget()`, `clearLearned()`, or `learnedWords()`).
 *
 * Also generates a minimal unified `.diff` preview of the exact hunks changed.
 */
object DictionaryPatcher {
    const val PATCH_MARKER = "// LENS_TRAINER_PATCH_V1"
    const val EXPECTED_HUNKS = 14

    class UnsupportedDictionaryException(
        val appliedHunks: Int,
        val expectedHunks: Int,
        message: String
    ) : IllegalStateException(message)

    data class PatchResult(
        val patchedSource: String,
        val unifiedDiff: String,
        val alreadyPatched: Boolean,
        val appliedHunks: Int
    )

    private val REQUIRED_PATCH_SNIPPETS = listOf(
        PATCH_MARKER,
        "private val trained = java.util.concurrent.ConcurrentHashMap<String, Int>()",
        "private fun wordCount(w: String): Int = maxOf(learned[w] ?: 0, trained[w] ?: 0)",
        "trainedSource()?.bufferedReader()",
        "assets/trained_\$lang.tsv"
    )

    fun patch(originalSource: String, strict: Boolean = true): PatchResult {
        val usesCrlf = originalSource.contains("\r\n")
        val normalized = originalSource.replace("\r\n", "\n")

        if (normalized.contains(PATCH_MARKER)) {
            val complete = REQUIRED_PATCH_SNIPPETS.all { normalized.contains(it) }
            if (complete) {
                return PatchResult(
                    patchedSource = originalSource,
                    unifiedDiff = "",
                    alreadyPatched = true,
                    appliedHunks = 0
                )
            }
            if (strict) {
                throw UnsupportedDictionaryException(
                    appliedHunks = 0,
                    expectedHunks = EXPECTED_HUNKS,
                    message = "Dictionary.kt contains a partial or corrupted patch marker"
                )
            }
        }

        val replacements = listOf(
            // 1. Primary constructor: add optional trainedSource parameter (defaults to null for compatibility)
            "    private val source: LexSource" to
                "    private val source: LexSource,\n    private val trainedSource: () -> java.io.InputStream? = { null }",

            // 2. Context constructor: open assets/trained_$lang.tsv into trainedSource
            "{ try { ctx.assets.open(\"seed_\$lang.tsv\") } catch (e: java.io.IOException) { null } }, LexSource { LexFiles.open(ctx, lang) })" to
                "{ try { ctx.assets.open(\"seed_\$lang.tsv\") } catch (e: java.io.IOException) { null } }, LexSource { LexFiles.open(ctx, lang) },\n        { try { ctx.assets.open(\"trained_\$lang.tsv\") } catch (e: java.io.IOException) { null } })",

            // 3. Separate trained map + helper (keeps learned strictly for user typing)
            "    private val learned = java.util.concurrent.ConcurrentHashMap<String, Int>()" to
                "    private val learned = java.util.concurrent.ConcurrentHashMap<String, Int>()\n" +
                "    $PATCH_MARKER\n" +
                "    /** Offline trained words from assets/trained_\$lang.tsv; separate from [learned] and never saved back. */\n" +
                "    private val trained = java.util.concurrent.ConcurrentHashMap<String, Int>()\n" +
                "    private fun wordCount(w: String): Int = maxOf(learned[w] ?: 0, trained[w] ?: 0)",

            // 4. shows(): offensive bypass consults trained alongside learned
            "if (blockOffensive && w.split(' ').any { Offensive.has(lang, it) && (learned[it] ?: 0) < 2 }) return false" to
                "if (blockOffensive && w.split(' ').any { Offensive.has(lang, it) && wordCount(it) < 2 }) return false",

            // 5. loadUser(): load trainedSource() into separate trained map (not learned!)
            "learned.clear(); lnorm.clear(); bigram.clear(); trigram.clear(); seedWords.clear(); bigramN.clear(); ubi.clear(); uti.clear(); dirty = 0" to
                "learned.clear(); trained.clear(); lnorm.clear(); bigram.clear(); trigram.clear(); seedWords.clear(); bigramN.clear(); ubi.clear(); uti.clear(); dirty = 0\n" +
                "        runCatching {\n" +
                "            trainedSource()?.bufferedReader()?.useLines { lines -> lines.forEach { l ->\n" +
                "                val p = l.split('\\t'); if (p.size == 2 && p[0].isNotBlank()) trained[p[0]] = p[1].toIntOrNull() ?: 1\n" +
                "            } }\n" +
                "        }",

            // 6. score(): boost from either learned or trained
            "val l = learned[word] ?: 0" to
                "val l = wordCount(word)",

            // 7. spatialCorrection(): skip auto-correcting trained words too
            "if ((learned[typed] ?: 0) >= 2 || taps.size != typed.length) return null" to
                "if (wordCount(typed) >= 2 || taps.size != typed.length) return null",

            // 8. candidates(): include trained prefix matches not already in learned
            "for ((w, c) in learned) if (c > 0 && ln(w).startsWith(p)) put(w, score(w, exactIdx(w) ?: -1, prev, prev2) + if (ln(w) == p) 60 else 0)" to
                "for ((w, c) in learned) if (c > 0 && ln(w).startsWith(p)) put(w, score(w, exactIdx(w) ?: -1, prev, prev2) + if (ln(w) == p) 60 else 0)\n" +
                "        for ((w, c) in trained) if (c > 0 && !learned.containsKey(w) && norm(w).startsWith(p)) put(w, score(w, exactIdx(w) ?: -1, prev, prev2) + if (norm(w) == p) 60 else 0)",

            // 9. correctionAny(): skip correcting trained words
            "if ((learned[typed] ?: 0) >= 2) return null" to
                "if (wordCount(typed) >= 2) return null",

            // 10. correctionAny(): normalized lookup includes trained
            "learned.keys.firstOrNull { (learned[it] ?: 0) >= 2 && ln(it) == p }?.let { return it }" to
                "learned.keys.firstOrNull { (learned[it] ?: 0) >= 2 && ln(it) == p }?.let { return it }\n" +
                "        trained.keys.firstOrNull { (trained[it] ?: 0) >= 2 && norm(it) == p }?.let { return it }",

            // 11. knows()
            "return (learned[word] ?: 0) >= 2" to
                "return wordCount(word) >= 2",

            // 12. looksRight()
            "return (learned[word] ?: 0) > 0" to
                "return wordCount(word) > 0",

            // 13. findSplit(): don't split known trained words
            "if (n < 4 || (learned[typed] ?: 0) >= 2 || (lang == \"ar\" && (learned[typed] ?: 0) >= 1)) return null" to
                "if (n < 4 || wordCount(typed) >= 2 || (lang == \"ar\" && wordCount(typed) >= 1)) return null",

            // 14. findSplit(): trained pieces rank as common
            "if ((learned[piece] ?: 0) >= 2) r = minOf(r ?: 1400, 1400)" to
                "if (wordCount(piece) >= 2) r = minOf(r ?: 1400, 1400)"
        )

        var current = normalized
        var applied = 0
        for ((target, replacement) in replacements) {
            if (current.contains(target)) {
                current = current.replaceFirst(target, replacement)
                applied++
            }
        }

        if (strict && applied != EXPECTED_HUNKS) {
            throw UnsupportedDictionaryException(
                appliedHunks = applied,
                expectedHunks = EXPECTED_HUNKS,
                message = "Unsupported Dictionary.kt version: matched $applied of $EXPECTED_HUNKS expected hunks"
            )
        }

        val finalPatched = if (usesCrlf) current.replace("\n", "\r\n") else current
        val diff = buildUnifiedDiff("a/Dictionary.kt", "b/Dictionary.kt", normalized, current, contextLines = 3)
        return PatchResult(
            patchedSource = finalPatched,
            unifiedDiff = diff,
            alreadyPatched = false,
            appliedHunks = applied
        )
    }

    /** Generates a clean minimal unified diff with 3 lines of context around each changed block. */
    fun buildUnifiedDiff(
        oldName: String,
        newName: String,
        oldText: String,
        newText: String,
        contextLines: Int = 3
    ): String {
        val a = oldText.split('\n')
        val b = newText.split('\n')
        val ops = lcsDiff(a, b)
        val changedIndices = ops.indices.filter { ops[it].type != DiffType.EQUAL }
        if (changedIndices.isEmpty()) return ""

        val ranges = ArrayList<IntRange>()
        var start = (changedIndices.first() - contextLines).coerceAtLeast(0)
        var end = (changedIndices.first() + contextLines).coerceAtMost(ops.lastIndex)
        for (i in 1 until changedIndices.size) {
            val s = (changedIndices[i] - contextLines).coerceAtLeast(0)
            val e = (changedIndices[i] + contextLines).coerceAtMost(ops.lastIndex)
            if (s <= end + 1) {
                end = maxOf(end, e)
            } else {
                ranges += start..end
                start = s
                end = e
            }
        }
        ranges += start..end

        val sb = StringBuilder()
        sb.append("--- ").append(oldName).append('\n')
        sb.append("+++ ").append(newName).append('\n')
        for (r in ranges) {
            val slice = ops.subList(r.first, r.last + 1)
            val oldStart = (slice.firstOrNull { it.oldLine >= 0 }?.oldLine ?: 0) + 1
            val newStart = (slice.firstOrNull { it.newLine >= 0 }?.newLine ?: 0) + 1
            val oldCount = slice.count { it.type != DiffType.INSERT }
            val newCount = slice.count { it.type != DiffType.DELETE }
            sb.append("@@ -").append(oldStart).append(',').append(oldCount)
                .append(" +").append(newStart).append(',').append(newCount).append(" @@\n")
            for (op in slice) {
                when (op.type) {
                    DiffType.EQUAL -> sb.append(' ').append(op.line).append('\n')
                    DiffType.DELETE -> sb.append('-').append(op.line).append('\n')
                    DiffType.INSERT -> sb.append('+').append(op.line).append('\n')
                }
            }
        }
        return sb.toString()
    }

    private enum class DiffType { EQUAL, DELETE, INSERT }
    private data class DiffOp(val type: DiffType, val line: String, val oldLine: Int, val newLine: Int)

    private fun lcsDiff(a: List<String>, b: List<String>): List<DiffOp> {
        // Fast prefix/suffix trim keeps DP small for large Dictionary.kt files
        var prefix = 0
        while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
        var suffix = 0
        while (suffix < a.size - prefix && suffix < b.size - prefix &&
            a[a.lastIndex - suffix] == b[b.lastIndex - suffix]
        ) {
            suffix++
        }

        val out = ArrayList<DiffOp>(maxOf(a.size, b.size) + 16)
        for (i in 0 until prefix) out += DiffOp(DiffType.EQUAL, a[i], i, i)

        val midA = a.subList(prefix, a.size - suffix)
        val midB = b.subList(prefix, b.size - suffix)
        val n = midA.size
        val m = midB.size

        // Use greedy anchor match when changed region is very large, else exact LCS
        if (n.toLong() * m.toLong() > 2_500_000L) {
            var i = 0
            var j = 0
            while (i < n || j < m) {
                if (i < n && j < m && midA[i] == midB[j]) {
                    out += DiffOp(DiffType.EQUAL, midA[i], prefix + i, prefix + j)
                    i++; j++
                } else {
                    if (i < n) { out += DiffOp(DiffType.DELETE, midA[i], prefix + i, -1); i++ }
                    if (j < m) { out += DiffOp(DiffType.INSERT, midB[j], -1, prefix + j); j++ }
                }
            }
        } else {
            val dp = Array(n + 1) { IntArray(m + 1) }
            for (i in n - 1 downTo 0) {
                for (j in m - 1 downTo 0) {
                    dp[i][j] = if (midA[i] == midB[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
                }
            }
            var i = 0
            var j = 0
            while (i < n && j < m) {
                when {
                    midA[i] == midB[j] -> {
                        out += DiffOp(DiffType.EQUAL, midA[i], prefix + i, prefix + j)
                        i++; j++
                    }
                    dp[i + 1][j] >= dp[i][j + 1] -> {
                        out += DiffOp(DiffType.DELETE, midA[i], prefix + i, -1)
                        i++
                    }
                    else -> {
                        out += DiffOp(DiffType.INSERT, midB[j], -1, prefix + j)
                        j++
                    }
                }
            }
            while (i < n) { out += DiffOp(DiffType.DELETE, midA[i], prefix + i, -1); i++ }
            while (j < m) { out += DiffOp(DiffType.INSERT, midB[j], -1, prefix + j); j++ }
        }

        val tailAStart = a.size - suffix
        val tailBStart = b.size - suffix
        for (k in 0 until suffix) {
            out += DiffOp(DiffType.EQUAL, a[tailAStart + k], tailAStart + k, tailBStart + k)
        }
        return out
    }
}
