package app.videoprivate.video_private.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateParserTest {

    @Test
    fun selectsNewestArm64AndroidReleaseAndComputesDownloadUrlAndForceUpdate() {
        val json = """
            {
              "code": 0,
              "message": "ok",
              "data": {
                "id": 9,
                "slug": "video-private",
                "name": "Video Private",
                "releases": [
                  {
                    "id": 11,
                    "platform": "ios",
                    "arch": "arm64",
                    "version": "9.9.9",
                    "versionCode": 999,
                    "isVisible": true,
                    "updateEnabled": true,
                    "isLatest": true
                  },
                  {
                    "id": 12,
                    "platform": "android",
                    "arch": "arm64",
                    "version": "0.2.0",
                    "versionCode": 2,
                    "fileName": "video-private-0.2.0-arm64.apk",
                    "fileSize": 21800000,
                    "sha256": "ABCDEF0123456789",
                    "changelog": "高速扫描与私密库分组",
                    "forceUpdate": false,
                    "minSupportedCode": 2,
                    "isVisible": true,
                    "updateEnabled": true,
                    "isLatest": true
                  }
                ]
              }
            }
        """.trimIndent()

        val result = AppUpdateParser.parseAndSelectUpdate(
            jsonText = json,
            baseUrl = "http://222.30.195.143:8080/",
            currentVersion = "0.1.0",
            currentVersionCode = 1L,
            deviceAbis = listOf("arm64-v8a")
        )
        assertTrue(result.hasUpdate)
        val rel = result.release
        assertNotNull(rel)
        assertEquals(12L, rel!!.id)
        assertEquals("0.2.0", rel.version)
        assertEquals(2L, rel.versionCode)
        assertEquals("abcdef0123456789", rel.sha256)
        assertEquals("http://222.30.195.143:8080/api/public/downloads/12", rel.downloadUrl)
        assertTrue("currentVersionCode < minSupportedCode must trigger forceUpdate", rel.forceUpdate)

        val alreadyLatest = AppUpdateParser.parseAndSelectUpdate(
            jsonText = json,
            baseUrl = "http://222.30.195.143:8080",
            currentVersion = "0.2.0",
            currentVersionCode = 2L
        )
        assertFalse(alreadyLatest.hasUpdate)
    }
}
