package app.videoprivate.video_private.vault

/**
 * Routes system file picking away from Huawei/Honor's HarmonyOS com.android.documentsui
 * PickActivity (which throws NullPointerException in DocumentInfo.u() on launch for
 * startActivityForResult callers) onto native vendor Gallery / File Manager pickers.
 */
object SystemPickerRouter {
    private val BROKEN_DOCUMENTS_UI_VENDORS = setOf("huawei", "honor")
    private val DOCUMENTS_UI_PACKAGES = setOf(
        "com.android.documentsui",
        "com.google.android.documentsui"
    )
    private val FILE_MANAGER_PRIORITY = listOf(
        "com.huawei.filemanager",
        "com.hihonor.filemanager"
    )
    private val GALLERY_PRIORITY = listOf(
        "com.huawei.photos",
        "com.hihonor.photos",
        "com.android.gallery3d"
    )

    fun shouldAvoidDocumentsUi(brand: String?, manufacturer: String?): Boolean {
        val b = brand?.trim()?.lowercase().orEmpty()
        val m = manufacturer?.trim()?.lowercase().orEmpty()
        return b in BROKEN_DOCUMENTS_UI_VENDORS || m in BROKEN_DOCUMENTS_UI_VENDORS
    }

    /**
     * Given resolved ACTION_GET_CONTENT candidate packages, returns ordered safe packages
     * (never containing com.android.documentsui):
     * - all == true ("浏览所有文件"): prefers vendor File Manager only (single direct launch).
     * - all == false ("选择视频"): returns up to 2 packages [Gallery, FileManager] so the
     *   user can pick from either Albums or Folders without ever hitting DocumentsUI.
     */
    fun selectSafePackages(resolvedPackages: List<String>, all: Boolean): List<String> {
        val distinctSafe = resolvedPackages
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in DOCUMENTS_UI_PACKAGES }
            .distinct()
            .toList()
        if (distinctSafe.isEmpty()) return emptyList()

        val fileManager = FILE_MANAGER_PRIORITY.firstOrNull { it in distinctSafe }
        val gallery = GALLERY_PRIORITY.firstOrNull { it in distinctSafe }

        if (all) {
            if (fileManager != null) return listOf(fileManager)
            return listOf(distinctSafe.first())
        }

        val ordered = mutableListOf<String>()
        if (gallery != null) ordered.add(gallery)
        if (fileManager != null && fileManager !in ordered) ordered.add(fileManager)
        if (ordered.isEmpty()) ordered.add(distinctSafe.first())
        return ordered
    }
}
