package com.example.engine.lens

import java.io.File

/**
 * Orchestrates on-device lexicon building following LexGen.kt rules.
 * Uses [StreamingLexBuilder] (disk-backed SQLite + 64 KB streams) so large real-world archives
 * never allocate growing ByteArrays or full-file string lists in heap memory.
 */
object LexGenBuilder {
    val SUPPORTED_LANGS = listOf("ar", "en", "fr", "es", "de")
    private val EXTENSIONS = listOf(".tsv.gz", ".tsv", ".txt")

    data class BuiltLexicon(
        val lang: String,
        val outputFile: File,
        val dictSource: String,
        val ngramsSource: String?,
        val ownWordCount: Int,
        val wordCount: Int,
        val normCount: Int,
        val pairCount: Int,
        val tripleCount: Int,
        val binBytes: Long,
        val buildTimeMs: Long,
        val loadTimeMs: Long,
        val heapDeltaBytes: Long
    )

    fun findSource(dirs: List<File>, baseName: String): File? =
        dirs.asReversed()
            .flatMap { d -> EXTENSIONS.map { ext -> File(d, "$baseName$ext") } }
            .firstOrNull { it.isFile }

    /**
     * Exact port of LexGen.kt `withOwn` helper (retained for unit test verification and clarity).
     */
    fun withOwn(list: List<String>, own: List<String>): List<String> {
        val add = LinkedHashMap<String, Int>()
        for (l in own) {
            val p = l.split('\t')
            if (p[0].isNotBlank()) {
                add.putIfAbsent(p[0].trim(), p.getOrNull(1)?.trim()?.toIntOrNull() ?: 150)
            }
        }
        val known = list.mapTo(HashSet()) { it.substringBefore('\t') }
        val out = ArrayList<String>(list.size + add.size)
        val pending = add.entries.filter { it.key !in known }.sortedByDescending { it.value }.toMutableList()
        for (l in list) {
            val p = l.split('\t')
            val f = p.getOrNull(1)?.trim()?.toIntOrNull() ?: 1
            while (pending.isNotEmpty() && pending[0].value > f) {
                val e = pending.removeAt(0)
                out += "${e.key}\t${e.value}\tA"
            }
            out += if (p[0] in add) "${p[0]}\t${maxOf(f, add.getValue(p[0]))}\tA" else l
        }
        pending.forEach { out += "${it.key}\t${it.value}\tA" }
        return out
    }

    fun buildAll(
        outDir: File,
        sourceDirs: List<File>,
        fallbackPacks: Map<String, File> = emptyMap(),
        workDir: File = File(outDir.parentFile ?: outDir, "lex_work"),
        isCancelled: () -> Boolean = { false },
        onProgress: ((lang: String, index: Int, total: Int, subFraction: Float) -> Unit)? = null
    ): List<BuiltLexicon> {
        outDir.mkdirs()
        workDir.mkdirs()
        val activeLangs = SUPPORTED_LANGS.filter { lang ->
            findSource(sourceDirs, "dict_$lang") != null || fallbackPacks[lang]?.isFile == true
        }
        val results = ArrayList<BuiltLexicon>(activeLangs.size)
        activeLangs.forEachIndexed { idx, lang ->
            if (isCancelled()) throw StreamingLexBuilder.CancelledException()
            val dict = findSource(sourceDirs, "dict_$lang")
            val outFile = File(outDir, "lex_$lang.bin")
            val built = if (dict != null) {
                val ngrams = findSource(sourceDirs, "ngrams_$lang")
                val ownFiles = sourceDirs.map { File(it, "own_$lang.txt") }.filter { it.isFile }
                StreamingLexBuilder.build(
                    lang = lang,
                    dictFile = dict,
                    ngramsFile = ngrams,
                    ownFiles = ownFiles,
                    outFile = outFile,
                    workDir = workDir,
                    isCancelled = isCancelled,
                    onProgress = { f -> onProgress?.invoke(lang, idx, activeLangs.size, f) }
                )
            } else {
                val pack = fallbackPacks.getValue(lang)
                onProgress?.invoke(lang, idx, activeLangs.size, 0.2f)
                unpackPrebuilt(lang, outDir, pack).also {
                    onProgress?.invoke(lang, idx, activeLangs.size, 1f)
                }
            }
            results += built
        }
        return results
    }

    private fun unpackPrebuilt(lang: String, outDir: File, packFile: File): BuiltLexicon {
        val rt = Runtime.getRuntime()
        val heapBefore = rt.totalMemory() - rt.freeMemory()
        val start = System.nanoTime()
        val outFile = File(outDir, "lex_$lang.bin")
        val tmp = File(outDir, "lex_$lang.bin.tmp")
        packFile.inputStream().buffered(1 shl 16).use { LexPack.unpack(it, tmp) }
        if (!tmp.renameTo(outFile)) {
            outFile.delete()
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
        }
        val buildTimeMs = (System.nanoTime() - start) / 1_000_000L
        val loadStart = System.nanoTime()
        val reader = LexReader.map(outFile)
        val loadTimeMs = (System.nanoTime() - loadStart) / 1_000_000L
        val heapDelta = ((rt.totalMemory() - rt.freeMemory()) - heapBefore).coerceAtLeast(0L)

        return BuiltLexicon(
            lang = lang,
            outputFile = outFile,
            dictSource = packFile.name,
            ngramsSource = null,
            ownWordCount = 0,
            wordCount = reader.size,
            normCount = reader.normCount,
            pairCount = reader.pairCount,
            tripleCount = reader.tripleCount,
            binBytes = outFile.length(),
            buildTimeMs = buildTimeMs,
            loadTimeMs = loadTimeMs,
            heapDeltaBytes = heapDelta
        )
    }
}
