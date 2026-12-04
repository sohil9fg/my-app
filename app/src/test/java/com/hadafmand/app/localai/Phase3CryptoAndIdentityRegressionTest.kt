package com.hadafmand.app.localai

import com.hadafmand.app.core.localai.model.ArtifactPinStatus
import com.hadafmand.app.core.localai.model.ModelCatalog
import com.hadafmand.app.core.localai.model.ModelInstallResult
import com.hadafmand.app.core.localai.model.ModelInstaller
import com.hadafmand.app.core.localai.model.ModelSpec
import com.hadafmand.app.core.localai.model.ModelStorageManager
import com.hadafmand.app.core.localai.model.ModelTask
import com.hadafmand.app.core.localai.model.ModelValidator
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier
import com.hadafmand.app.core.localai.security.AndroidKeystoreCryptoProvider
import com.hadafmand.app.core.localai.security.EncryptedStoreHealth
import com.hadafmand.app.core.localai.security.LocalAiAtomicFileIo
import com.hadafmand.app.core.localai.security.LocalAiCryptoErrorCode
import com.hadafmand.app.core.localai.security.LocalAiCryptoException
import com.hadafmand.app.core.localai.security.LocalAiKeystoreBackend
import com.hadafmand.app.core.localai.storage.ConversationMemoryStore
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.storage.LocalAiAttachmentVault
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStoreException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3CryptoAndIdentityRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeKeystoreBackend(
        @Volatile var available: Boolean = true
    ) : LocalAiKeystoreBackend {
        private val keys = mutableMapOf<String, SecretKey>()

        override fun getOrCreateSecretKey(alias: String): SecretKey {
            if (!available) throw KeyStoreException("Simulated AndroidKeyStore outage")
            return keys.getOrPut(alias) {
                val gen = KeyGenerator.getInstance("AES")
                gen.init(256)
                gen.generateKey()
            }
        }

        override fun getExistingSecretKey(alias: String): SecretKey? {
            if (!available) throw KeyStoreException("Simulated AndroidKeyStore outage")
            return keys[alias]
        }

        fun rotateKey(alias: String) {
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256)
            keys[alias] = gen.generateKey()
        }
    }

    private fun makeFakeLiteRtLmBytes(payloadSize: Int = 2048, fillByte: Byte = 0x42): ByteArray {
        val header = "LITERTLM".toByteArray(Charsets.US_ASCII)
        val bytes = ByteArray(payloadSize) { fillByte }
        System.arraycopy(header, 0, bytes, 0, header.size)
        return bytes
    }

    private fun encryptLegacyV1WithRawKey(
        rawKey: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(rawKey, "AES"), GCMParameterSpec(128, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        val body = cipher.doFinal(plaintext)
        val magic = byteArrayOf('H'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'I'.code.toByte())
        return ByteBuffer.allocate(magic.size + 1 + iv.size + body.size)
            .put(magic)
            .put(1.toByte())
            .put(iv)
            .put(body)
            .array()
    }

    // --- P1-1: SAF Model Identity Spoofing ---

    @Test
    fun p1_1_safImport_filenameMatchingGemmaVision_neverGrantsVisionOrCatalogIdentity() = runTest {
        val keystore = FakeKeystoreBackend()
        val crypto = AndroidKeystoreCryptoProvider(tempFolder.newFolder("keys_p1_1"), keystoreBackend = keystore)
        val storage = ModelStorageManager(tempFolder.newFolder("ai_p1_1"), crypto)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))

        val spoofedTextBytes = makeFakeLiteRtLmBytes(payloadSize = 4096, fillByte = 0x29)
        val result = installer.importFromStream(
            inputStream = ByteArrayInputStream(spoofedTextBytes),
            targetSpec = null,
            displayFileName = ModelCatalog.GEMMA4_E2B_IT.fileName // "gemma-4-E2B-it.litertlm"
        )

        assertTrue(result is ModelInstallResult.Success)
        val record = (result as ModelInstallResult.Success).record
        assertNotEquals(ModelCatalog.GEMMA4_E2B_IT.id, record.modelId)
        assertTrue(record.modelId.startsWith("custom-"))
        assertFalse("Unverified SAF import must NEVER gain vision capability via filename", record.supportsVision)
    }

    @Test
    fun p1_1_safImport_targetingPinnedVisionSpec_rejectsMismatchedSha256() = runTest {
        val keystore = FakeKeystoreBackend()
        val crypto = AndroidKeystoreCryptoProvider(tempFolder.newFolder("keys_p1_1b"), keystoreBackend = keystore)
        val storage = ModelStorageManager(tempFolder.newFolder("ai_p1_1b"), crypto)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))

        val spoofedBytes = makeFakeLiteRtLmBytes(payloadSize = 4096, fillByte = 0x3A)
        val result = installer.importFromStream(
            inputStream = ByteArrayInputStream(spoofedBytes),
            targetSpec = ModelCatalog.GEMMA4_E2B_IT,
            displayFileName = ModelCatalog.GEMMA4_E2B_IT.fileName
        )

        assertTrue(result is ModelInstallResult.Failure)
        assertTrue(storage.refreshRegistry().isEmpty())
    }

    @Test
    fun p1_1_safImport_unpinnedVisionTargetSpec_rejectedStrictly() = runTest {
        val keystore = FakeKeystoreBackend()
        val crypto = AndroidKeystoreCryptoProvider(tempFolder.newFolder("keys_p1_1c"), keystoreBackend = keystore)
        val storage = ModelStorageManager(tempFolder.newFolder("ai_p1_1c"), crypto)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))

        val unpinnedVisionSpec = ModelSpec(
            id = "unpinned-vision",
            displayName = "Unpinned Vision",
            displayNameFa = "مدل چندوجهی بدون هش",
            version = "1.0",
            repository = "test/unpinned",
            immutableRevision = null,
            fileName = "vision.litertlm",
            downloadUrl = null,
            fileSizeBytes = 4096L,
            sha256 = null,
            license = "Apache 2.0",
            licenseUrl = "",
            supportedTasks = setOf(ModelTask.TEXT_CHAT, ModelTask.VISION_IMAGE_ANALYSIS),
            supportsVision = true,
            requiredRuntimeVersion = "0.20.0",
            minTotalRamBytes = 1024L,
            minAvailableRamBytes = 1024L,
            minFreeStorageBytes = 1024L,
            contextLengthTokens = 4096,
            verifiedInputFormats = setOf("text/plain", "image/jpeg"),
            requiredTier = DeviceCapabilityTier.ADVANCED,
            limitationsFa = emptyList(),
            artifactPinStatus = ArtifactPinStatus.PENDING_EXACT_ARTIFACT_PIN
        )

        val result = installer.importFromStream(
            inputStream = ByteArrayInputStream(makeFakeLiteRtLmBytes(payloadSize = 4096)),
            targetSpec = unpinnedVisionSpec,
            displayFileName = "vision.litertlm"
        )

        assertTrue(result is ModelInstallResult.Failure)
        assertEquals("UNVERIFIED_VISION_MODEL", (result as ModelInstallResult.Failure).code)
        assertTrue(storage.refreshRegistry().isEmpty())
    }

    // --- P1-2: Keystore Failure, Recovery, Migration, Randomized GCM & Auth Failure ---

    @Test
    fun p1_2_randomizedAesGcm_producesDistinctCiphertextsAndAuthenticatedV2Envelope() {
        val keystore = FakeKeystoreBackend(available = true)
        val keyDir = tempFolder.newFolder("keys_rand")
        val crypto = AndroidKeystoreCryptoProvider(keyDir, keystoreBackend = keystore)
        val plaintext = "اطلاعات آموزشی محرمانه".toByteArray(Charsets.UTF_8)
        val aad = "test_aad".toByteArray(Charsets.UTF_8)

        val enc1 = crypto.encrypt(plaintext, aad)
        val enc2 = crypto.encrypt(plaintext, aad)

        assertFalse("Randomized AES-GCM must generate fresh IV per encryption", enc1.contentEquals(enc2))
        assertEquals(2.toByte(), enc1[4]) // FORMAT_VERSION_V2
        assertEquals(1.toByte(), enc1[5]) // KEY_SOURCE_ANDROID_KEYSTORE
        assertFalse("Must never create plaintext disk fallback key", crypto.legacyFallbackKeyFile().exists())
        assertArrayEquals(plaintext, crypto.decrypt(enc1, aad))
        assertArrayEquals(plaintext, crypto.decrypt(enc2, aad))
    }

    @Test
    fun p1_2_keystoreOutage_neverCreatesPlaintextFallbackKey_andRecoversCleanlyWithoutDataLoss() = runTest {
        val keystore = FakeKeystoreBackend(available = true)
        val keyDir = tempFolder.newFolder("keys_recovery")
        val aiRoot = tempFolder.newFolder("ai_recovery")
        val crypto = AndroidKeystoreCryptoProvider(keyDir, keystoreBackend = keystore)
        val vault = LocalAiAttachmentVault(aiRoot, crypto)
        val convRepo = ConversationRepository(aiRoot, crypto, vault)
        val memoryStore = ConversationMemoryStore(aiRoot, crypto)

        // 1. Persist valid user data while Keystore is healthy
        val conv = convRepo.createConversation(title = "مکالمه مهم ریاضی")
        memoryStore.addFact("سبک", "پاسخ‌ها کوتاه باشد")
        assertEquals(EncryptedStoreHealth.Healthy, convRepo.storeHealthFlow.value)
        assertEquals(EncryptedStoreHealth.Healthy, memoryStore.storeHealthFlow.value)

        // 2. Simulate transient AndroidKeyStore outage
        keystore.available = false
        crypto.invalidateCachedKey()

        // Reading reports KeystoreUnavailable honestly and does NOT create any plaintext `.key` file
        assertTrue(convRepo.loadSummaries().isEmpty())
        assertTrue(memoryStore.loadFacts().isEmpty())
        assertTrue(convRepo.storeHealthFlow.value is EncryptedStoreHealth.KeystoreUnavailable)
        assertTrue(memoryStore.storeHealthFlow.value is EncryptedStoreHealth.KeystoreUnavailable)
        assertFalse("Must NEVER fall back to plaintext disk key", crypto.legacyFallbackKeyFile().exists())

        // Attempting to write during outage MUST fail loudly and NOT overwrite existing encrypted files!
        try {
            convRepo.createConversation(title = "مکالمه جدید در زمان قطعی")
            fail("Expected LocalAiCryptoException during Keystore outage")
        } catch (e: LocalAiCryptoException) {
            assertEquals(LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE, e.code)
        }
        try {
            memoryStore.addFact("تست", "نباید بازنویسی شود")
            fail("Expected LocalAiCryptoException during Keystore outage")
        } catch (e: LocalAiCryptoException) {
            assertEquals(LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE, e.code)
        }

        // 3. Keystore recovers -> ALL prior user data is completely intact and readable!
        keystore.available = true
        val recoveredSummaries = convRepo.loadSummaries()
        val recoveredFacts = memoryStore.loadFacts()
        assertEquals(1, recoveredSummaries.size)
        assertEquals(conv.id, recoveredSummaries.single().id)
        assertEquals("مکالمه مهم ریاضی", recoveredSummaries.single().title)
        assertEquals(1, recoveredFacts.size)
        assertEquals("پاسخ‌ها کوتاه باشد", recoveredFacts.single().factText)
        assertEquals(EncryptedStoreHealth.Healthy, convRepo.storeHealthFlow.value)
        assertEquals(EncryptedStoreHealth.Healthy, memoryStore.storeHealthFlow.value)
    }

    @Test
    fun p1_2_legacyFallbackKeyMigration_upgradesToKeystoreV2AndSecurelyDeletesLegacyKey() = runTest {
        val keystore = FakeKeystoreBackend(available = true)
        val keyDir = tempFolder.newFolder("keys_migrate")
        val aiRoot = tempFolder.newFolder("ai_migrate")
        val crypto = AndroidKeystoreCryptoProvider(keyDir, keystoreBackend = keystore)

        // Simulate pre-Phase-3 legacy plaintext `.key` file and v1 encrypted memory file
        val legacyRawKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val legacyKeyFile = crypto.legacyFallbackKeyFile().apply {
            parentFile?.mkdirs()
            writeBytes(legacyRawKey)
        }
        assertTrue(crypto.hasLegacyFallbackKey())

        val memoryStore = ConversationMemoryStore(aiRoot, crypto)
        val legacyJson = """{"schemaVersion":1,"facts":[{"id":"f1","categoryFa":"درس","factText":"پایه یازدهم تجربی","createdAtUtcMillis":1000}]}"""
            .toByteArray(Charsets.UTF_8)
        memoryStore.memoryFile.writeBytes(
            encryptLegacyV1WithRawKey(legacyRawKey, legacyJson, ConversationMemoryStore.MEMORY_AAD)
        )
        assertEquals(1.toByte(), memoryStore.memoryFile.readBytes()[4]) // Legacy v1 envelope

        // Execute explicit migration to AndroidKeyStore v2
        val migration = crypto.migrateLegacyEncryptedFiles(memoryStore.migrationTargets())
        assertEquals(1, migration.migratedCount)
        assertEquals(0, migration.failedCount)
        assertTrue(migration.legacyKeyDeleted)
        assertFalse("Legacy plaintext .key must be deleted after verified migration", legacyKeyFile.exists())
        assertEquals(2.toByte(), memoryStore.memoryFile.readBytes()[4]) // Upgraded to Keystore v2!

        // Data now decrypts strictly with Keystore v2 without any legacy key on disk
        val loadedFacts = memoryStore.loadFacts()
        assertEquals(1, loadedFacts.size)
        assertEquals("پایه یازدهم تجربی", loadedFacts.single().factText)
        assertEquals(EncryptedStoreHealth.Healthy, memoryStore.storeHealthFlow.value)
    }

    @Test
    fun p1_2_authenticationFailure_reportsUnrecoverableDataAndRefusesSilentOverwrite() = runTest {
        val keystore = FakeKeystoreBackend(available = true)
        val keyDir = tempFolder.newFolder("keys_authfail")
        val aiRoot = tempFolder.newFolder("ai_authfail")
        val crypto = AndroidKeystoreCryptoProvider(keyDir, keystoreBackend = keystore)
        val memoryStore = ConversationMemoryStore(aiRoot, crypto)

        memoryStore.addFact("درس", "داده سالم اولیه")
        val originalCiphertext = memoryStore.memoryFile.readBytes()

        // Tamper with a byte in the GCM tag / ciphertext
        val tampered = originalCiphertext.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        memoryStore.memoryFile.writeBytes(tampered)

        // Direct decrypt throws AUTHENTICATION_FAILED
        try {
            LocalAiAtomicFileIo.readEncryptedOrNull(
                memoryStore.memoryFile,
                ConversationMemoryStore.MEMORY_AAD,
                crypto
            )
            fail("Expected AUTHENTICATION_FAILED on tampered ciphertext")
        } catch (e: LocalAiCryptoException) {
            assertEquals(LocalAiCryptoErrorCode.AUTHENTICATION_FAILED, e.code)
        }

        // Store reports UnrecoverableData honestly
        assertTrue(memoryStore.loadFacts().isEmpty())
        assertTrue(memoryStore.storeHealthFlow.value is EncryptedStoreHealth.UnrecoverableData)

        // Subsequent addFact MUST NOT silently overwrite the unreadable file
        try {
            memoryStore.addFact("جدید", "نباید روی فایل آسیب‌دیده نوشته شود")
            fail("Expected addFact to refuse overwriting unrecoverable encrypted data")
        } catch (e: LocalAiCryptoException) {
            assertEquals(LocalAiCryptoErrorCode.AUTHENTICATION_FAILED, e.code)
        }
        assertArrayEquals(
            "Tampered/unrecoverable file must remain untouched until explicit user reset",
            tampered,
            memoryStore.memoryFile.readBytes()
        )

        // Explicit user-confirmed clear resets health cleanly and allows fresh writes
        assertTrue(memoryStore.clearAllMemory())
        assertEquals(EncryptedStoreHealth.Healthy, memoryStore.storeHealthFlow.value)
        assertNotNull(memoryStore.addFact("جدید", "داده تازه پس از پاک‌سازی صریح"))
    }
}
