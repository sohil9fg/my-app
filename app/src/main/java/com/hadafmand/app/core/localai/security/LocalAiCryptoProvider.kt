package com.hadafmand.app.core.localai.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class LocalAiCryptoErrorCode {
    KEYSTORE_UNAVAILABLE,
    AUTHENTICATION_FAILED,
    CORRUPTED_ENVELOPE,
    UNSUPPORTED_VERSION,
    LEGACY_MIGRATION_FAILED
}

/**
 * Typed security exception thrown whenever encrypted storage cannot be authenticated
 * or AndroidKeyStore is unavailable. Callers must NEVER silently overwrite unreadable files
 * or fall back to an unencrypted key source.
 */
class LocalAiCryptoException(
    val code: LocalAiCryptoErrorCode,
    message: String,
    cause: Throwable? = null
) : GeneralSecurityException(message, cause)

sealed class EncryptedStoreHealth {
    data object Healthy : EncryptedStoreHealth()
    data class KeystoreUnavailable(val messageFa: String) : EncryptedStoreHealth()
    data class UnrecoverableData(val messageFa: String) : EncryptedStoreHealth()
}

data class DecryptedPayload(
    val plaintext: ByteArray,
    val decryptedWithLegacyFallbackKey: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecryptedPayload) return false
        return plaintext.contentEquals(other.plaintext) &&
            decryptedWithLegacyFallbackKey == other.decryptedWithLegacyFallbackKey
    }

    override fun hashCode(): Int {
        var result = plaintext.contentHashCode()
        result = 31 * result + decryptedWithLegacyFallbackKey.hashCode()
        return result
    }
}

data class CryptoMigrationResult(
    val migratedCount: Int,
    val skippedAlreadyKeystoreCount: Int,
    val failedCount: Int,
    val legacyKeyDeleted: Boolean,
    val messageFa: String
)

/**
 * Injectable abstraction over AndroidKeyStore so production uses real hardware/TEE Keystore
 * with randomized AES-GCM encryption while JVM/Robolectric tests can deterministically verify
 * Keystore failures, transient recovery, migration, and authentication failures.
 */
interface LocalAiKeystoreBackend {
    @Throws(Exception::class)
    fun getOrCreateSecretKey(alias: String): SecretKey

    @Throws(Exception::class)
    fun getExistingSecretKey(alias: String): SecretKey?
}

class AndroidPlatformKeystoreBackend : LocalAiKeystoreBackend {

