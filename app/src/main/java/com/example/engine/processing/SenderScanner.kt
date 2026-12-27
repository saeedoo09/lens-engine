package com.example.engine.processing

import com.example.data.ImportedFileEntity
import java.io.File
import java.nio.charset.Charset

/**
 * Streaming scanner that summarizes senders across imported chat files (with message counts)
 * and identifies files that carry no sender names so the user can pick only their own name(s)
 * and optionally exclude sender-less files before training.
 */
object SenderScanner {
    data class SenderStat(
        val name: String,
        val count: Int
    )

    data class NoSenderFile(
        val id: Long,
        val name: String,
        val format: String,
        val messageCount: Int
    )

    data class ScanResult(
        val senders: List<SenderStat>,
        val filesWithoutSenders: List<NoSenderFile>
    )

    fun scan(
        files: List<ImportedFileEntity>,
        isCancelled: () -> Boolean = { false }
    ): ScanResult {
        val senderCounts = HashMap<String, Int>()
        val noSenderFiles = ArrayList<NoSenderFile>()

        for (entity in files) {
            if (isCancelled()) break
            val file = File(entity.storedPath)
            if (!file.isFile) continue
            val charset = runCatching { Charset.forName(entity.encoding) }.getOrElse { EncodingDetector.detect(file) }
            val parser = ChatParserRegistry.selectParser(file, charset)
            if (parser.id == "unknown_json") continue

            var withSender = 0
            var totalMsgs = 0
            runCatching {
                parser.parseWithSender(file, charset, 0L, isCancelled) { sender, _, _ ->
                    totalMsgs++
                    val clean = sender?.trim()?.takeIf { it.isNotEmpty() }
                    if (clean != null) {
                        withSender++
                        senderCounts[clean] = (senderCounts[clean] ?: 0) + 1
                    }
                }
            }
            if (withSender == 0 && totalMsgs > 0) {
                noSenderFiles += NoSenderFile(
                    id = entity.id,
                    name = entity.fileName,
                    format = parser.id,
                    messageCount = totalMsgs
                )
            }
        }

        val sortedSenders = senderCounts.entries
            .map { SenderStat(it.key, it.value) }
            .sortedWith(compareByDescending<SenderStat> { it.count }.thenBy { it.name })

        return ScanResult(
            senders = sortedSenders,
            filesWithoutSenders = noSenderFiles
        )
    }
}
