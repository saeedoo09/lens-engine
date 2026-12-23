package com.example.engine.io

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Streams a ZIP archive into [destDir] with strict protections against zip-slip and zip bombs.
 * Counts actual uncompressed bytes as they are streamed (never trusts ZipEntry.size headers).
 */
object SafeZipExtractor {
    const val PROJECT_MAX_FILES = 20_000
    const val PROJECT_MAX_BYTES = 1L * 1024 * 1024 * 1024 // 1 GB

    const val CHAT_MAX_FILES = 200
    const val CHAT_MAX_BYTES = 100L * 1024 * 1024 // 100 MB

    private const val DEFAULT_MAX_RATIO = 100L
    private const val RATIO_CHECK_MIN_ENTRY_BYTES = 1L * 1024 * 1024 // 1 MB
    private const val RATIO_CHECK_MIN_TOTAL_BYTES = 20L * 1024 * 1024 // 20 MB

    sealed class SafetyException(message: String) : IOException(message)
    class ZipSlipException(entryName: String) : SafetyException("Blocked unsafe path in ZIP: $entryName")
    class ZipBombException(reason: String) : SafetyException("Archive exceeds safety limits: $reason")

    data class Limits(
        val maxFiles: Int,
        val maxTotalBytes: Long,
        val maxCompressionRatio: Long = DEFAULT_MAX_RATIO
    )

    data class ExtractResult(
        val fileCount: Int,
        val totalBytes: Long,
        val extractedFiles: List<File>
    )

    fun extract(
        input: InputStream,
        destDir: File,
        limits: Limits,
        archiveSizeBytes: Long = -1L,
        isCancelled: () -> Boolean = { false },
        onProgress: ((fileCount: Int, totalBytes: Long) -> Unit)? = null
    ): ExtractResult {
        if (destDir.exists()) destDir.deleteRecursively()
        if (!destDir.mkdirs()) throw IOException("Could not create extraction directory")
        val canonicalBase = destDir.canonicalPath
        val basePrefix = if (canonicalBase.endsWith(File.separator)) canonicalBase else canonicalBase + File.separator

        val buffer = ByteArray(64 * 1024)
        var fileCount = 0
        var totalBytes = 0L
        val extracted = ArrayList<File>()

        try {
            ZipInputStream(BufferedInputStream(input, 64 * 1024)).use { zis ->
                while (true) {
                    if (isCancelled()) throw IOException("Extraction cancelled")
                    val entry = zis.nextEntry ?: break
                    val rawName = entry.name ?: continue

                    if (rawName.indexOf('\u0000') >= 0 ||
                        rawName.startsWith("/") ||
                        rawName.startsWith("\\") ||
                        rawName.contains("..") && resolvesOutside(destDir, basePrefix, rawName) ||
                        hasWindowsDrivePrefix(rawName)
                    ) {
                        throw ZipSlipException(rawName)
                    }

                    val normalizedName = rawName.replace('\\', '/')
                    val target = File(destDir, normalizedName)
                    val targetCanonical = target.canonicalPath
                    if (targetCanonical != canonicalBase && !targetCanonical.startsWith(basePrefix)) {
                        throw ZipSlipException(rawName)
                    }

                    if (entry.isDirectory) {
                        if (!target.exists() && !target.mkdirs()) {
                            throw IOException("Failed to create directory: ${target.name}")
                        }
                        zis.closeEntry()
                        continue
                    }

                    if (++fileCount > limits.maxFiles) {
                        throw ZipBombException("too many files (limit ${limits.maxFiles})")
                    }

                    target.parentFile?.let { parent ->
                        val parentCanonical = parent.canonicalPath
                        if (parentCanonical != canonicalBase && !parentCanonical.startsWith(basePrefix)) {
                            throw ZipSlipException(rawName)
                        }
                        if (!parent.exists() && !parent.mkdirs()) {
                            throw IOException("Failed to create parent directory for ${target.name}")
                        }
                    }

                    var entryBytes = 0L
                    val compressedSize = entry.compressedSize
                    FileOutputStream(target).use { out ->
                        while (true) {
                            if (isCancelled()) throw IOException("Extraction cancelled")
                            val read = zis.read(buffer)
                            if (read <= 0) break
                            entryBytes += read
                            totalBytes += read
                            if (totalBytes > limits.maxTotalBytes) {
                                throw ZipBombException("extracted size exceeds ${limits.maxTotalBytes / (1024 * 1024)} MB")
                            }
                            if (compressedSize > 0L &&
                                entryBytes > RATIO_CHECK_MIN_ENTRY_BYTES &&
                                entryBytes / compressedSize > limits.maxCompressionRatio
                            ) {
                                throw ZipBombException("suspicious compression ratio in $rawName")
                            }
                            if (compressedSize <= 0L &&
                                archiveSizeBytes > 0L &&
                                totalBytes > RATIO_CHECK_MIN_TOTAL_BYTES &&
                                totalBytes / archiveSizeBytes > limits.maxCompressionRatio
                            ) {
                                throw ZipBombException("suspicious archive compression ratio")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    zis.closeEntry()
                    extracted += target
                    onProgress?.invoke(fileCount, totalBytes)
                }
            }
            return ExtractResult(fileCount, totalBytes, extracted)
        } catch (t: Throwable) {
            destDir.deleteRecursively()
            throw t
        }
    }

    private fun resolvesOutside(destDir: File, basePrefix: String, rawName: String): Boolean {
        val candidate = File(destDir, rawName.replace('\\', '/')).canonicalPath
        return candidate != destDir.canonicalPath && !candidate.startsWith(basePrefix)
    }

    private fun hasWindowsDrivePrefix(name: String): Boolean =
        name.length >= 2 && name[0].isLetter() && name[1] == ':'
}