    override fun getExistingSecretKey(alias: String): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(alias, null) as? SecretKey
    }

    override fun getOrCreateSecretKey(alias: String): SecretKey {
        getExistingSecretKey(alias)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

/**
 * Authenticated encryption provider (AES-256-GCM) for Hadafmand Local AI private stores
 * (conversations, AI memory, attachment metadata, and model registry).
 */
interface LocalAiCryptoProvider {
    val isHardwareKeystoreBacked: Boolean
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray
    fun decryptWithMetadata(ciphertext: ByteArray, associatedData: ByteArray): DecryptedPayload =
        DecryptedPayload(plaintext = decrypt(ciphertext, associatedData), decryptedWithLegacyFallbackKey = false)
}

/**
 * Production AES-256-GCM provider strictly backed by AndroidKeyStore (API 24+) with
 * randomized encryption (`setRandomizedEncryptionRequired(true)` and Keystore-generated IVs).
 *
 * Security invariants (Phase 3 P1-2):
 * - NEVER creates or writes a plaintext fallback key to disk.
 * - NEVER silently switches key sources on Keystore errors.
 * - Envelope v2 cryptographically authenticates magic, version, and key source (`KEY_SOURCE_ANDROID_KEYSTORE`).
 * - Preserves read-only compatibility for legacy v1 envelopes and supports explicit verified migration
 *   from pre-existing legacy `.key` files to Keystore v2, followed by secure zeroing and deletion of `.key`.
 * - Throws typed [LocalAiCryptoException] on Keystore unavailability or GCM authentication failure.
 */
class AndroidKeystoreCryptoProvider(
    private val legacyKeyDir: File,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    private val keystoreBackend: LocalAiKeystoreBackend = AndroidPlatformKeystoreBackend()
) : LocalAiCryptoProvider {

    constructor(
        context: Context,
        keyAlias: String = DEFAULT_KEY_ALIAS,
        keystoreBackend: LocalAiKeystoreBackend = AndroidPlatformKeystoreBackend()
    ) : this(
        legacyKeyDir = File(context.applicationContext.noBackupFilesDir, "local_ai_keys"),
        keyAlias = keyAlias,
        keystoreBackend = keystoreBackend
    )

    @Volatile
    private var cachedKeystoreKey: SecretKey? = null

    override val isHardwareKeystoreBacked: Boolean
        get() = runCatching {
            requireKeystoreKey()
            true
        }.getOrDefault(false)

    fun legacyFallbackKeyFile(): File = File(legacyKeyDir, "$keyAlias.key")

    fun hasLegacyFallbackKey(): Boolean {
        val file = legacyFallbackKeyFile()
        return file.exists() && file.isFile && file.length() == LEGACY_KEY_BYTES.toLong()
    }

    @Synchronized
    fun invalidateCachedKey() {
        cachedKeystoreKey = null
    }

    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        val key = requireKeystoreKey()
        val header = byteArrayOf(
            MAGIC_HEADER[0],
            MAGIC_HEADER[1],
            MAGIC_HEADER[2],
            MAGIC_HEADER[3],
            FORMAT_VERSION_V2,
            KEY_SOURCE_ANDROID_KEYSTORE
        )

        val (iv, encrypted) = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Preserve randomized AES-GCM encryption: let Keystore/JCA generate a fresh random 12-byte IV.
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val generatedIv = cipher.iv
                ?: throw LocalAiCryptoException(
                    LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                    "موتور رمزنگاری بردار تصادفی IV تولید نکرد."
                )
            if (generatedIv.size != GCM_IV_BYTES) {
                throw LocalAiCryptoException(
                    LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                    "طول IV تولیدشده (${generatedIv.size}) با استاندارد ۱۲ بایت AES-GCM منطبق نیست."
                )
            }
            cipher.updateAAD(header)
            if (associatedData.isNotEmpty()) {
                cipher.updateAAD(associatedData)
            }
            generatedIv to cipher.doFinal(plaintext)
        } catch (e: LocalAiCryptoException) {
            throw e
        } catch (e: Exception) {
            invalidateCachedKey()
            LocalAiSafeLogger.error("AndroidKeystoreCryptoProvider", "keystore_encrypt_failed", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                message = "رمزنگاری با AndroidKeyStore ممکن نشد؛ از نوشتن کلید غیررمزنگاری‌شده جلوگیری شد.",
                cause = e
            )
        }

        val output = ByteBuffer.allocate(header.size + iv.size + encrypted.size)
        output.put(header)
        output.put(iv)
        output.put(encrypted)
        return output.array()
    }

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        return decryptWithMetadata(ciphertext, associatedData).plaintext
    }

    override fun decryptWithMetadata(ciphertext: ByteArray, associatedData: ByteArray): DecryptedPayload {
        val minHeaderBytes = MAGIC_HEADER.size + 1
        if (ciphertext.size < minHeaderBytes) {
            throw LocalAiCryptoException(
                LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                "داده رمزنگاری‌شده کوتاه‌تر از سرآیند معتبر است."
            )
        }

        val magic = ciphertext.copyOfRange(0, MAGIC_HEADER.size)
        if (!magic.contentEquals(MAGIC_HEADER)) {
            throw LocalAiCryptoException(
                LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                "سرآیند فایل رمزنگاری‌شده Local AI نامعتبر است."
            )
        }

        return when (val version = ciphertext[MAGIC_HEADER.size]) {
            FORMAT_VERSION_V2 -> decryptV2KeystoreOnly(ciphertext, associatedData)
            FORMAT_VERSION_V1 -> decryptV1WithExplicitLegacySupport(ciphertext, associatedData)
            else -> throw LocalAiCryptoException(
                LocalAiCryptoErrorCode.UNSUPPORTED_VERSION,
                "نسخه قالب رمزنگاری ($version) پشتیبانی نمی‌شود."
            )
        }
    }

    /**
     * Explicitly migrates pre-Phase-3 v1 files that were encrypted using a legacy fallback `.key`
     * onto AndroidKeyStore v2 envelopes. Only zeroes and deletes the legacy `.key` file after
     * every supplied file succeeds and passes round-trip Keystore verification.
     */
    fun migrateLegacyEncryptedFiles(targets: List<Pair<File, ByteArray>>): CryptoMigrationResult {
        if (!hasLegacyFallbackKey()) {
            return CryptoMigrationResult(
                migratedCount = 0,
                skippedAlreadyKeystoreCount = targets.count { it.first.exists() },
                failedCount = 0,
                legacyKeyDeleted = false,
                messageFa = "کلید قدیمی برای مهاجرت وجود ندارد."
            )
        }

        // Verify AndroidKeyStore is healthy before touching any file
        requireKeystoreKey()

        var migrated = 0
        var alreadyKeystore = 0
        var failed = 0

        for ((file, aad) in targets) {
            if (!file.exists() || !file.isFile) continue
            try {
                val raw = file.readBytes()
                if (raw.isEmpty()) continue
                val result = decryptWithMetadata(raw, aad)
                if (result.decryptedWithLegacyFallbackKey) {
                    LocalAiAtomicFileIo.writeEncryptedAtomically(
                        targetFile = file,
                        plaintext = result.plaintext,
                        associatedData = aad,
                        cryptoProvider = this
                    )
                    // Verify round-trip decryption strictly under Keystore v2
                    val verified = decryptWithMetadata(file.readBytes(), aad)
                    if (verified.decryptedWithLegacyFallbackKey || !verified.plaintext.contentEquals(result.plaintext)) {
                        throw LocalAiCryptoException(
                            LocalAiCryptoErrorCode.LEGACY_MIGRATION_FAILED,
                            "تأیید پس از مهاجرت فایل به Keystore ناموفق بود."
                        )
                    }
                    migrated++
                } else {
                    alreadyKeystore++
                }
            } catch (e: Exception) {
                failed++
                LocalAiSafeLogger.error("AndroidKeystoreCryptoProvider", "legacy_file_migration_failed", e)
            }
        }

        var legacyKeyDeleted = false
        if (failed == 0) {
            legacyKeyDeleted = securelyDeleteLegacyFallbackKey()
            LocalAiSafeLogger.info(
                component = "AndroidKeystoreCryptoProvider",
                event = "legacy_key_migration_completed",
                metadata = mapOf(
                    "migrated" to migrated,
                    "alreadyKeystore" to alreadyKeystore,
                    "legacyKeyDeleted" to legacyKeyDeleted
                )
            )
        } else {
            LocalAiSafeLogger.warn(
                component = "AndroidKeystoreCryptoProvider",
                event = "legacy_key_retained_due_to_migration_failures",
                metadata = mapOf("migrated" to migrated, "failed" to failed)
            )
        }

        return CryptoMigrationResult(
            migratedCount = migrated,
            skippedAlreadyKeystoreCount = alreadyKeystore,
            failedCount = failed,
            legacyKeyDeleted = legacyKeyDeleted,
            messageFa = if (failed == 0) {
                "مهاجرت امن داده‌ها به AndroidKeyStore با موفقیت انجام شد ($migrated فایل)."
            } else {
                "مهاجرت $failed فایل ناموفق بود؛ برای جلوگیری از ازدست‌رفتن داده، کلید قدیمی دست‌نخورده حفظ شد."
            }
        )
    }

    private fun decryptV2KeystoreOnly(ciphertext: ByteArray, associatedData: ByteArray): DecryptedPayload {
        val headerLen = MAGIC_HEADER.size + 2 // magic (4) + version (1) + keySource (1)
        val minSize = headerLen + GCM_IV_BYTES + GCM_TAG_BYTES
        if (ciphertext.size < minSize) {
            throw LocalAiCryptoException(
                LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                "فایل رمزنگاری‌شده نسخه ۲ ناقص یا آسیب‌دیده است."
            )
        }

        val header = ciphertext.copyOfRange(0, headerLen)
        val keySource = header[MAGIC_HEADER.size + 1]
        if (keySource != KEY_SOURCE_ANDROID_KEYSTORE) {
            throw LocalAiCryptoException(
                LocalAiCryptoErrorCode.UNSUPPORTED_VERSION,
                "منبع کلید ثبت‌شده در فایل ($keySource) معتبر نیست."
            )
        }

        val iv = ciphertext.copyOfRange(headerLen, headerLen + GCM_IV_BYTES)
        val body = ciphertext.copyOfRange(headerLen + GCM_IV_BYTES, ciphertext.size)
        val key = requireKeystoreKey()

        val plaintext = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            if (associatedData.isNotEmpty()) {
                cipher.updateAAD(associatedData)
            }
            cipher.doFinal(body)
        } catch (e: AEADBadTagException) {
            LocalAiSafeLogger.error("AndroidKeystoreCryptoProvider", "gcm_auth_failed_v2", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.AUTHENTICATION_FAILED,
                message = "اصالت داده رمزنگاری‌شده تأیید نشد (کلید نامنطبق یا فایل دستکاری‌شده است).",
                cause = e
            )
        } catch (e: Exception) {
            invalidateCachedKey()
            LocalAiSafeLogger.error("AndroidKeystoreCryptoProvider", "keystore_decrypt_failed_v2", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                message = "رمزگشایی با AndroidKeyStore ناموفق بود؛ فایل دست‌نخورده حفظ شد.",
                cause = e
            )
        }

        return DecryptedPayload(plaintext = plaintext, decryptedWithLegacyFallbackKey = false)
    }

    private fun decryptV1WithExplicitLegacySupport(ciphertext: ByteArray, associatedData: ByteArray): DecryptedPayload {
        val headerLen = MAGIC_HEADER.size + 1
        val minSize = headerLen + GCM_IV_BYTES + GCM_TAG_BYTES
        if (ciphertext.size < minSize) {
            throw LocalAiCryptoException(
                LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                "فایل رمزنگاری‌شده نسخه ۱ ناقص یا آسیب‌دیده است."
            )
        }

        val iv = ciphertext.copyOfRange(headerLen, headerLen + GCM_IV_BYTES)
        val body = ciphertext.copyOfRange(headerLen + GCM_IV_BYTES, ciphertext.size)

        // Strict policy: AndroidKeyStore MUST be available; never silently fall back on Keystore outage.
        val keystoreKey = requireKeystoreKey()

        try {
            val plaintext = decryptRawAesGcm(keystoreKey, iv, body, associatedData)
            return DecryptedPayload(plaintext = plaintext, decryptedWithLegacyFallbackKey = false)
        } catch (authFailure: AEADBadTagException) {
            // Read-only recovery path ONLY if a pre-existing legacy .key file already exists from pre-Phase-3.
            val legacyKey = readExistingLegacyFallbackKeyOrNull()
            if (legacyKey != null) {
                try {
                    val plaintext = decryptRawAesGcm(legacyKey, iv, body, associatedData)
                    LocalAiSafeLogger.warn(
                        component = "AndroidKeystoreCryptoProvider",
                        event = "legacy_v1_payload_decrypted_for_migration"
                    )
                    return DecryptedPayload(plaintext = plaintext, decryptedWithLegacyFallbackKey = true)
                } catch (legacyAuthFailure: AEADBadTagException) {
                    throw LocalAiCryptoException(
                        code = LocalAiCryptoErrorCode.AUTHENTICATION_FAILED,
                        message = "رمزگشایی فایل قدیمی با هیچ‌یک از کلیدهای معتبر ممکن نشد.",
                        cause = legacyAuthFailure
                    )
                }
            }
            LocalAiSafeLogger.error("AndroidKeystoreCryptoProvider", "gcm_auth_failed_v1", authFailure)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.AUTHENTICATION_FAILED,
                message = "اصالت داده رمزنگاری‌شده تأیید نشد و داده قابل بازیابی نیست.",
                cause = authFailure
            )
        } catch (e: Exception) {
            invalidateCachedKey()
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                message = "خطا در دسترسی به AndroidKeyStore هنگام رمزگشایی.",
                cause = e
            )
        }
    }

    private fun decryptRawAesGcm(
        key: SecretKey,
        iv: ByteArray,
        body: ByteArray,
        associatedData: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        if (associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }
        return cipher.doFinal(body)
    }

    @Synchronized
    private fun requireKeystoreKey(): SecretKey {
        cachedKeystoreKey?.let { return it }
        return try {
            val key = keystoreBackend.getOrCreateSecretKey(keyAlias)
            cachedKeystoreKey = key
            key
        } catch (e: Exception) {
            cachedKeystoreKey = null
            LocalAiSafeLogger.error("AndroidKeystoreCryptoProvider", "keystore_unavailable", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE,
                message = "AndroidKeyStore در دسترس نیست؛ برای حفظ امنیت، کلید متنی روی حافظه ساخته نمی‌شود و داده‌های قبلی حفظ می‌شوند.",
                cause = e
            )
        }
    }

    private fun readExistingLegacyFallbackKeyOrNull(): SecretKey? {
        val file = legacyFallbackKeyFile()
        if (!file.exists() || !file.isFile || file.length() != LEGACY_KEY_BYTES.toLong()) {
            return null
        }
        return runCatching {
            SecretKeySpec(file.readBytes(), "AES")
        }.getOrNull()
    }

    private fun securelyDeleteLegacyFallbackKey(): Boolean {
        val file = legacyFallbackKeyFile()
        if (!file.exists()) return true
        runCatching {
            FileOutputStream(file, false).use { fos ->
                fos.write(ByteArray(LEGACY_KEY_BYTES))
                fos.flush()
                fos.fd.sync()
            }
        }
        return LocalAiAtomicFileIo.deleteAndVerify(file)
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "hadafmand_local_ai_master_v1"

        /**
         * Lightweight existence check for a pre-Phase-3 legacy fallback `.key` file.
         * Does NOT initialize AndroidKeyStore or any Local AI component during Cold Start.
         */
        fun hasLegacyFallbackKeyFile(
            context: Context,
            keyAlias: String = DEFAULT_KEY_ALIAS
        ): Boolean {
            val file = File(File(context.applicationContext.noBackupFilesDir, "local_ai_keys"), "$keyAlias.key")
            return file.exists() && file.isFile && file.length() == LEGACY_KEY_BYTES.toLong()
        }
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val LEGACY_KEY_BYTES = 32
        private const val FORMAT_VERSION_V1: Byte = 1
        private const val FORMAT_VERSION_V2: Byte = 2
        private const val KEY_SOURCE_ANDROID_KEYSTORE: Byte = 1
        private val MAGIC_HEADER = byteArrayOf('H'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'I'.code.toByte())
    }
}

