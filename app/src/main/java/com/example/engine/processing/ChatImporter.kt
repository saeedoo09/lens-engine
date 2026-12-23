package com.example.engine.processing

import com.example.data.ImportedFileEntity
import com.example.data.TrainerDatabase
import com.example.engine.io.SafeZipExtractor
import com.example.engine.lens.ProjectInspector
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Safely imports TXT, JSON, and ZIP chat exports into private storage, enforcing the strict
 * 200-file and 100 MB post-extraction limits and blocking zip-slip / zip bombs and invalid file types.
 */
class ChatImporter(
    private val chatsDir: File,
    private val database: TrainerDatabase
) {
    class ImportValidationException(val code: String, message: String) : IOException(message)

    data class SkippedFile(
        val fileName: String,
        val reason: String
    )

    data class ImportSummary(
        val addedFiles: List<ImportedFileEntity>,
        val skippedFiles: List<SkippedFile>
    ) {
        val skippedInvalid: Int get() = skippedFiles.size
    }

    companion object {
        private val ALLOWED_EXTENSIONS = setOf("txt", "json", "zip")
    }

    suspend fun importStreams(
        items: List<Triple<String, Long, () -> InputStream?>>,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, detail: String) -> Unit)? = null
    ): ImportSummary {
        chatsDir.mkdirs()
        val existing = database.dao().getAllFiles()
        var currentCount = existing.size
        var currentBytes = existing.sumOf { it.sizeBytes }
        val added = ArrayList<ImportedFileEntity>()
        val skipped = ArrayList<SkippedFile>()

        for ((rawIndex, item) in items.withIndex()) {
            if (isCancelled()) break
            val (name, _, opener) = item
            val safeBaseName = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "chat_$rawIndex" }
            val ext = safeBaseName.substringAfterLast('.', "").lowercase()
            if (ext !in ALLOWED_EXTENSIONS) {
                skipped += SkippedFile(safeBaseName, "unsupported_extension")
                continue
            }

            onProgress?.invoke(((rawIndex.toFloat() / maxOf(items.size, 1)) * 100f).toInt(), safeBaseName)

            val stream = opener() ?: run {
                skipped += SkippedFile(safeBaseName, "open_failed")
                continue
            }
            stream.use { rawIn ->
                val bis = BufferedInputStream(rawIn, 64 * 1024)
                if (ext == "zip") {
                    bis.mark(16)
                    val hdr = ByteArray(4)
                    var read = 0
                    while (read < 4) {
                        val r = bis.read(hdr, read, 4 - read)
                        if (r < 0) break
                        read += r
                    }
                    bis.reset()
                    if (!ProjectInspector.hasZipMagic(hdr, read)) {
                        skipped += SkippedFile(safeBaseName, "invalid_zip")
                        return@use
                    }

                    val remainingFiles = (SafeZipExtractor.CHAT_MAX_FILES - currentCount).coerceAtLeast(0)
                    val remainingBytes = (SafeZipExtractor.CHAT_MAX_BYTES - currentBytes).coerceAtLeast(0L)
                    if (remainingFiles == 0) {
                        throw ImportValidationException("limit_files", "Maximum 200 files reached")
                    }

                    val tempDir = File(chatsDir, "zip_tmp_${System.nanoTime()}")
                    try {
                        val res = SafeZipExtractor.extract(
                            input = bis,
                            destDir = tempDir,
                            limits = SafeZipExtractor.Limits(
                                maxFiles = remainingFiles,
                                maxTotalBytes = remainingBytes
                            ),
                            isCancelled = isCancelled
                        )
                        for (extracted in res.extractedFiles) {
                            val innerExt = extracted.extension.lowercase()
                            if (innerExt != "txt" && innerExt != "json") {
                                extracted.delete()
                                skipped += SkippedFile("$safeBaseName/${extracted.name}", "unsupported_zip_entry")
                                continue
                            }
                            if (currentCount >= SafeZipExtractor.CHAT_MAX_FILES) {
                                throw ImportValidationException("limit_files", "Maximum 200 files reached")
                            }
                            val size = extracted.length()
                            if (currentBytes + size > SafeZipExtractor.CHAT_MAX_BYTES) {
                                throw ImportValidationException("limit_bytes", "Maximum 100 MB reached")
                            }
                            val dest = File(chatsDir, "chat_${System.nanoTime()}_${sanitizeFileName(extracted.name)}")
                            if (!extracted.renameTo(dest)) {
                                extracted.copyTo(dest, overwrite = true)
                                extracted.delete()
                            }
                            val entity = registerFile(dest, extracted.name, innerExt)
                            if (entity == null) {
                                dest.delete()
                                skipped += SkippedFile("$safeBaseName/${extracted.name}", "unsupported_json_layout")
                                continue
                            }
                            added += entity
                            currentCount++
                            currentBytes += size
                        }
                    } finally {
                        tempDir.deleteRecursively()
                    }
                } else {
                    if (currentCount >= SafeZipExtractor.CHAT_MAX_FILES) {
                        throw ImportValidationException("limit_files", "Maximum 200 files reached")
                    }
                    val dest = File(chatsDir, "chat_${System.nanoTime()}_${sanitizeFileName(safeBaseName)}")
                    val buf = ByteArray(64 * 1024)
                    var written = 0L
                    try {
                        FileOutputStream(dest).use { out ->
                            while (true) {
                                if (isCancelled()) throw IOException("Cancelled")
                                val r = bis.read(buf)
                                if (r <= 0) break
                                written += r
                                if (currentBytes + written > SafeZipExtractor.CHAT_MAX_BYTES) {
                                    throw ImportValidationException("limit_bytes", "Maximum 100 MB reached")
                                }
                                out.write(buf, 0, r)
                            }
                        }
                        if (written == 0L) {
                            dest.delete()
                            skipped += SkippedFile(safeBaseName, "empty_file")
                            return@use
                        }
                        val entity = registerFile(dest, safeBaseName, ext)
                        if (entity == null) {
                            dest.delete()
                            skipped += SkippedFile(safeBaseName, "unsupported_json_layout")
                            return@use
                        }
                        added += entity
                        currentCount++
                        currentBytes += written
                    } catch (t: Throwable) {
                        dest.delete()
                        throw t
                    }
                }
            }
        }
        return ImportSummary(added, skipped)
    }

    private suspend fun registerFile(dest: File, displayName: String, ext: String): ImportedFileEntity? {
        val charset = EncodingDetector.detect(dest)
        val parser = ChatParserRegistry.selectParser(dest, charset)
        if (parser is UnknownJsonParser) return null
        val entity = ImportedFileEntity(
            fileName = displayName,
            storedPath = dest.absolutePath,
            sizeBytes = dest.length(),
            format = parser.id,
            encoding = charset.name(),
            status = "pending"
        )
        val id = database.dao().insertFile(entity)
        return entity.copy(id = id)
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[^a-zA-Z0-9._\-\u0600-\u06FF]"""), "_").take(80)
}
