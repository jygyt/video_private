package app.videoprivate.video_private.vault

import android.content.ContentValues
import app.videoprivate.video_private.nas.NasProtocol
import app.videoprivate.video_private.nas.NasServerConfig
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
    val createdAt: Long,
    val status: String = "COMMITTED",
    val sourceUri: String? = null,
    val sourceDeleteState: String = "KEPT",
    val sourceIndexState: String = "NOT_APPLICABLE",
    val folderName: String = ""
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
        "createdAt" to createdAt,
        "status" to status,
        "canDeleteOriginal" to (status == "COMMITTED" && !sourceUri.isNullOrBlank() && sourceDeleteState == "KEPT"),
        "sourceDeleteState" to sourceDeleteState,
        "sourceIndexState" to sourceIndexState,
        "folder" to folderName
    )
}

data class ImportJobRecord(
    val jobId: String,
    val targetUuid: String,
    val state: String,
    val sha256Hex: String?,
    val expectedSize: Long?,
    val updatedAt: Long
)

data class DeleteRequestRecord(
    val requestId: String,
    val itemId: String,
    val sourceUri: String,
    val state: String,
    val deleteOutcome: String,
    val indexOutcome: String,
    val reason: String,
    val updatedAt: Long
)

interface VaultSpaceDatabase {
    var pendingPickerId: String?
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
    fun listPendingImportJobs(): List<ImportJobRecord>
    fun commitVaultItem(jobId: String, item: VaultItemRecord)
    fun upsertRebuiltVaultItem(item: VaultItemRecord)
    fun updateVaultItemStatus(itemId: String, status: String)
    fun updateVaultItemDeleteState(itemId: String, deleteState: String, indexState: String)
    fun renameVaultItem(itemId: String, newDisplayName: String): Boolean
    fun deleteVaultItem(itemId: String): Boolean
    fun listVaultFolders(): List<String>
    fun createVaultFolder(name: String)
    fun renameVaultFolder(oldName: String, newName: String)
    fun deleteVaultFolder(name: String)
    fun moveVaultItemsToFolder(itemIds: List<String>, folderName: String): Int
    fun listVaultItems(): List<VaultItemRecord>
    fun listAllVaultItems(): List<VaultItemRecord>
    fun getVaultItem(itemId: String): VaultItemRecord?
    fun findCommittedBySha256AndSize(sha256Hex: String, plaintextSize: Long): VaultItemRecord?
    fun upsertDeleteRequest(request: DeleteRequestRecord)
    fun getDeleteRequest(requestId: String): DeleteRequestRecord?
    fun listPendingDeleteRequests(): List<DeleteRequestRecord>
    fun listNasServers(): List<NasServerConfig>
    fun getNasServer(serverId: String): NasServerConfig?
    fun upsertNasServer(server: NasServerConfig)
    fun deleteNasServer(serverId: String)
    fun closeAndCheckpoint()
}

typealias VaultDatabaseOpener = (dbFile: File, dbKey: ByteArray) -> VaultSpaceDatabase

