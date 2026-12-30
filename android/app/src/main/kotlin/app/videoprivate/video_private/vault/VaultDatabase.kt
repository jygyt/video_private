package app.videoprivate.video_private.vault

import android.content.ContentValues
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

data class VaultItemRecord(
    val id: String,
    val fileUuid: String,
    val displayName: String,
    val ext: String,
    val mime: String,
    val plaintextSize: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val subtitleCount: Int,
    val hasThumbnail: Boolean,
    val sha256Hex: String,
    val createdAt: Long
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id,
        "name" to displayName,
        "ext" to ext,
        "mime" to mime,
        "size" to plaintextSize,
        "durationMs" to durationMs,
        "width" to width,
        "height" to height,
        "subtitleCount" to subtitleCount,
        "hasThumbnail" to hasThumbnail,
        "createdAt" to createdAt
    )
}

interface VaultSpaceDatabase {
    fun savePlaybackHistory(keyHash: String, positionMs: Long, durationMs: Long)
    fun getPlaybackHistory(keyHash: String): Long
    fun clearPlaybackHistory()
    fun upsertImportJob(
        jobId: String,
        targetUuid: String,
        state: String,
        sha256Hex: String?,
        expectedSize: Long?
    )
    fun commitVaultItem(jobId: String, item: VaultItemRecord)
    fun listVaultItems(): List<VaultItemRecord>
    fun getVaultItem(itemId: String): VaultItemRecord?
    fun closeAndCheckpoint()
}

typealias VaultDatabaseOpener = (dbFile: File, dbKey: ByteArray) -> VaultSpaceDatabase

