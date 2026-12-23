package com.example.engine.port

import com.example.data.HoldoutSampleEntity
import com.example.engine.lens.LexReader
import com.example.engine.lens.Norm

/**
 * Pure Kotlin port of Lens Dictionary.kt scoring for on-device Try Engine preview and honest
 * Before/After holdout evaluation. Clearly NOT the keyboard APK itself.
 *
 * Parity points with Dictionary.kt:
 * - OWN = 12 added to seed/trained bigrams and trigrams
 * - Trigram scores multiplied by 4 when prev2 + prev are supplied
 * - Context lookups normalized via Norm.of(lang, ...)
 * - Deterministic tie-break: score DESC, word ASC, distinctBy norm(word)
 * - Prefix completion consults both the compiled LexReader and the separate [overlay].trainedWords
 */
class EnginePort(
    val lang: String,
    private val lex: LexReader,
    private val overlay: TrainedLexiconStore = TrainedLexiconStore(lang)
) {
    companion object {
        const val START = "^"
        const val OWN = 12
    }

    data class EvalResult(
        val total: Int,
        val top1Hits: Int,
        val top3Hits: Int
    ) {
        val top1Rate: Double get() = if (total == 0) 0.0 else (top1Hits * 100.0) / total
        val top3Rate: Double get() = if (total == 0) 0.0 else (top3Hits * 100.0) / total
    }

    private fun nk(s: String): String = Norm.of(lang, s)
    private fun k3(prev2: String, prev: String): String = "${nk(prev2)} ${nk(prev)}"
    private fun lowKey(w: String): String = String(CharArray(w.length) { Character.toLowerCase(w[it]) })
    private fun exactIdx(w: String): Int = lex.exact(lowKey(w))
    private fun known(n: String): Boolean = lex.find(n) >= 0
    private fun core(i: Int): Boolean = lex.tier(i) == 0

    private fun wordCount(w: String): Int = overlay.trainedWords[w] ?: 0

    fun knows(word: String): Boolean {
        if (word.isEmpty()) return false
        if (exactIdx(word) >= 0 || known(nk(word))) return true
        return wordCount(word) >= 2
    }

    fun looksRight(word: String): Boolean {
        if (word.isEmpty() || word.any { it.isDigit() } || word.none { it.isLetter() }) return true
        if (exactIdx(word) >= 0) return true
        val p = nk(word)
        if (p.length < 2 || known(p)) return true
        return wordCount(word) > 0
    }

    /** Exact port of Dictionary.predictions(prev, n, prev2). */
    fun predictions(prev: String?, n: Int = 3, prev2: String? = null): List<String> {
        val score = HashMap<String, Int>()
        val ck = if (prev.isNullOrBlank()) START else nk(prev)
        overlay.seedBigrams[ck]?.forEach { (w, c) -> score[w] = c + OWN }

        val u = if (prev.isNullOrBlank()) -1 else lex.find(ck)
        if (u >= 0 || prev.isNullOrBlank()) {
            lex.pairs(u) { i, v ->
                val w = lex.word(i)
                if ((score[w] ?: 0) < v) score[w] = v
            }
        }

        if (!prev.isNullOrBlank() && !prev2.isNullOrBlank()) {
            val t = HashMap<String, Int>()
            overlay.seedTrigrams[k3(prev2, prev)]?.forEach { (w, c) -> t[w] = c + OWN }
            val u1 = lex.find(nk(prev2))
            val u2 = lex.find(ck)
            if (u1 >= 0 && u2 >= 0) {
                lex.triples(u1, u2) { i, v ->
                    val w = lex.word(i)
                    if ((t[w] ?: 0) < v) t[w] = v
                }
            }
            t.forEach { (w, c) -> score[w] = (score[w] ?: 0) + c * 4 }
        }

        return score.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .distinctBy { nk(it.key) }
            .take(n)
            .map { it.key }
    }

    /** Port of Dictionary.score(word, idx, prev, prev2) consulting the separate trained map. */
    private fun scoreWord(word: String, idx: Int, prev: String?, prev2: String?): Int {
        var s = if (idx >= 0) lex.freq(idx) else 120
        val t = wordCount(word)
        if (t > 0) s += minOf(40 + t * 12, 140)
        if (!prev.isNullOrBlank()) {
            val bFollow = followBigramStrength(prev, word, idx)
            if (bFollow > 0) s += 80 + minOf(bFollow * 15, 120)
        }
        if (!prev.isNullOrBlank() && !prev2.isNullOrBlank()) {
            val tFollow = followTrigramStrength(prev2, prev, word, idx)
            if (tFollow > 0) s += 60 + minOf(tFollow * 12, 100)
        }
        return s
    }

    private fun followBigramStrength(prev: String, word: String, idx: Int): Int {
        val ck = nk(prev)
        val wn = nk(word)
        var best = 0
        overlay.seedBigrams[ck]?.forEach { (cand, c) ->
            if (nk(cand) == wn && c > best) best = c
        }
        val u0 = lex.find(ck)
        if (u0 >= 0) {
            val targetU = if (idx >= 0) lex.normOf(idx) else lex.find(wn)
            if (targetU >= 0) {
                lex.pairs(u0) { i, v -> if (lex.normOf(i) == targetU && v > best) best = v }
            }
        }
        return best
    }

    private fun followTrigramStrength(prev2: String, prev: String, word: String, idx: Int): Int {
        val tk = k3(prev2, prev)
        val wn = nk(word)
        var best = 0
        overlay.seedTrigrams[tk]?.forEach { (cand, c) ->
            if (nk(cand) == wn && c > best) best = c
        }
        val u1 = lex.find(nk(prev2))
        val u2 = lex.find(nk(prev))
        if (u1 >= 0 && u2 >= 0) {
            val targetU = if (idx >= 0) lex.normOf(idx) else lex.find(wn)
            if (targetU >= 0) {
                lex.triples(u1, u2) { i, v -> if (lex.normOf(i) == targetU && v > best) best = v }
            }
        }
        return best
    }

    /** Port of Dictionary.candidates(typed, prev, n, prev2) for prefix completion. */
    fun candidates(typed: String, prev: String?, n: Int = 3, prev2: String? = null): List<String> {
        if (typed.isBlank()) return predictions(prev, n, prev2)
        val p = nk(typed)
        if (p.isEmpty()) return emptyList()

        val best = HashMap<String, Int>()
        fun put(w: String, s: Int) {
            if ((best[w] ?: Int.MIN_VALUE) < s) best[w] = s
        }

        val (lo, hi) = lex.prefixRange(p)
        fun consider(idx: Int, len: Int) {
            if (len != p.length && !core(idx)) return
            val w = lex.word(idx)
            var s = scoreWord(w, idx, prev, prev2)
            if (len == p.length) s += 60 else s -= (len - p.length) * 2
            put(w, s)
        }

        if (lex.wordsIn(lo, hi) <= LexReader.BIG_PREFIX) {
            for (u in lo until hi) {
                val len = lex.normLength(u)
                for (idx in lex.group(u)) consider(idx, len)
            }
        } else {
            val top = lex.prefixTop(p)
            if (top != null) {
                for (idx in top) consider(idx, lex.normLength(lex.normOf(idx)))
            } else {
                var visited = 0
                for (u in lo until hi) {
                    val len = lex.normLength(u)
                    for (idx in lex.group(u)) {
                        consider(idx, len)
                        if (++visited >= 200) break
                    }
                    if (visited >= 200) break
                }
            }
        }

        for ((w, c) in overlay.trainedWords) {
            if (c > 0) {
                val nw = nk(w)
                if (nw.startsWith(p)) {
                    put(w, scoreWord(w, exactIdx(w), prev, prev2) + if (nw == p) 60 else 0)
                }
            }
        }

        if (!prev.isNullOrBlank()) {
            val ctxWords = HashSet<String>()
            overlay.seedBigrams[nk(prev)]?.keys?.let { ctxWords += it }
            if (!prev2.isNullOrBlank()) overlay.seedTrigrams[k3(prev2, prev)]?.keys?.let { ctxWords += it }
            for (w in ctxWords) {
                val nw = nk(w)
                if (nw.startsWith(p)) {
                    put(w, scoreWord(w, exactIdx(w), prev, prev2) + if (nw == p) 60 else 0)
                }
            }
        }

        return best.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { matchCase(typed, it.key) }
            .distinctBy { nk(it) }
            .take(n)
    }

    /** Evaluates top-1 and top-3 prediction hit rates over held-out samples. */
    fun evaluate(samples: List<HoldoutSampleEntity>): EvalResult {
        var total = 0
        var top1 = 0
        var top3 = 0
        for (sample in samples) {
            if (sample.lang != lang) continue
            val targetNorm = nk(sample.target)
            if (targetNorm.isEmpty()) continue
            val preds = predictions(prev = sample.prev, n = 3, prev2 = sample.prev2)
            total++
            val hitIdx = preds.indexOfFirst { nk(it) == targetNorm }
            if (hitIdx == 0) top1++
            if (hitIdx in 0..2) top3++
        }
        return EvalResult(total = total, top1Hits = top1, top3Hits = top3)
    }

    private fun matchCase(typed: String, w: String): String =
        if (lang != "ar" && typed.isNotEmpty() && typed[0].isUpperCase()) {
            w.replaceFirstChar { it.uppercase() }
        } else w
}
