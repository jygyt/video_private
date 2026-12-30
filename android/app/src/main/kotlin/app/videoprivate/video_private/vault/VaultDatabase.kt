package app.videoprivate.video_private.vault

import android.content.ContentValues
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.nio.charset.StandardCharsets

interface VaultSpaceDatabase {
    fun savePlaybackHistory(keyHash: String, positionMs: Long, durationMs: Long)
    fun getPlaybackHistory(keyHash: String): Long
    fun clearPlaybackHistory()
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
                            status TEXT NOT NULL,
                            sha256_hex TEXT,
                            plaintext_size INTEGER NOT NULL,
                            duration_ms INTEGER NOT NULL DEFAULT 0,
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
                    db.execSQL("PRAGMA user_version = 1")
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