class SqlCipherSpaceDatabase private constructor(
    private val db: SQLiteDatabase
) : VaultSpaceDatabase {

    override fun savePlaybackHistory(keyHash: String, positionMs: Long, durationMs: Long) {
        if (durationMs > 0 && durationMs - positionMs <= 2_000L) {
            db.delete("playback_history", "key_hash = ?", arrayOf(keyHash))
            return
        }
        val values = ContentValues().apply {
            put("key_hash", keyHash)
            put("position_ms", positionMs.coerceAtLeast(0L))
            put("duration_ms", durationMs.coerceAtLeast(0L))
            put("updated_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict(
            "playback_history",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    override fun getPlaybackHistory(keyHash: String): Long {
        db.rawQuery(
            "SELECT position_ms FROM playback_history WHERE key_hash = ? LIMIT 1",
            arrayOf(keyHash)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    override fun clearPlaybackHistory() {
        db.delete("playback_history", null, null)
    }

    override fun upsertImportJob(
        jobId: String,
        targetUuid: String,
        state: String,
        sha256Hex: String?,
        expectedSize: Long?
    ) {
        val values = ContentValues().apply {
            put("job_id", jobId)
            put("target_uuid", targetUuid)
            put("state", state)
            put("sha256_hex", sha256Hex)
            put("expected_size", expectedSize)
            put("updated_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("import_jobs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun commitVaultItem(jobId: String, item: VaultItemRecord) {
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", item.id)
                put("file_uuid", item.fileUuid)
                put("display_name", item.displayName)
                put("ext", item.ext)
                put("mime", item.mime)
                put("status", "COMMITTED")
                put("sha256_hex", item.sha256Hex)
                put("plaintext_size", item.plaintextSize)
                put("duration_ms", item.durationMs)
                put("width", item.width)
                put("height", item.height)
                put("subtitle_count", item.subtitleCount)
                put("has_thumbnail", if (item.hasThumbnail) 1 else 0)
                put("created_at", item.createdAt)
            }
            db.insertWithOnConflict("vault_items", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            val jobUpdate = ContentValues().apply {
                put("state", "COMMITTED")
                put("sha256_hex", item.sha256Hex)
                put("expected_size", item.plaintextSize)
                put("updated_at", System.currentTimeMillis())
            }
            db.update("import_jobs", jobUpdate, "job_id = ?", arrayOf(jobId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun listVaultItems(): List<VaultItemRecord> {
        val out = mutableListOf<VaultItemRecord>()
        db.rawQuery(
            """
            SELECT id, file_uuid, display_name, ext, mime, plaintext_size,
                   duration_ms, width, height, subtitle_count, has_thumbnail,
                   sha256_hex, created_at
            FROM vault_items
            WHERE status = 'COMMITTED'
            ORDER BY created_at DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(readItemRow(cursor))
            }
        }
        return out
    }

    override fun getVaultItem(itemId: String): VaultItemRecord? {
        db.rawQuery(
            """
            SELECT id, file_uuid, display_name, ext, mime, plaintext_size,
                   duration_ms, width, height, subtitle_count, has_thumbnail,
                   sha256_hex, created_at
            FROM vault_items
            WHERE id = ? AND status = 'COMMITTED'
            LIMIT 1
            """.trimIndent(),
            arrayOf(itemId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) readItemRow(cursor) else null
        }
    }

    private fun readItemRow(cursor: android.database.Cursor): VaultItemRecord = VaultItemRecord(
        id = cursor.getString(0),
        fileUuid = cursor.getString(1),
        displayName = cursor.getString(2),
        ext = cursor.getString(3),
        mime = cursor.getString(4),
        plaintextSize = cursor.getLong(5),
        durationMs = cursor.getLong(6),
        width = cursor.getInt(7),
        height = cursor.getInt(8),
        subtitleCount = cursor.getInt(9),
        hasThumbnail = cursor.getInt(10) != 0,
        sha256Hex = cursor.getString(11) ?: "",
        createdAt = cursor.getLong(12)
    )

    override fun closeAndCheckpoint() {
        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { }
        }
        runCatching { db.close() }
    }

    companion object {
        @Volatile
        private var nativeLoaded = false

        private fun ensureNativeLoaded() {
            if (!nativeLoaded) {
                synchronized(this) {
                    if (!nativeLoaded) {
                        System.loadLibrary("sqlcipher")
                        nativeLoaded = true
                    }
                }
            }
        }

        fun open(dbFile: File, dbKey: ByteArray): VaultSpaceDatabase {
            require(dbKey.size == 32) { "Database key must be 32 bytes" }
            ensureNativeLoaded()
            dbFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IllegalStateException("Cannot create space database directory")
                }
            }
            val rawHexKey = toSqlCipherRawKeyBytes(dbKey)
            return try {
                val db = SQLiteDatabase.openOrCreateDatabase(dbFile, rawHexKey, null, null)
                try {
                    configureAndMigrate(db)
                    SqlCipherSpaceDatabase(db)
                } catch (e: Exception) {
                    runCatching { db.close() }
                    throw e
                }
            } finally {
                VaultCrypto.wipe(rawHexKey)
            }
        }

        private fun configureAndMigrate(db: SQLiteDatabase) {
            db.rawQuery("PRAGMA journal_mode=WAL", null).use { }
            db.execSQL("PRAGMA synchronous=FULL")
            db.execSQL("PRAGMA foreign_keys=ON")
            val version = db.rawQuery("PRAGMA user_version", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
            if (version < 1) {
                db.beginTransaction()
                try {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS space_meta (
                            key TEXT PRIMARY KEY NOT NULL,
                            value TEXT NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS playback_history (
                            key_hash TEXT PRIMARY KEY NOT NULL,
                            position_ms INTEGER NOT NULL,
                            duration_ms INTEGER NOT NULL,
                            updated_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS vault_items (
                            id TEXT PRIMARY KEY NOT NULL,
                            file_uuid TEXT NOT NULL UNIQUE,
                            display_name TEXT NOT NULL DEFAULT '',
                            ext TEXT NOT NULL DEFAULT '',
                            mime TEXT NOT NULL DEFAULT 'video/mp4',
                            status TEXT NOT NULL,
                            sha256_hex TEXT,
                            plaintext_size INTEGER NOT NULL,
                            duration_ms INTEGER NOT NULL DEFAULT 0,
                            width INTEGER NOT NULL DEFAULT 0,
                            height INTEGER NOT NULL DEFAULT 0,
                            subtitle_count INTEGER NOT NULL DEFAULT 0,
                            has_thumbnail INTEGER NOT NULL DEFAULT 0,
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS import_jobs (
                            job_id TEXT PRIMARY KEY NOT NULL,
                            target_uuid TEXT NOT NULL UNIQUE,
                            state TEXT NOT NULL,
                            source_ref TEXT,
                            sha256_hex TEXT,
                            expected_size INTEGER,
                            updated_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL("PRAGMA user_version = 2")
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } else if (version == 1) {
                db.beginTransaction()
                try {
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN display_name TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN ext TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN mime TEXT NOT NULL DEFAULT 'video/mp4'")
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN width INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN height INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN subtitle_count INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE vault_items ADD COLUMN has_thumbnail INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("PRAGMA user_version = 2")
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }

        private fun toSqlCipherRawKeyBytes(key: ByteArray): ByteArray {
            val hex = StringBuilder(2 + key.size * 2 + 1)
            hex.append("x'")
            for (b in key) {
                val v = b.toInt() and 0xFF
                hex.append(HEX_CHARS[v ushr 4])
                hex.append(HEX_CHARS[v and 0x0F])
            }
            hex.append('\'')
            val chars = CharArray(hex.length)
            hex.getChars(0, hex.length, chars, 0)
            hex.setLength(0)
            return try {
                VaultCrypto.charsToUtf8(chars)
            } finally {
                VaultCrypto.wipe(chars)
            }
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
