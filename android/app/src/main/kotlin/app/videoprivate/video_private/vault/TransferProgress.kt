package app.videoprivate.video_private.vault

enum class TransferStage {
    PREPARING, ENCRYPTING, VERIFYING_IMPORT, EXPORTING, VERIFYING_EXPORT, CHECKING_COPY, CHECKING_ORIGINAL
}

data class TransferProgress(val stage: TransferStage, val bytes: Long, val total: Long?) {
    // Weight files equally. A completed byte pass does not imply a committed result.
    fun overallPercent(index: Int, count: Int, checkOriginal: Boolean = false): Int? {
        if (total == null || total <= 0L || index !in 1..count) return null
        val pass = when (stage) {
            TransferStage.PREPARING -> return null
            TransferStage.ENCRYPTING, TransferStage.EXPORTING -> 0
            TransferStage.VERIFYING_IMPORT, TransferStage.VERIFYING_EXPORT -> 1
            TransferStage.CHECKING_COPY -> if (checkOriginal) 2 else 0
            TransferStage.CHECKING_ORIGINAL -> if (checkOriginal) 3 else 1
        }
        val portion = (pass + bytes.toDouble().coerceIn(0.0, total.toDouble()) / total) /
            (if (checkOriginal) 4 else 2)
        return (100 * (index - 1 + portion) / count).toInt().coerceIn(0, 99)
    }
}
