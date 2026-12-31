package app.videoprivate.video_private.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPickerRouterTest {

    @Test
    fun detectsHuaweiAndHonorVendorsOnly() {
        assertTrue(SystemPickerRouter.shouldAvoidDocumentsUi("HUAWEI", "HUAWEI"))
        assertTrue(SystemPickerRouter.shouldAvoidDocumentsUi("Honor", "HONOR"))
        assertFalse(SystemPickerRouter.shouldAvoidDocumentsUi("google", "Google"))
        assertFalse(SystemPickerRouter.shouldAvoidDocumentsUi("samsung", "samsung"))
    }

    @Test
    fun routesAllFilesDirectlyToHuaweiFileManagerAndExcludesDocumentsUi() {
        val candidates = listOf(
            "com.android.documentsui",
            "com.huawei.filemanager",
            "com.huawei.photos",
            "cn.wps.moffice_eng"
        )
        assertEquals(
            listOf("com.huawei.filemanager"),
            SystemPickerRouter.selectSafePackages(candidates, all = true)
        )
    }

    @Test
    fun routesVideoPickToHuaweiPhotosAndFileManagerWithoutDocumentsUi() {
        val candidates = listOf(
            "com.android.documentsui",
            "com.huawei.filemanager",
            "com.huawei.photos"
        )
        val picked = SystemPickerRouter.selectSafePackages(candidates, all = false)
        assertEquals(listOf("com.huawei.photos", "com.huawei.filemanager"), picked)
        assertFalse(picked.contains("com.android.documentsui"))
    }
}