/**
 * Atomic file write helper with fsync for encrypted private Local AI files.
 */
object LocalAiAtomicFileIo {

    fun writeEncryptedAtomically(
        targetFile: File,
        plaintext: ByteArray,
        associatedData: ByteArray,
        cryptoProvider: LocalAiCryptoProvider
    ) {
        val parent = targetFile.parentFile ?: error("Target file has no parent directory")
        if (!parent.exists()) parent.mkdirs()

        val encrypted = cryptoProvider.encrypt(plaintext, associatedData)
        val tempFile = File(parent, "${targetFile.name}.tmp")
        FileOutputStream(tempFile).use { fos ->
            fos.write(encrypted)
            fos.flush()
            fos.fd.sync()
        }
        if (!tempFile.renameTo(targetFile)) {
            if (targetFile.exists()) targetFile.delete()
            check(tempFile.renameTo(targetFile)) {
                tempFile.delete()
                "Atomic rename failed for ${targetFile.name}"
            }
        }
    }

    fun readEncryptedOrNull(
        targetFile: File,
        associatedData: ByteArray,
        cryptoProvider: LocalAiCryptoProvider
    ): ByteArray? {
        return readEncryptedWithMigration(targetFile, associatedData, cryptoProvider)?.plaintext
    }

    /**
     * Reads and decrypts [targetFile]. If it was a pre-Phase-3 legacy fallback v1 file and
     * AndroidKeyStore is now available, atomically upgrades the file in-place to Keystore v2.
     * Throws [LocalAiCryptoException] on Keystore outages or GCM authentication failures
     * without modifying or deleting the file.
     */
    fun readEncryptedWithMigration(
        targetFile: File,
        associatedData: ByteArray,
        cryptoProvider: LocalAiCryptoProvider
    ): DecryptedPayload? {
        if (!targetFile.exists() || !targetFile.isFile) return null
        val bytes = targetFile.readBytes()
        if (bytes.isEmpty()) return null
        val decoded = cryptoProvider.decryptWithMetadata(bytes, associatedData)
        if (decoded.decryptedWithLegacyFallbackKey) {
            runCatching {
                writeEncryptedAtomically(
                    targetFile = targetFile,
                    plaintext = decoded.plaintext,
                    associatedData = associatedData,
                    cryptoProvider = cryptoProvider
                )
                LocalAiSafeLogger.info(
                    component = "LocalAiAtomicFileIo",
                    event = "legacy_encrypted_file_upgraded_to_keystore_v2"
                )
            }.onFailure { err ->
                LocalAiSafeLogger.warn(
                    component = "LocalAiAtomicFileIo",
                    event = "legacy_in_place_upgrade_deferred",
                    metadata = mapOf("errorType" to err.javaClass.simpleName)
                )
            }
        }
        return decoded
    }

    /**
     * Deletes a file and verifies physical absence before returning true.
     */
    fun deleteAndVerify(file: File): Boolean {
        if (!file.exists()) return true
        file.delete()
        return !file.exists()
    }
}
