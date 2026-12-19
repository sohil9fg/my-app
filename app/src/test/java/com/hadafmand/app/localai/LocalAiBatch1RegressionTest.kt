package com.hadafmand.app.localai

import com.hadafmand.app.core.localai.security.LocalAiCryptoErrorCode
import com.hadafmand.app.core.localai.security.LocalAiCryptoException
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import com.hadafmand.app.core.localai.storage.AiAttachmentKind
import com.hadafmand.app.core.localai.storage.AiAttachmentRef
import com.hadafmand.app.core.localai.storage.AiMessage
import com.hadafmand.app.core.localai.storage.AiMessageRole
import com.hadafmand.app.core.localai.storage.AiMessageStatus
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.storage.LocalAiAttachmentVault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.TemporaryFolder
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalAiBatch1RegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ToggleableCryptoProvider(
        var failEncrypt: Boolean = false,
        var failDecrypt: Boolean = false
    ) : LocalAiCryptoProvider {
        override val isHardwareKeystoreBacked: Boolean = true

        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            if (failEncrypt) {
                throw LocalAiCryptoException(
                    LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                    "کلید رمزنگاری موقتاً در دسترس نیست."
                )
            }
            return plaintext.copyOf()
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
            if (failDecrypt) {
                throw LocalAiCryptoException(
                    LocalAiCryptoErrorCode.AUTHENTICATION_FAILED,
                    "رمزگشایی فایل ناموفق بود."
                )
            }
            return ciphertext.copyOf()
        }
    }

    @Test
    fun pruneOrphanAttachments_removesOnlyUnreferencedOldFiles() = runBlocking {
        val root = tempFolder.newFolder("local_ai_orphans")
        val crypto = ToggleableCryptoProvider()
        val vault = LocalAiAttachmentVault(rootDir = root, cryptoProvider = crypto)

        val keptPath = vault.storeEncryptedAttachment("kept1", "kept".toByteArray())
        val orphanOldPath = vault.storeEncryptedAttachment("orphan_old", "old".toByteArray())
        val orphanFreshPath = vault.storeEncryptedAttachment("orphan_fresh", "fresh".toByteArray())

        val now = 10_000_000L
        File(vault.attachmentsDir, orphanOldPath).setLastModified(now - 120_000L)
        File(vault.attachmentsDir, orphanFreshPath).setLastModified(now - 5_000L)

        val pruned = vault.pruneOrphanAttachments(
            referencedVaultRelativePaths = setOf(keptPath),
            minAgeMillis = 60_000L,
            nowUtcMillis = now
        )

        assertEquals(1, pruned)
        assertTrue(File(vault.attachmentsDir, keptPath).exists())
        assertFalse(File(vault.attachmentsDir, orphanOldPath).exists())
        assertTrue(File(vault.attachmentsDir, orphanFreshPath).exists())
    }

    @Test
    fun collectAllReferencedAttachmentPaths_failsClosedOnCryptoError() = runBlocking {
        val root = tempFolder.newFolder("local_ai_fail_closed")
        val crypto = ToggleableCryptoProvider()
        val vault = LocalAiAttachmentVault(rootDir = root, cryptoProvider = crypto)
        val repo = ConversationRepository(rootDir = root, cryptoProvider = crypto, attachmentVault = vault)

        val attPath = vault.storeEncryptedAttachment("doc1", "hello".toByteArray())
        val conv = repo.createConversation(title = "تست", persistToDisk = true)
        val msg = AiMessage(
            id = "m1",
            conversationId = conv.id,
            role = AiMessageRole.USER,
            content = "سلام",
            createdAtUtcMillis = 1_000L,
            status = AiMessageStatus.COMPLETED,
            attachments = listOf(
                AiAttachmentRef(
                    id = "a1",
                    kind = AiAttachmentKind.DOCUMENT_TEXT,
                    displayName = "note.txt",
                    mimeType = "text/plain",
                    sizeBytes = 5L,
                    vaultRelativePath = attPath
                )
            )
        )
        repo.saveConversation(conv.copy(messages = listOf(msg)), persistToDisk = true)

        val healthyRefs = repo.collectAllReferencedAttachmentPaths()
        assertNotNull(healthyRefs)
        assertTrue(attPath in healthyRefs!!)

        crypto.failDecrypt = true
        val failedRefs = repo.collectAllReferencedAttachmentPaths()
        assertNull(failedRefs)
    }
}
