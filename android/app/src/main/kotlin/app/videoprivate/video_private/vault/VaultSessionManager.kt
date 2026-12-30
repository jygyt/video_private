package app.videoprivate.video_private.vault

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

enum class UnlockOutcomeKind {
    SUCCESS,
    INVALID,
    UNINITIALIZED,
    CORRUPTED
}

data class VaultSnapshot(
    val storeStatus: StoreStatus,
    val displayName: String,
    val autoLockSeconds: Int,
    val locked: Boolean,
    val sessionId: String?,
    val role: SpaceRole?
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "status" to storeStatus.name.lowercase(),
        "displayName" to displayName,
        "autoLockSeconds" to autoLockSeconds,
        "locked" to locked,
        "sessionId" to sessionId,
        "role" to role?.name?.lowercase()
    )
}

data class UnlockResponse(
    val outcome: UnlockOutcomeKind,
    val snapshot: VaultSnapshot
)

class VaultSessionManager(
    private val noBackupRoot: File,
    private val slotStore: SlotConfigStore = SlotConfigStore(noBackupRoot),
    private val dbOpener: VaultDatabaseOpener = { dbFile, dbKey ->
        SqlCipherSpaceDatabase.open(dbFile, dbKey)
    },
    private val delayHandler: (Long) -> Unit = { ms ->
        if (ms > 0) Thread.sleep(ms)
    }
) {
    private class ActiveSession(
        val sessionId: String,
        val slotIndex: Int,
        val role: SpaceRole,
        val spaceId: String,
        val vmk: ByteArray,
        val database: VaultSpaceDatabase
    ) {
        fun closeAndWipe() {
            runCatching { database.closeAndCheckpoint() }
            VaultCrypto.wipe(vmk)
        }
    }

    private val lock = Any()
    private var active: ActiveSession? = null
    private var consecutiveFailures = 0

    fun status(): VaultSnapshot = synchronized(lock) {
        val inspection = slotStore.inspect()
        val session = active
        VaultSnapshot(
            storeStatus = inspection.status,
            displayName = inspection.displayName,
            autoLockSeconds = inspection.autoLockSeconds,
            locked = session == null,
            sessionId = session?.sessionId,
            role = session?.role
        )
    }

    fun setup(displayName: String, password: CharArray): VaultSnapshot {
        return try {
            synchronized(lock) {
                lockLocked()
                val unlocked = slotStore.initialize(displayName, password)
                try {
                    activateUnlockedSlot(unlocked)
                } catch (e: Exception) {
                    unlocked.wipe()
                    throw e
                }
                consecutiveFailures = 0
                status()
            }
        } finally {
            VaultCrypto.wipe(password)
        }
    }

    fun unlock(password: CharArray): UnlockResponse {
        var delayMs = 0L
        val response: UnlockResponse
        try {
            synchronized(lock) {
                lockLocked()
                when (val outcome = slotStore.unlock(password)) {
                    is UnlockOutcome.Success -> {
                        try {
                            activateUnlockedSlot(outcome.slot)
                        } catch (e: Exception) {
                            outcome.slot.wipe()
                            throw e
                        }
                        consecutiveFailures = 0
                        response = UnlockResponse(UnlockOutcomeKind.SUCCESS, status())
                    }
                    UnlockOutcome.InvalidCredentials -> {
                        consecutiveFailures++
                        delayMs = FAILURE_BACKOFF_MS[
                            (consecutiveFailures - 1).coerceAtMost(FAILURE_BACKOFF_MS.lastIndex)
                        ]
                        response = UnlockResponse(UnlockOutcomeKind.INVALID, status())
                    }
                    UnlockOutcome.Uninitialized -> {
                        response = UnlockResponse(UnlockOutcomeKind.UNINITIALIZED, status())
                    }
                    UnlockOutcome.Corrupted -> {
                        response = UnlockResponse(UnlockOutcomeKind.CORRUPTED, status())
                    }
                }
            }
        } finally {
            VaultCrypto.wipe(password)
        }
        if (delayMs > 0) delayHandler(delayMs)
        return response
    }

    fun changePassword(
        sessionId: String,
        currentPassword: CharArray,
        newPassword: CharArray
    ): VaultSnapshot {
        return try {
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                slotStore.changePassword(session.slotIndex, currentPassword, newPassword)
                status()
            }
        } finally {
            VaultCrypto.wipe(currentPassword)
            VaultCrypto.wipe(newPassword)
        }
    }

    fun setAutoLockSeconds(sessionId: String, seconds: Int): VaultSnapshot = synchronized(lock) {
        requireSessionLocked(sessionId)
        slotStore.updateAutoLockSeconds(seconds)
        status()
    }

    fun lock(): VaultSnapshot = synchronized(lock) {
        lockLocked()
        status()
    }

    fun isSessionValid(sessionId: String): Boolean = synchronized(lock) {
        active?.sessionId == sessionId
    }

    fun saveHistory(sessionId: String, keyHash: String, positionMs: Long, durationMs: Long) =
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            session.database.savePlaybackHistory(keyHash, positionMs, durationMs)
        }

    fun getHistory(sessionId: String, keyHash: String): Long = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.getPlaybackHistory(keyHash)
    }

    fun clearHistory(sessionId: String) = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.clearPlaybackHistory()
    }

    private fun activateUnlockedSlot(unlocked: UnlockedSlot) {
        val spaceDir = File(File(noBackupRoot, "spaces"), unlocked.spaceId)
        if (!spaceDir.exists() && !spaceDir.mkdirs()) {
            throw IllegalStateException("Cannot create internal space directory")
        }
        val nomedia = File(spaceDir, ".nomedia")
        if (!nomedia.exists()) runCatching { nomedia.createNewFile() }

        val dbKey = VaultCrypto.hkdfSha256(unlocked.vmk, DB_HKDF_INFO, 32)
        val db = try {
            dbOpener(File(spaceDir, "vault.db"), dbKey)
        } finally {
            VaultCrypto.wipe(dbKey)
        }
        active = ActiveSession(
            sessionId = UUID.randomUUID().toString(),
            slotIndex = unlocked.slotIndex,
            role = unlocked.role,
            spaceId = unlocked.spaceId,
            vmk = unlocked.vmk,
            database = db
        )
    }

    private fun requireSessionLocked(sessionId: String): ActiveSession {
        val current = active
        if (current == null || current.sessionId != sessionId) {
            throw SecurityException("Vault session is locked or expired")
        }
        return current
    }

    private fun lockLocked() {
        val previous = active
        active = null
        previous?.closeAndWipe()
    }

    companion object {
        private val DB_HKDF_INFO = "db".toByteArray(StandardCharsets.UTF_8)
        private val FAILURE_BACKOFF_MS = longArrayOf(300L, 800L, 1500L, 3000L, 5000L)
    }
}
