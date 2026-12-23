package com.example.engine.lens

import com.example.engine.io.SafeZipExtractor
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Inspects a GlassKeyboard project ZIP safely using staging directories so the previous working
 * engine state is never wiped if a new pick is invalid (e.g., an image file or non-engine ZIP),
 * corrupted, exceeds limits, or is cancelled.
 *
 * Emits structured status fields so the WebView can render every label cleanly in either Arabic
 * or English without re-inspecting on language switch.
 */
class ProjectInspector(
    private val projectDir: File,
    private val overridesDir: File,
    private val lexOutDir: File,
    private val workDir: File
) {
    class InvalidEngineException(val errorCode: String, message: String) : IOException(message)

    data class EngineFileStatus(
        val name: String,
        val found: Boolean,
        val statusCode: String, // found | missing | missing_optional | using_pack | built | found_pack | compile_time | merged
        val detail: String = "",
        val sizeBytes: Long = 0L,
        val wordCount: Int = 0,
        val buildMs: Long = 0L,
        val count: Int = 0,
        val path: String? = null,
        val category: String
    )

    data class InspectionReport(
        val projectName: String,
        val fileCount: Int,
        val totalExtractedBytes: Long,
        val files: List<EngineFileStatus>,
        val availableEditions: List<String>,
        val selectedEdition: String?,
        val lexiconSourceDirs: List<String>,
        val builtLexicons: List<LexGenBuilder.BuiltLexicon>,
        val seedFiles: Map<String, File>,
        val dictionaryFile: File?,
        val errors: List<String>
    )

    companion object {
        val REQUIRED_KOTLIN_FILES = listOf(
            "Dictionary.kt",
            "LexFormat.kt",
            "Norm.kt",
            "LexFiles.kt",
            "Layouts.kt",
            "Offensive.kt",
            "Background.kt"
        )
        val OPTIONAL_KOTLIN_FILES = listOf("LexGen.kt")
        val SEED_FILES = listOf("seed_ar.tsv", "seed_en.tsv")
        const val MAX_MISSING_FILE_BYTES = 200L * 1024 * 1024

        private val RECOGNIZED_PREFIXES = listOf("dict_", "ngrams_", "own_", "seed_", "lex_")

        /** Checks the first 4 bytes for ZIP local-header / empty-archive / spanned-archive magic. */
        fun hasZipMagic(header: ByteArray, length: Int): Boolean {
            if (length < 4) return false
            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            val b2 = header[2].toInt() and 0xFF
            val b3 = header[3].toInt() and 0xFF
            return b0 == 0x50 && b1 == 0x4B &&
                ((b2 == 0x03 && b3 == 0x04) ||
                    (b2 == 0x05 && b3 == 0x06) ||
                    (b2 == 0x07 && b3 == 0x08))
        }
    }

    /**
     * Validates, extracts into a staging folder, inspects, and builds lexicons BEFORE replacing
     * the previous engine state. If anything fails or is cancelled, the previous engine stays intact.
     */
    fun importProjectZip(
        input: InputStream,
        projectName: String,
        archiveSizeBytes: Long = -1L,
        preferredEdition: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, stageCode: String, detail: String) -> Unit)? = null
    ): InspectionReport {
        val buffered = BufferedInputStream(input, 64 * 1024)
        buffered.mark(16)
        val header = ByteArray(4)
        var readTotal = 0
        while (readTotal < 4) {
            val r = buffered.read(header, readTotal, 4 - readTotal)
            if (r < 0) break
            readTotal += r
        }
        buffered.reset()

        if (!hasZipMagic(header, readTotal)) {
            throw InvalidEngineException("not_zip", "Selected file is not a valid ZIP archive")
        }

        val stageProjectDir = File(projectDir.parentFile, "${projectDir.name}_stage")
        val stageOverridesDir = File(overridesDir.parentFile, "${overridesDir.name}_stage")
        val stageLexDir = File(lexOutDir.parentFile, "${lexOutDir.name}_stage")

        stageProjectDir.deleteRecursively()
        stageOverridesDir.deleteRecursively()
        stageLexDir.deleteRecursively()

        try {
            onProgress?.invoke(2, "extracting", projectName)
            var lastReportedCount = 0
            val extractRes = try {
                SafeZipExtractor.extract(
                    input = buffered,
                    destDir = stageProjectDir,
                    limits = SafeZipExtractor.Limits(
                        maxFiles = SafeZipExtractor.PROJECT_MAX_FILES,
                        maxTotalBytes = SafeZipExtractor.PROJECT_MAX_BYTES
                    ),
                    archiveSizeBytes = archiveSizeBytes,
                    isCancelled = isCancelled,
                    onProgress = { count, bytes ->
                        if (count - lastReportedCount >= 25) {
                            lastReportedCount = count
                            val pct = (2 + (count.toFloat() / 2000f * 28f).coerceAtMost(28f)).toInt()
                            onProgress?.invoke(pct, "extracting", "$count")
                        }
                    }
                )
            } catch (e: IOException) {
                if (isCancelled() || e.message?.contains("cancelled", ignoreCase = true) == true) {
                    throw StreamingLexBuilder.CancelledException()
                }
                throw e
            }

            // Reject unrelated ZIPs that contain zero Lens engine files or lexicon sources
            val stagedFiles = stageProjectDir.walkTopDown().filter { it.isFile }.toList()
            val hasEngineContent = stagedFiles.any { f ->
                f.name in REQUIRED_KOTLIN_FILES ||
                    f.name in OPTIONAL_KOTLIN_FILES ||
                    f.name in SEED_FILES ||
                    RECOGNIZED_PREFIXES.any { p -> f.name.startsWith(p) }
            }
            if (!hasEngineContent) {
                throw InvalidEngineException(
                    "not_engine_zip",
                    "ZIP does not contain Lens keyboard engine files"
                )
            }

            if (isCancelled()) throw StreamingLexBuilder.CancelledException()

            onProgress?.invoke(32, "inspecting", projectName)
            stageOverridesDir.mkdirs()
            stageLexDir.mkdirs()
            val stagedInspector = ProjectInspector(stageProjectDir, stageOverridesDir, stageLexDir, workDir)
            val report = stagedInspector.inspect(
                projectName = projectName,
                fileCount = extractRes.fileCount,
                totalExtractedBytes = extractRes.totalBytes,
                preferredEdition = preferredEdition,
                isCancelled = isCancelled,
                onProgress = { lang, idx, total, sub ->
                    val base = 35f + (idx.toFloat() / maxOf(total, 1)) * 60f
                    val pct = (base + sub * (60f / maxOf(total, 1))).toInt().coerceIn(35, 98)
                    onProgress?.invoke(pct, "building_lex", lang.uppercase())
                }
            )

            if (isCancelled()) throw StreamingLexBuilder.CancelledException()
            if (report.errors.isNotEmpty()) {
                throw InvalidEngineException("lex_build_failed", report.errors.joinToString("; "))
            }

            // Atomically swap staging dirs into live dirs with rollback if any step fails
            swapDirsAtomically(
                listOf(
                    stageProjectDir to projectDir,
                    stageOverridesDir to overridesDir,
                    stageLexDir to lexOutDir
                )
            )

            onProgress?.invoke(100, "done", projectName)

            // Re-map absolute paths in the returned report so callers see final live paths
            return inspectPathsOnly(
                projectName = report.projectName,
                fileCount = report.fileCount,
                totalExtractedBytes = report.totalExtractedBytes,
                preferredEdition = report.selectedEdition,
                builtLexicons = report.builtLexicons.map { b ->
                    b.copy(outputFile = File(lexOutDir, b.outputFile.name))
                },
                errors = report.errors
            )
        } catch (t: Throwable) {
            stageProjectDir.deleteRecursively()
            stageOverridesDir.deleteRecursively()
            stageLexDir.deleteRecursively()
            throw t
        }
    }

    /** Adds or replaces a single missing file by exact name inside private overrides storage. */
    fun addMissingFile(exactName: String, input: InputStream): File =
        writeMissingFileToDir(overridesDir, exactName, input)

    /**
     * Stages a missing/override file alongside existing overrides, rebuilds lexicons inside a
     * staging directory, and swaps BOTH overrides and lexicons into place only on full success.
     * On failure, size-limit violation, or cancel, live overrides and lexicons remain untouched.
     */
    fun addMissingFileAndRebuild(
        exactName: String,
        input: InputStream,
        projectName: String,
        preferredEdition: String,
        isCancelled: () -> Boolean = { false },
        onProgress: ((lang: String, index: Int, total: Int, subFraction: Float) -> Unit)? = null
    ): InspectionReport {
        val stageOverridesDir = File(overridesDir.parentFile, "${overridesDir.name}_stage")
        val stageLexDir = File(lexOutDir.parentFile, "${lexOutDir.name}_stage")
        stageOverridesDir.deleteRecursively()
        stageLexDir.deleteRecursively()
        try {
            if (overridesDir.isDirectory) {
                overridesDir.copyRecursively(stageOverridesDir, overwrite = true)
            } else {
                stageOverridesDir.mkdirs()
            }
            writeMissingFileToDir(stageOverridesDir, exactName, input)
            if (isCancelled()) throw StreamingLexBuilder.CancelledException()

            stageLexDir.mkdirs()
            val staged = ProjectInspector(projectDir, stageOverridesDir, stageLexDir, workDir)
            val report = staged.inspect(
                projectName = projectName,
                preferredEdition = preferredEdition,
                isCancelled = isCancelled,
                onProgress = onProgress
            )
            if (isCancelled()) throw StreamingLexBuilder.CancelledException()
            if (report.errors.isNotEmpty()) {
                throw InvalidEngineException("lex_build_failed", report.errors.joinToString("; "))
            }
            swapDirsAtomically(
                listOf(
                    stageOverridesDir to overridesDir,
                    stageLexDir to lexOutDir
                )
            )
            return inspectPathsOnly(
                projectName = report.projectName,
                fileCount = report.fileCount,
                totalExtractedBytes = report.totalExtractedBytes,
                preferredEdition = report.selectedEdition,
                builtLexicons = report.builtLexicons.map { b ->
                    b.copy(outputFile = File(lexOutDir, b.outputFile.name))
                },
                errors = emptyList()
            )
        } catch (t: Throwable) {
            stageOverridesDir.deleteRecursively()
            stageLexDir.deleteRecursively()
            throw t
        }
    }

    private fun writeMissingFileToDir(destDir: File, exactName: String, input: InputStream): File {
        require(exactName.isNotBlank() && !exactName.contains('/') && !exactName.contains('\\') && !exactName.contains("..")) {
            "Invalid file name"
        }
        destDir.mkdirs()
        val target = File(destDir, exactName)
        val tmp = File(destDir, "$exactName.tmp")
        var total = 0L
        try {
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_MISSING_FILE_BYTES) {
                        throw InvalidEngineException(
                            "file_too_large",
                            "File exceeds ${MAX_MISSING_FILE_BYTES / (1024 * 1024)} MB limit"
                        )
                    }
                    out.write(buf, 0, read)
                }
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
            return target
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /**
     * Rebuilds lexicons for [preferredEdition] inside a staging directory and swaps into
     * [lexOutDir] only if every lexicon succeeds. Leaves the previous live lexicons untouched on failure or cancel.
     */
    fun switchEdition(
        projectName: String,
        preferredEdition: String,
        isCancelled: () -> Boolean = { false },
        onProgress: ((lang: String, index: Int, total: Int, subFraction: Float) -> Unit)? = null
    ): InspectionReport {
        val stageLexDir = File(lexOutDir.parentFile, "${lexOutDir.name}_stage")
        stageLexDir.deleteRecursively()
        stageLexDir.mkdirs()
        try {
            val staged = ProjectInspector(projectDir, overridesDir, stageLexDir, workDir)
            val report = staged.inspect(
                projectName = projectName,
                preferredEdition = preferredEdition,
                isCancelled = isCancelled,
                onProgress = onProgress
            )
            if (isCancelled()) throw StreamingLexBuilder.CancelledException()
            if (report.errors.isNotEmpty()) {
                throw InvalidEngineException("lex_build_failed", report.errors.joinToString("; "))
            }
            swapDirsAtomically(listOf(stageLexDir to lexOutDir))
            return inspectPathsOnly(
                projectName = report.projectName,
                fileCount = report.fileCount,
                totalExtractedBytes = report.totalExtractedBytes,
                preferredEdition = report.selectedEdition,
                builtLexicons = report.builtLexicons.map { b ->
                    b.copy(outputFile = File(lexOutDir, b.outputFile.name))
                },
                errors = emptyList()
            )
        } catch (t: Throwable) {
            stageLexDir.deleteRecursively()
            throw t
        }
    }

    fun inspect(
        projectName: String,
        fileCount: Int = countFiles(projectDir) + countFiles(overridesDir),
        totalExtractedBytes: Long = dirSize(projectDir) + dirSize(overridesDir),
        preferredEdition: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: ((lang: String, index: Int, total: Int, subFraction: Float) -> Unit)? = null
    ): InspectionReport {
        val byName = collectByName()
        val dataDir = findRelativeDir("tools/lexicon/data")
        val publicDir = findRelativeDir("app/src/public/lexicon")
        val v2Dir = findRelativeDir("app/src/v2/lexicon")

        val availableEditions = buildList {
            if (hasFiles(publicDir)) add("public")
            if (hasFiles(v2Dir)) add("v2")
        }
        val selectedEdition = when {
            preferredEdition != null && preferredEdition in availableEditions -> preferredEdition
            "v2" in availableEditions -> "v2"
            "public" in availableEditions -> "public"
            else -> null
        }

        val sourceDirs = buildList {
            if (dataDir != null && dataDir.isDirectory) add(dataDir)
            when (selectedEdition) {
                "public" -> if (publicDir != null) add(publicDir)
                "v2" -> if (v2Dir != null) add(v2Dir)
            }
            if (overridesDir.isDirectory && hasFiles(overridesDir)) add(overridesDir)
        }

        val fallbackPacks = HashMap<String, File>()
        for (lang in LexGenBuilder.SUPPORTED_LANGS) {
            byName["lex_$lang.pack"]?.let { fallbackPacks[lang] = it }
        }

        val errors = ArrayList<String>()
        val builtLexicons = if (sourceDirs.isNotEmpty() || fallbackPacks.isNotEmpty()) {
            try {
                LexGenBuilder.buildAll(
                    outDir = lexOutDir,
                    sourceDirs = sourceDirs,
                    fallbackPacks = fallbackPacks,
                    workDir = workDir,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
            } catch (c: StreamingLexBuilder.CancelledException) {
                throw c
            } catch (t: Throwable) {
                errors += (t.message ?: "Failed to build lexicons")
                emptyList()
            }
        } else {
            emptyList()
        }

        return inspectPathsOnly(
            projectName = projectName,
            fileCount = fileCount,
            totalExtractedBytes = totalExtractedBytes,
            preferredEdition = selectedEdition,
            builtLexicons = builtLexicons,
            errors = errors
        )
    }

    private fun inspectPathsOnly(
        projectName: String,
        fileCount: Int,
        totalExtractedBytes: Long,
        preferredEdition: String?,
        builtLexicons: List<LexGenBuilder.BuiltLexicon>,
        errors: List<String>
    ): InspectionReport {
        val byName = collectByName()
        val dataDir = findRelativeDir("tools/lexicon/data")
        val publicDir = findRelativeDir("app/src/public/lexicon")
        val v2Dir = findRelativeDir("app/src/v2/lexicon")

        val availableEditions = buildList {
            if (hasFiles(publicDir)) add("public")
            if (hasFiles(v2Dir)) add("v2")
        }
        val selectedEdition = when {
            preferredEdition != null && preferredEdition in availableEditions -> preferredEdition
            "v2" in availableEditions -> "v2"
            "public" in availableEditions -> "public"
            else -> null
        }

        val sourceDirs = buildList {
            if (dataDir != null && dataDir.isDirectory) add(dataDir)
            when (selectedEdition) {
                "public" -> if (publicDir != null) add(publicDir)
                "v2" -> if (v2Dir != null) add(v2Dir)
            }
            if (overridesDir.isDirectory && hasFiles(overridesDir)) add(overridesDir)
        }

        val fallbackPacks = HashMap<String, File>()
        for (lang in LexGenBuilder.SUPPORTED_LANGS) {
            byName["lex_$lang.pack"]?.let { fallbackPacks[lang] = it }
        }

        val builtByLang = builtLexicons.associateBy { it.lang }
        val statusList = ArrayList<EngineFileStatus>()

        for (name in REQUIRED_KOTLIN_FILES) {
            val f = byName[name]
            statusList += EngineFileStatus(
                name = name,
                found = f != null,
                statusCode = if (f != null) "found" else "missing",
                sizeBytes = f?.length() ?: 0L,
                path = f?.absolutePath,
                category = "source"
            )
        }
        for (name in OPTIONAL_KOTLIN_FILES) {
            val f = byName[name]
            statusList += EngineFileStatus(
                name = name,
                found = f != null,
                statusCode = if (f != null) "found" else "missing_optional",
                sizeBytes = f?.length() ?: 0L,
                path = f?.absolutePath,
                category = "source"
            )
        }

        val seedMap = LinkedHashMap<String, File>()
        val extraSeeds = byName.keys.filter { it.startsWith("seed_") && it.endsWith(".tsv") && it !in SEED_FILES }.sorted()
        for (name in SEED_FILES + extraSeeds) {
            val f = byName[name]
            if (f != null) seedMap[name.removePrefix("seed_").removeSuffix(".tsv")] = f
            statusList += EngineFileStatus(
                name = name,
                found = f != null,
                statusCode = if (f != null) "found" else "missing",
                sizeBytes = f?.length() ?: 0L,
                path = f?.absolutePath,
                category = "seed"
            )
        }

        val extraLangs = LexGenBuilder.SUPPORTED_LANGS.filter {
            it != "ar" && it != "en" && (it in builtByLang || LexGenBuilder.findSource(sourceDirs, "dict_$it") != null)
        }
        for (lang in listOf("ar", "en") + extraLangs) {
            val dictSrc = LexGenBuilder.findSource(sourceDirs, "dict_$lang")
            val ngramsSrc = LexGenBuilder.findSource(sourceDirs, "ngrams_$lang")
            val ownCount = sourceDirs.count { File(it, "own_$lang.txt").isFile }
            val packFile = fallbackPacks[lang]
            val built = builtByLang[lang]

            statusList += EngineFileStatus(
                name = "dict_$lang",
                found = dictSrc != null,
                statusCode = when {
                    dictSrc != null -> "found_named"
                    packFile != null -> "using_pack"
                    else -> "missing"
                },
                detail = dictSrc?.name ?: packFile?.name.orEmpty(),
                sizeBytes = dictSrc?.length() ?: 0L,
                path = dictSrc?.absolutePath,
                category = "lexicon"
            )
            statusList += EngineFileStatus(
                name = "ngrams_$lang",
                found = ngramsSrc != null,
                statusCode = if (ngramsSrc != null) "found_named" else "missing",
                detail = ngramsSrc?.name.orEmpty(),
                sizeBytes = ngramsSrc?.length() ?: 0L,
                path = ngramsSrc?.absolutePath,
                category = "lexicon"
            )
            statusList += EngineFileStatus(
                name = "own_$lang.txt",
                found = ownCount > 0,
                statusCode = if (ownCount > 0) "merged" else "missing_optional",
                count = ownCount,
                category = "lexicon"
            )
            statusList += EngineFileStatus(
                name = "lex_$lang.pack",
                found = built != null || packFile != null,
                statusCode = when {
                    built != null -> "built"
                    packFile != null -> "found"
                    else -> "compile_time"
                },
                sizeBytes = built?.binBytes ?: packFile?.length() ?: 0L,
                wordCount = built?.wordCount ?: 0,
                buildMs = built?.buildTimeMs ?: 0L,
                path = built?.outputFile?.absolutePath ?: packFile?.absolutePath,
                category = "pack"
            )
        }

        return InspectionReport(
            projectName = projectName,
            fileCount = fileCount,
            totalExtractedBytes = totalExtractedBytes,
            files = statusList,
            availableEditions = availableEditions,
            selectedEdition = selectedEdition,
            lexiconSourceDirs = sourceDirs.map { it.relativeToOrSelf(projectDir).path },
            builtLexicons = builtLexicons,
            seedFiles = seedMap,
            dictionaryFile = byName["Dictionary.kt"],
            errors = errors
        )
    }

    private fun collectByName(): HashMap<String, File> {
        val byName = HashMap<String, File>()
        if (projectDir.exists()) {
            for (f in projectDir.walkTopDown().filter { it.isFile }.sortedBy { it.path.length }) {
                byName.putIfAbsent(f.name, f)
            }
        }
        if (overridesDir.exists()) {
            for (f in overridesDir.walkTopDown().filter { it.isFile }) {
                byName[f.name] = f
            }
        }
        return byName
    }

    /** Rollback-on-exception swap (not power-loss atomic across multiple filesystem renames). */
    private fun swapDirsAtomically(pairs: List<Pair<File, File>>) {
        val backups = ArrayList<Triple<File, File, Boolean>>(pairs.size)
        try {
            for ((staged, live) in pairs) {
                val old = File(live.parentFile, "${live.name}_old")
                old.deleteRecursively()
                val hadLive = live.exists()
                if (hadLive && !live.renameTo(old)) {
                    throw IOException("Failed to rotate existing directory: ${live.name}")
                }
                backups += Triple(live, old, hadLive)
                if (!staged.renameTo(live)) {
                    try {
                        staged.copyRecursively(live, overwrite = true)
                        staged.deleteRecursively()
                    } catch (e: Throwable) {
                        live.deleteRecursively()
                        throw e
                    }
                }
            }
            for ((_, old, _) in backups) {
                old.deleteRecursively()
            }
        } catch (t: Throwable) {
            for ((live, old, hadLive) in backups.asReversed()) {
                live.deleteRecursively()
                if (hadLive && old.exists()) {
                    if (!old.renameTo(live)) {
                        val copied = runCatching { old.copyRecursively(live, overwrite = true) }.getOrDefault(false)
                        if (copied) old.deleteRecursively()
                    }
                }
            }
            throw t
        }
    }

    private fun findRelativeDir(relativePath: String): File? {
        if (!projectDir.exists()) return null
        val direct = File(projectDir, relativePath)
        if (direct.isDirectory) return direct
        val children = projectDir.listFiles()?.filter { it.isDirectory } ?: return null
        for (child in children) {
            val nested = File(child, relativePath)
            if (nested.isDirectory) return nested
        }
        return null
    }

    private fun hasFiles(dir: File?): Boolean =
        dir != null && dir.isDirectory && dir.listFiles()?.any { it.isFile } == true

    private fun countFiles(dir: File): Int =
        if (!dir.exists()) 0 else dir.walkTopDown().count { it.isFile }

    private fun dirSize(dir: File): Long =
        if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}
