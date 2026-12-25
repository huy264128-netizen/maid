package top.aaa000111.maid.security

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import top.aaa000111.maid.asr.Asr
import top.aaa000111.maid.chat.SessionAttachmentStorage
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DeviceSecurityAndStorageInstrumentedTest {

    private val testKeyName = "instr_test_key_${UUID.randomUUID()}"

    @After
    fun tearDown() {
        runBlocking {
            runCatching { SecureKeyStorage.removeKey(testKeyName) }
        }
    }

    @Test
    fun secureKeyStorage_encryptsDecryptsAndSelfHealsOnCorruptedKeysetInEmulatorKeystore() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        SecureKeyStorage.init(context)

        // 1. 正常写入与读取
        val secret1 = "sk-emu-test-secret-111"
        SecureKeyStorage.putKey(testKeyName, secret1)
        assertEquals(secret1, SecureKeyStorage.getKey(testKeyName))

        // 2. 模拟云恢复/坏块导致 Tink keyset SharedPreferences 损坏，验证自动重建自愈且不崩溃
        context.getSharedPreferences("maid_tink_keyset_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("maid_master_keyset", "corrupted_non_hex_payload")
            .commit()

        SecureKeyStorage.clearCachedAeadForTest()

        // 旧密文无法用新密钥解开应安全返回 null，随后写入新密钥可正常加密读取
        assertNull(SecureKeyStorage.getKey(testKeyName))
        val secret2 = "sk-emu-test-secret-after-heal-222"
        SecureKeyStorage.putKey(testKeyName, secret2)
        assertEquals(secret2, SecureKeyStorage.getKey(testKeyName))
    }

    @Test
    fun fileProvider_allowsOnlyCacheOpenFilesAndRejectsPrivateFilesDir() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val authority = "${context.packageName}.fileprovider"

        // 1. cacheDir/open_files 下的暂存文件必须可正常生成 content:// URI
        val stagedDir = File(context.cacheDir, "open_files/emu_test").apply { mkdirs() }
        val stagedFile = File(stagedDir, "hello.txt").apply { writeText("ok") }
        try {
            val uri = FileProvider.getUriForFile(context, authority, stagedFile)
            assertNotNull(uri)
            assertEquals("content", uri.scheme)
            assertEquals(authority, uri.authority)
        } finally {
            stagedDir.deleteRecursively()
        }

        // 2. filesDir 下的敏感私有目录（如 datastore / maid_sessions / rootfs）必须被 FileProvider 拒绝
        val privateSecretFile = File(context.filesDir, "maid_sessions/secret_probe.json")
        val rejected = runCatching {
            FileProvider.getUriForFile(context, authority, privateSecretFile)
        }.exceptionOrNull()
        assertTrue(
            "Expected IllegalArgumentException for private filesDir path, got: $rejected",
            rejected is IllegalArgumentException,
        )
    }

    @Test
    fun sessionAttachmentStorageAndAsrRelease_workOnRealAndroidContext() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        SessionAttachmentStorage.init(context)

        val expectedRoot = File(context.filesDir, SessionAttachmentStorage.DEFAULT_ATTACHMENTS_SUBDIR)
        assertEquals(expectedRoot.absolutePath, SessionAttachmentStorage.internalRootDirOrNull()?.absolutePath)

        val testSessionId = "emu_sess_${UUID.randomUUID()}"
        val targetFile = SessionAttachmentStorage.targetInternalFile(testSessionId, "file_1")
        assertNotNull(targetFile)
        targetFile!!.parentFile?.mkdirs()
        targetFile.writeText("attachment-data")
        assertTrue(
            SessionAttachmentStorage.isAlreadyInInternalSessionDir(
                rawUri = targetFile.toURI().toString(),
                sessionId = testSessionId,
            ),
        )
        SessionAttachmentStorage.deleteSessionInternalFiles(testSessionId)
        assertFalse(targetFile.exists())

        // 验证 Asr.release() 在设备进程内调用安全幂等
        Asr.release()
    }
}
