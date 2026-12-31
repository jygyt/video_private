package app.videoprivate.video_private.vault

import java.io.InputStream

enum class DeleteStatus {
    DELETED,
    KEPT,
    UNKNOWN,
    NOT_SUPPORTED
}

enum class MediaIndexStatus {
    SYNCED,
    PENDING,
    UNVERIFIABLE,
    NOT_APPLICABLE
}

enum class NativeDeleteExecution {
    EXECUTED,
    EXECUTED_WITH_VENDOR_SHADOW,
    USER_CANCELLED,
    NOT_SUPPORTED,
    FAILED
}

enum class SourceExistence {
    EXISTS,
    GONE,
    UNKNOWN
}

data class SourceFileProbe(
    val uri: String,
    val exists: Boolean,
    val size: Long?,
    val supportsDirectDelete: Boolean,
    val isMediaStoreUri: Boolean
)

data class DeleteOutcome(
    val itemId: String,
    val requestId: String?,
    val deleteStatus: DeleteStatus,
    val indexStatus: MediaIndexStatus,
    val reason: String
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "itemId" to itemId,
        "requestId" to requestId,
        "deleteStatus" to deleteStatus.name,
        "indexStatus" to indexStatus.name,
        "reason" to reason
    )
}

data class HealthReport(
    val healthyCount: Int,
    val rebuiltCount: Int,
    val missingCount: Int,
    val corruptedCount: Int,
    val tempCleanedCount: Int,
    val pendingDeleteCount: Int
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "healthyCount" to healthyCount,
        "rebuiltCount" to rebuiltCount,
        "missingCount" to missingCount,
        "corruptedCount" to corruptedCount,
        "tempCleanedCount" to tempCleanedCount,
        "pendingDeleteCount" to pendingDeleteCount
    )
}

interface SourceFileAccessor {
    fun inspect(uri: String): SourceFileProbe?
    fun openInputStream(uri: String): InputStream?
    fun executePermanentDelete(uri: String): NativeDeleteExecution
    fun queryExists(uri: String): SourceExistence
    fun queryMediaIndexExists(uri: String): SourceExistence
}
