package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "imported_files")
data class ImportedFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fileName: String,
    val storedPath: String,
    val sizeBytes: Long,
    val format: String,
    val encoding: String,
    val status: String, // pending | processing | done | error
    val messageCount: Int = 0,
    val duplicateCount: Int = 0,
    val wordCount: Int = 0,
    val pairCount: Int = 0,
    val processedLines: Long = 0L,
    val errorCode: String? = null
)

@Entity(tableName = "word_counts", primaryKeys = ["lang", "word"])
data class WordCountEntity(
    val lang: String,
    val word: String,
    val count: Int
)

@Entity(tableName = "bigram_counts", primaryKeys = ["lang", "prev", "next"])
data class BigramCountEntity(
    val lang: String,
    val prev: String,
    val next: String,
    val count: Int
)

@Entity(tableName = "trigram_counts", primaryKeys = ["lang", "prev2", "prev", "next"])
data class TrigramCountEntity(
    val lang: String,
    val prev2: String,
    val prev: String,
    val next: String,
    val count: Int
)

@Entity(tableName = "seen_messages")
data class SeenMessageEntity(
    @PrimaryKey val hash: Long
)

@Entity(tableName = "holdout_samples")
data class HoldoutSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val lang: String,
    val prev2: String?,
    val prev: String?,
    val target: String
)

@Entity(tableName = "training_history")
data class TrainingHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateLabel: String,
    val mode: String, // dry | real
    val wordsAdded: Int,
    val bigramsAdded: Int,
    val trigramsAdded: Int,
    val resultCode: String
)

@Dao
interface TrainerDao {
    @Query("SELECT * FROM imported_files ORDER BY id ASC")
    fun observeFiles(): Flow<List<ImportedFileEntity>>

    @Query("SELECT * FROM imported_files ORDER BY id ASC")
    suspend fun getAllFiles(): List<ImportedFileEntity>

    @Query("SELECT * FROM imported_files WHERE id = :id")
    suspend fun getFileById(id: Long): ImportedFileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFile(file: ImportedFileEntity): Long

    @Query(
        "UPDATE imported_files SET status = :status, messageCount = :messages, duplicateCount = :dups, " +
            "wordCount = :words, pairCount = :pairs, processedLines = :lines, encoding = :encoding, errorCode = :errorCode " +
            "WHERE id = :id"
    )
    suspend fun updateFileProgress(
        id: Long,
        status: String,
        messages: Int,
        dups: Int,
        words: Int,
        pairs: Int,
        lines: Long,
        encoding: String,
        errorCode: String?
    )

    @Query("DELETE FROM imported_files WHERE id = :id")
    suspend fun deleteFileById(id: Long)

    @Query("DELETE FROM imported_files")
    suspend fun clearFiles()

    @Query("SELECT COUNT(*) FROM word_counts WHERE lang = :lang")
    suspend fun countUniqueWords(lang: String): Int

    @Query("SELECT COALESCE(SUM(count), 0) FROM word_counts WHERE lang = :lang")
    suspend fun sumWords(lang: String): Int

    @Query("SELECT COUNT(*) FROM word_counts WHERE lang = :lang AND count >= 5")
    suspend fun countEligibleTrainedWords(lang: String): Int

    @Query("SELECT COUNT(*) FROM bigram_counts WHERE lang = :lang")
    suspend fun countUniqueBigrams(lang: String): Int

    @Query("SELECT COUNT(*) FROM bigram_counts WHERE lang = :lang AND count >= 3")
    suspend fun countEligibleBigrams(lang: String): Int

    @Query("SELECT COUNT(*) FROM trigram_counts WHERE lang = :lang")
    suspend fun countUniqueTrigrams(lang: String): Int

    @Query("SELECT COUNT(*) FROM trigram_counts WHERE lang = :lang AND count >= 3")
    suspend fun countEligibleTrigrams(lang: String): Int

    @Query("SELECT COALESCE(SUM(messageCount), 0) FROM imported_files")
    suspend fun totalMessages(): Int

    @Query("SELECT COALESCE(SUM(duplicateCount), 0) FROM imported_files")
    suspend fun totalDuplicates(): Int

