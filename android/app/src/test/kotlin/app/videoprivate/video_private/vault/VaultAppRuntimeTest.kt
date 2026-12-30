package app.videoprivate.video_private.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class VaultAppRuntimeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun activityDestroyDuringSystemPickerDoesNotRejectTasksOrWipeSession() {
        val root = tempFolder.newFolder("runtime_root")
        val stubKdf = object : Argon2Kdf {
            override fun deriveKey(
                password: CharArray,
                salt: ByteArray,
                memoryKiB: Int,
                iterations: Int,
                parallelism: Int,
                hashLength: Int
            ): ByteArray = ByteArray(hashLength) { 1 }
        }
        val manager = VaultSessionManager(root, SlotConfigStore(root, stubKdf))
        val runtime = VaultAppRuntimeHolder(root, vaultManager = manager)
        try {
            runtime.beginSystemPicker()
            // Simulate Huawei destroying MainActivity while picker is open:
            // runtime must NOT shut down worker or reject tasks!
            runtime.onActivityDestroyed(isFinishing = true, isChangingConfigurations = false)

            val ran = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            runtime.vaultWorker.execute {
                ran.set(true)
                latch.countDown()
            }
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertTrue(ran.get())
            assertTrue(runtime.isSystemPickerActive())

            runtime.endSystemPicker()
            assertFalse(runtime.isSystemPickerActive())
        } finally {
            runtime.shutdownForTests()
        }
    }

    @Test
    fun externalPlayableFileGuardRejectsInternalAppSandboxPaths() {
        val externalRoot = tempFolder.newFolder("emulated0")
        val internalRoot = tempFolder.newFolder("app_no_backup")
        val publicVideo = File(externalRoot, "Download/demo.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val privateVaultFile = File(internalRoot, "spaces/abc/123.vpriv").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(4, 5, 6))
        }
        assertTrue(ExternalFilePathGuard.isAllowedExternalFile(publicVideo, externalRoot, internalRoot))
        assertFalse(ExternalFilePathGuard.isAllowedExternalFile(privateVaultFile, externalRoot, internalRoot))
    }
}