class SqlCipherSpaceDatabase private constructor(
    private val db: SQLiteDatabase
) : VaultSpaceDatabase {

    override var pendingPickerId: String?
        get() = db.rawQuery(
            "SELECT value FROM space_meta WHERE key = 'pending_picker'",
            null
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        set(value) {
            if (value == null) {
                db.delete("space_meta", "key = 'pending_picker'", null)
            } else {
                val row = ContentValues().apply {
                    put("key", "pending_picker")
                    put("value", value)
                }
                check(db.insertWithOnConflict("space_meta", null, row, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            }
        }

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

    override fun listPendingImportJobs(): List<ImportJobRecord> {
        val out = mutableListOf<ImportJobRecord>()
        db.rawQuery(
            """
            SELECT job_id, target_uuid, state, sha256_hex, expected_size, updated_at
            FROM import_jobs
            WHERE state NOT IN ('COMMITTED', 'COMPLETED')
            ORDER BY updated_at ASC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    ImportJobRecord(
                        jobId = cursor.getString(0),
                        targetUuid = cursor.getString(1),
                        state = cursor.getString(2),
                        sha256Hex = if (cursor.isNull(3)) null else cursor.getString(3),
                        expectedSize = if (cursor.isNull(4)) null else cursor.getLong(4),
                        updatedAt = cursor.getLong(5)
                    )
                )
            }
        }
        return out
    }

    override fun commitVaultItem(jobId: String, item: VaultItemRecord) {
        db.beginTransaction()
        try {
            val values = itemContentValues(item.copy(status = "COMMITTED"))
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

    override fun upsertRebuiltVaultItem(item: VaultItemRecord) {
        // Rebuilt items never inherit source delete authorization.
        val sanitized = item.copy(
            status = "COMMITTED",
            sourceUri = null,
            sourceDeleteState = "KEPT",
            sourceIndexState = "NOT_APPLICABLE"
        )
        db.insertWithOnConflict(
            "vault_items",
            null,
            itemContentValues(sanitized),
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    override fun updateVaultItemStatus(itemId: String, status: String) {
        val values = ContentValues().apply { put("status", status) }
        db.update("vault_items", values, "id = ?", arrayOf(itemId))
    }

    override fun updateVaultItemDeleteState(itemId: String, deleteState: String, indexState: String) {
        val values = ContentValues().apply {
            put("source_delete_state", deleteState)
            put("source_index_state", indexState)
        }
        db.update("vault_items", values, "id = ?", arrayOf(itemId))
    }

    override fun renameVaultItem(itemId: String, newDisplayName: String): Boolean {
        val values = ContentValues().apply { put("display_name", newDisplayName) }
        return db.update("vault_items", values, "id = ? AND status = 'COMMITTED'", arrayOf(itemId)) > 0
    }

    override fun deleteVaultItem(itemId: String): Boolean {
        db.beginTransaction()
        return try {
            db.delete("delete_requests", "item_id = ?", arrayOf(itemId))
            val removed = db.delete("vault_items", "id = ?", arrayOf(itemId)) > 0
            db.setTransactionSuccessful()
            removed
        } finally {
            db.endTransaction()
        }
    }

    override fun listVaultFolders(): List<String> {
        val out = mutableListOf<String>()
        db.rawQuery(
            """
            SELECT name FROM vault_folders
            UNION
            SELECT DISTINCT folder_name FROM vault_items WHERE status = 'COMMITTED' AND folder_name != ''
            ORDER BY 1 COLLATE NOCASE ASC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val n = cursor.getString(0)?.trim().orEmpty()
                if (n.isNotEmpty()) out.add(n)
            }
        }
        return out
    }

    override fun createVaultFolder(name: String) {
        val values = ContentValues().apply {
            put("name", name)
            put("created_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("vault_folders", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override fun renameVaultFolder(oldName: String, newName: String) {
        db.beginTransaction()
        try {
            val ins = ContentValues().apply {
                put("name", newName)
                put("created_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("vault_folders", null, ins, SQLiteDatabase.CONFLICT_IGNORE)
            if (oldName != newName) {
                db.delete("vault_folders", "name = ?", arrayOf(oldName))
            }
            val upd = ContentValues().apply { put("folder_name", newName) }
            db.update("vault_items", upd, "folder_name = ?", arrayOf(oldName))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun deleteVaultFolder(name: String) {
        db.beginTransaction()
        try {
            db.delete("vault_folders", "name = ?", arrayOf(name))
            val upd = ContentValues().apply { put("folder_name", "") }
            db.update("vault_items", upd, "folder_name = ?", arrayOf(name))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun moveVaultItemsToFolder(itemIds: List<String>, folderName: String): Int {
        if (itemIds.isEmpty()) return 0
        db.beginTransaction()
        return try {
            if (folderName.isNotEmpty()) {
                val ins = ContentValues().apply {
                    put("name", folderName)
                    put("created_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict("vault_folders", null, ins, SQLiteDatabase.CONFLICT_IGNORE)
            }
            val upd = ContentValues().apply { put("folder_name", folderName) }
            var moved = 0
            for (id in itemIds) {
                moved += db.update("vault_items", upd, "id = ? AND status = 'COMMITTED'", arrayOf(id))
            }
            db.setTransactionSuccessful()
            moved
        } finally {
            db.endTransaction()
        }
    }

    override fun listVaultItems(): List<VaultItemRecord> = queryItems("WHERE status = 'COMMITTED'")

    override fun listAllVaultItems(): List<VaultItemRecord> = queryItems("")

    override fun getVaultItem(itemId: String): VaultItemRecord? {
        val out = queryItems("WHERE id = ? AND status = 'COMMITTED'", arrayOf(itemId), limit = 1)
        return out.firstOrNull()
    }

    override fun findCommittedBySha256AndSize(sha256Hex: String, plaintextSize: Long): VaultItemRecord? {
        if (sha256Hex.isEmpty()) return null
        val out = queryItems(
            "WHERE status = 'COMMITTED' AND sha256_hex = ? AND plaintext_size = ?",
            arrayOf(sha256Hex, plaintextSize.toString()),
            limit = 1
        )
        return out.firstOrNull()
    }

    override fun upsertDeleteRequest(request: DeleteRequestRecord) {
        val values = ContentValues().apply {
            put("request_id", request.requestId)
            put("item_id", request.itemId)
            put("source_uri", request.sourceUri)
            put("state", request.state)
            put("delete_outcome", request.deleteOutcome)
            put("index_outcome", request.indexOutcome)
            put("reason", request.reason)
            put("updated_at", request.updatedAt)
        }
        db.insertWithOnConflict("delete_requests", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun getDeleteRequest(requestId: String): DeleteRequestRecord? {
        db.rawQuery(
            """
            SELECT request_id, item_id, source_uri, state, delete_outcome, index_outcome, reason, updated_at
            FROM delete_requests
            WHERE request_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(requestId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) readDeleteRow(cursor) else null
        }
    }

    override fun listPendingDeleteRequests(): List<DeleteRequestRecord> {
        val out = mutableListOf<DeleteRequestRecord>()
        db.rawQuery(
            """
            SELECT request_id, item_id, source_uri, state, delete_outcome, index_outcome, reason, updated_at
            FROM delete_requests
            WHERE state IN ('DELETE_UNKNOWN', 'DELETE_PENDING')
            ORDER BY updated_at ASC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) out.add(readDeleteRow(cursor))
        }
        return out
    }

    override fun listNasServers(): List<NasServerConfig> {
        val out = mutableListOf<NasServerConfig>()
        db.rawQuery(
            """
            SELECT id, name, protocol, base_url, share_name, domain, username, password,
                   allow_plaintext_no_auth, trusted_cert_sha256, created_at
            FROM nas_servers
            ORDER BY created_at DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) out.add(readNasServerRow(cursor))
        }
        return out
    }

    override fun getNasServer(serverId: String): NasServerConfig? {
        db.rawQuery(
            """
            SELECT id, name, protocol, base_url, share_name, domain, username, password,
                   allow_plaintext_no_auth, trusted_cert_sha256, created_at
            FROM nas_servers
            WHERE id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(serverId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) readNasServerRow(cursor) else null
        }
    }

    override fun upsertNasServer(server: NasServerConfig) {
        val values = ContentValues().apply {
            put("id", server.id)
            put("name", server.name)
            put("protocol", server.protocol.name.lowercase())
            put("base_url", server.baseUrl)
            put("share_name", server.shareName)
            put("domain", server.domain)
            put("username", server.username)
            put("password", server.password)
            put("allow_plaintext_no_auth", if (server.allowPlaintextNoAuth) 1 else 0)
            put("trusted_cert_sha256", server.trustedCertSha256)
            put("created_at", server.createdAt)
        }
        db.insertWithOnConflict("nas_servers", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun deleteNasServer(serverId: String) {
        db.delete("nas_servers", "id = ?", arrayOf(serverId))
    }

    private fun readNasServerRow(cursor: android.database.Cursor): NasServerConfig = NasServerConfig(
        id = cursor.getString(0),
        name = cursor.getString(1),
        protocol = NasProtocol.fromString(cursor.getString(2)),
        baseUrl = cursor.getString(3),
        shareName = cursor.getString(4) ?: "",
        domain = cursor.getString(5) ?: "",
        username = cursor.getString(6) ?: "",
        password = cursor.getString(7) ?: "",
        allowPlaintextNoAuth = cursor.getInt(8) != 0,
        trustedCertSha256 = if (cursor.isNull(9)) null else cursor.getString(9),
        createdAt = cursor.getLong(10)
    )

    private fun queryItems(
        whereClause: String,
        args: Array<String>? = null,
        limit: Int? = null
    ): List<VaultItemRecord> {
        val out = mutableListOf<VaultItemRecord>()
        db.rawQuery(buildQueryItemsSql(whereClause, limit), args).use { cursor ->
            while (cursor.moveToNext()) out.add(readItemRow(cursor))
        }
        return out
    }

    private fun itemContentValues(item: VaultItemRecord): ContentValues = ContentValues().apply {
        put("id", item.id)
        put("file_uuid", item.fileUuid)
        put("display_name", item.displayName)
        put("ext", item.ext)
        put("mime", item.mime)
        put("status", item.status)
        put("sha256_hex", item.sha256Hex)
        put("plaintext_size", item.plaintextSize)
        put("duration_ms", item.durationMs)
        put("width", item.width)
        put("height", item.height)
        put("subtitle_count", item.subtitleCount)
        put("has_thumbnail", if (item.hasThumbnail) 1 else 0)
        put("created_at", item.createdAt)
        put("source_uri", item.sourceUri)
        put("source_delete_state", item.sourceDeleteState)
        put("source_index_state", item.sourceIndexState)
        put("folder_name", item.folderName)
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
        createdAt = cursor.getLong(12),
        status = cursor.getString(13) ?: "COMMITTED",
        sourceUri = if (cursor.isNull(14)) null else cursor.getString(14),
        sourceDeleteState = cursor.getString(15) ?: "KEPT",
        sourceIndexState = cursor.getString(16) ?: "NOT_APPLICABLE",
        folderName = cursor.getString(17) ?: ""
    )

    private fun readDeleteRow(cursor: android.database.Cursor): DeleteRequestRecord = DeleteRequestRecord(
        requestId = cursor.getString(0),
        itemId = cursor.getString(1),
        sourceUri = cursor.getString(2),
        state = cursor.getString(3),
        deleteOutcome = cursor.getString(4),
        indexOutcome = cursor.getString(5),
        reason = cursor.getString(6),
        updatedAt = cursor.getLong(7)
    )

    override fun closeAndCheckpoint() {
        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { }
        }
        runCatching { db.close() }
    }

    companion object {
        internal fun buildQueryItemsSql(whereClause: String, limit: Int? = null): String {
            val sb = StringBuilder()
            sb.append(
                """
                SELECT id, file_uuid, display_name, ext, mime, plaintext_size,
                       duration_ms, width, height, subtitle_count, has_thumbnail,
                       sha256_hex, created_at, status, source_uri, source_delete_state, source_index_state,
                       folder_name
                FROM vault_items
                """.trimIndent()
            )
            if (whereClause.isNotBlank()) {
                sb.append('\n').append(whereClause.trim())
            }
            sb.append("\nORDER BY created_at DESC")
            if (limit != null) {
                require(limit > 0) { "Invalid SQL limit: $limit" }
                sb.append("\nLIMIT ").append(limit)
            }
            return sb.toString()
        }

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
                            created_at INTEGER NOT NULL,
                            source_uri TEXT,
                            source_delete_state TEXT NOT NULL DEFAULT 'KEPT',
                            source_index_state TEXT NOT NULL DEFAULT 'NOT_APPLICABLE',
                            folder_name TEXT NOT NULL DEFAULT ''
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
                    createDeleteRequestsTable(db)
                    createNasServersTable(db)
                    createVaultFoldersTable(db)
                    db.execSQL("PRAGMA user_version = 5")
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } else {
                db.beginTransaction()
                try {
                    if (version < 2) {
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN display_name TEXT NOT NULL DEFAULT ''")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN ext TEXT NOT NULL DEFAULT ''")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN mime TEXT NOT NULL DEFAULT 'video/mp4'")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN width INTEGER NOT NULL DEFAULT 0")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN height INTEGER NOT NULL DEFAULT 0")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN subtitle_count INTEGER NOT NULL DEFAULT 0")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN has_thumbnail INTEGER NOT NULL DEFAULT 0")
                    }
                    if (version < 3) {
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN source_uri TEXT")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN source_delete_state TEXT NOT NULL DEFAULT 'KEPT'")
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN source_index_state TEXT NOT NULL DEFAULT 'NOT_APPLICABLE'")
                        createDeleteRequestsTable(db)
                    }
                    if (version < 4) {
                        createNasServersTable(db)
                    }
                    if (version < 5) {
                        db.execSQL("ALTER TABLE vault_items ADD COLUMN folder_name TEXT NOT NULL DEFAULT ''")
                        createVaultFoldersTable(db)
                    }
                    db.execSQL("PRAGMA user_version = 5")
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }

        private fun createDeleteRequestsTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS delete_requests (
                    request_id TEXT PRIMARY KEY NOT NULL,
                    item_id TEXT NOT NULL,
                    source_uri TEXT NOT NULL,
                    state TEXT NOT NULL,
                    delete_outcome TEXT NOT NULL,
                    index_outcome TEXT NOT NULL,
                    reason TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        private fun createNasServersTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS nas_servers (
                    id TEXT PRIMARY KEY NOT NULL,
                    name TEXT NOT NULL,
                    protocol TEXT NOT NULL,
                    base_url TEXT NOT NULL,
                    share_name TEXT NOT NULL DEFAULT '',
                    domain TEXT NOT NULL DEFAULT '',
                    username TEXT NOT NULL DEFAULT '',
                    password TEXT NOT NULL DEFAULT '',
                    allow_plaintext_no_auth INTEGER NOT NULL DEFAULT 0,
                    trusted_cert_sha256 TEXT,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        private fun createVaultFoldersTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS vault_folders (
                    name TEXT PRIMARY KEY NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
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