    @Query("SELECT COALESCE(SUM(wordCount), 0) FROM imported_files")
    suspend fun totalExtractedWords(): Int

    @Query("SELECT COALESCE(SUM(pairCount), 0) FROM imported_files")
    suspend fun totalExtractedPairs(): Int

    @Query("SELECT DISTINCT lang FROM word_counts ORDER BY lang ASC")
    suspend fun activeLangs(): List<String>

    @Query("SELECT word FROM word_counts WHERE lang = :lang AND count >= :minCount ORDER BY count DESC, word ASC LIMIT :limit")
    suspend fun sampleEligibleWords(lang: String, minCount: Int = 5, limit: Int = 10_000): List<String>

    @Query("SELECT * FROM word_counts WHERE lang = :lang AND count >= :minCount ORDER BY count DESC, word ASC LIMIT :limit")
    suspend fun getTopWords(lang: String, minCount: Int = 5, limit: Int = 10_000): List<WordCountEntity>

    @Query("SELECT * FROM bigram_counts WHERE lang = :lang AND count >= :minCount ORDER BY count DESC, prev ASC, next ASC LIMIT :limit")
    suspend fun getTopBigrams(lang: String, minCount: Int = 3, limit: Int = 30_000): List<BigramCountEntity>

    @Query("SELECT * FROM trigram_counts WHERE lang = :lang AND count >= :minCount ORDER BY count DESC, prev2 ASC, prev ASC, next ASC LIMIT :limit")
    suspend fun getTopTrigrams(lang: String, minCount: Int = 3, limit: Int = 20_000): List<TrigramCountEntity>

    @Query("SELECT * FROM holdout_samples ORDER BY id ASC LIMIT :limit")
    suspend fun getHoldoutSamples(limit: Int = 5_000): List<HoldoutSampleEntity>

    @Query("SELECT DISTINCT lang FROM holdout_samples ORDER BY lang ASC")
    suspend fun holdoutLangs(): List<String>

    @Query("SELECT COUNT(*) FROM holdout_samples WHERE lang = :lang")
    suspend fun countHoldoutByLang(lang: String): Int

    @Query("SELECT * FROM holdout_samples WHERE lang = :lang ORDER BY id ASC LIMIT :limit")
    suspend fun getHoldoutByLang(lang: String, limit: Int = 5_000): List<HoldoutSampleEntity>

    @Query("SELECT * FROM holdout_samples WHERE lang = :lang AND (id % :stride) = 0 ORDER BY id ASC LIMIT :limit")
    suspend fun getHoldoutByLangStrided(lang: String, stride: Int, limit: Int = 5_000): List<HoldoutSampleEntity>

    @Query("SELECT COUNT(*) FROM holdout_samples")
    suspend fun countHoldout(): Int

    @Query("DELETE FROM word_counts")
    suspend fun clearWordCounts()

    @Query("DELETE FROM bigram_counts")
    suspend fun clearBigramCounts()

    @Query("DELETE FROM trigram_counts")
    suspend fun clearTrigramCounts()

    @Query("DELETE FROM seen_messages")
    suspend fun clearSeenMessages()

    @Query("DELETE FROM holdout_samples")
    suspend fun clearHoldout()

    @Query("SELECT * FROM training_history ORDER BY id DESC")
    suspend fun getHistory(): List<TrainingHistoryEntity>

    @Insert
    suspend fun insertHistory(entry: TrainingHistoryEntity)
}

@Database(
    entities = [
        ImportedFileEntity::class,
        WordCountEntity::class,
        BigramCountEntity::class,
        TrigramCountEntity::class,
        SeenMessageEntity::class,
        HoldoutSampleEntity::class,
        TrainingHistoryEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class TrainerDatabase : RoomDatabase() {
    abstract fun dao(): TrainerDao

    companion object {
        @Volatile private var instance: TrainerDatabase? = null

        fun get(context: Context): TrainerDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                TrainerDatabase::class.java,
                "lens_trainer.db"
            )
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
                .also { instance = it }
        }
    }
}
