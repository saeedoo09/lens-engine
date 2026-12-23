package com.example.engine.train

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Creates and restores checksum-verified backup snapshots of active trained_{lang}.tsv and
 * seed_{lang}.tsv files before any real training write modifies them.
 */
class BackupManager(
    private val backupsDir: File,
    private val activeDir: File
) {
    data class FileChecksum(
        val name: String,
        val sizeBytes: Long,
        val sha256: String
    )

    data class BackupManifest(
        val id: String,
        val createdAtMs: Long,
        val files: List<FileChecksum>,
        val note: String = ""
    )

    private val latestPointer: File get() = File(backupsDir, "latest.json")

    fun createBackupAll(note: String = ""): BackupManifest {
        val allNames = activeDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
        return createBackup(allNames, note)
    }

    fun createBackup(fileNames: List<String>, note: String = ""): BackupManifest {
        backupsDir.mkdirs()
        val id = "snap_${System.currentTimeMillis()}"
        val snapDir = File(backupsDir, id)
        snapDir.mkdirs()

        val checksums = ArrayList<FileChecksum>()
        for (name in fileNames.distinct().sorted()) {
            if (name.contains('/') || name.contains('\\') || name.contains("..")) continue
            val src = File(activeDir, name)
            if (!src.isFile) continue
            val dst = File(snapDir, name)
            src.copyTo(dst, overwrite = true)
            checksums += FileChecksum(
                name = name,
                sizeBytes = dst.length(),
                sha256 = sha256(dst)
            )
        }

        val manifest = BackupManifest(
            id = id,
            createdAtMs = System.currentTimeMillis(),
            files = checksums,
            note = note
        )
        writeAtomic(File(snapDir, "manifest.json"), manifestToJson(manifest).toString())
        writeAtomic(latestPointer, JSONObject().put("id", id).toString())
        return manifest
    }

    fun latestManifest(): BackupManifest? {
        if (!latestPointer.isFile) return null
        val id = runCatching { JSONObject(latestPointer.readText()).optString("id") }.getOrNull().orEmpty()
        if (id.isBlank()) return null
        val mf = File(File(backupsDir, id), "manifest.json")
        if (!mf.isFile) return null
        return runCatching { parseManifest(JSONObject(mf.readText())) }.getOrNull()
    }

    /**
     * Verifies SHA-256 checksum of every backed-up file before swapping back into [activeDir].
     * Never deletes live files if any checksum fails.
     */
    fun restoreLatest(): BackupManifest {
        val manifest = latestManifest() ?: throw IOException("No backup snapshot available")
        val snapDir = File(backupsDir, manifest.id)
        if (!snapDir.isDirectory) throw IOException("Backup directory missing")

        // Verify all checksums strictly before touching activeDir
        for (entry in manifest.files) {
            val f = File(snapDir, entry.name)
            if (!f.isFile) throw IOException("Backup file missing: ${entry.name}")
            if (sha256(f) != entry.sha256) throw IOException("Backup checksum mismatch: ${entry.name}")
        }

        val stageDir = File(activeDir.parentFile, "${activeDir.name}_restore_stage")
        val oldDir = File(activeDir.parentFile, "${activeDir.name}_restore_old")
        stageDir.deleteRecursively()
        oldDir.deleteRecursively()
        stageDir.mkdirs()

        try {
            for (entry in manifest.files) {
                File(snapDir, entry.name).copyTo(File(stageDir, entry.name), overwrite = true)
            }
            val hadLive = activeDir.exists()
            if (hadLive && !activeDir.renameTo(oldDir)) {
                throw IOException("Could not rotate active trained directory")
            }
            if (!stageDir.renameTo(activeDir)) {
                val copied = runCatching { stageDir.copyRecursively(activeDir, overwrite = true) }.getOrDefault(false)
                if (!copied) {
                    activeDir.deleteRecursively()
                    if (hadLive && oldDir.exists()) oldDir.renameTo(activeDir)
                    throw IOException("Could not restore staged backup")
                }
                stageDir.deleteRecursively()
            }
            oldDir.deleteRecursively()
            return manifest
        } catch (t: Throwable) {
            stageDir.deleteRecursively()
            throw t
        }
    }

    private fun manifestToJson(m: BackupManifest): JSONObject = JSONObject().apply {
        put("id", m.id)
        put("createdAtMs", m.createdAtMs)
        put("note", m.note)
        put("files", JSONArray().apply {
            for (f in m.files) {
                put(JSONObject().apply {
                    put("name", f.name)
                    put("sizeBytes", f.sizeBytes)
                    put("sha256", f.sha256)
                })
            }
        })
    }

    private fun parseManifest(obj: JSONObject): BackupManifest {
        val arr = obj.optJSONArray("files") ?: JSONArray()
        val list = ArrayList<FileChecksum>(arr.length())
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            list += FileChecksum(
                name = f.getString("name"),
                sizeBytes = f.getLong("sizeBytes"),
                sha256 = f.getString("sha256")
            )
        }
        return BackupManifest(
            id = obj.getString("id"),
            createdAtMs = obj.getLong("createdAtMs"),
            files = list,
            note = obj.optString("note", "")
        )
    }

    private fun writeAtomic(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    digest.update(buf, 0, r)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
