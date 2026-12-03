package com.hadafmand.app.core.backup

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Exact 45-byte binary header for `.hdfbak` encrypted archives.
 *
 * Layout (big-endian):
 * - `[0..7]`   8 bytes: Magic ASCII `HDFBAK01`
 * - `[8]`      1 byte : Format Version (`1`)
 * - `[9..12]`  4 bytes: KDF Algorithm ID (`1` = PBKDF2-HMAC-SHA256)
 * - `[13..16]` 4 bytes: KDF Iteration Count (150,000..2,000,000)
 * - `[17..32]` 16 bytes: Cryptographic random Salt
 * - `[33..44]` 12 bytes: AES-256-GCM IV (Nonce)
 * Total = **45 bytes**, bound in full as AES-256-GCM **AAD** (`cipher.updateAAD(headerBytes)`).
 */
data class HdfbakHeader(
    val formatVersion: Byte,
    val kdfId: Int,
    val iterations: Int,
    val salt: ByteArray,
    val iv: ByteArray
) {
    fun toByteArray(): ByteArray {
        require(salt.size == KdfParameterPolicy.SALT_LENGTH_BYTES)
        require(iv.size == KdfParameterPolicy.IV_LENGTH_BYTES)
        val buffer = ByteBuffer.allocate(HEADER_SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC_BYTES)
        buffer.put(formatVersion)
        buffer.putInt(kdfId)
        buffer.putInt(iterations)
        buffer.put(salt)
        buffer.put(iv)
        return buffer.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HdfbakHeader) return false
        return formatVersion == other.formatVersion &&
            kdfId == other.kdfId &&
            iterations == other.iterations &&
            salt.contentEquals(other.salt) &&
            iv.contentEquals(other.iv)
    }

    override fun hashCode(): Int {
        var result = formatVersion.toInt()
        result = 31 * result + kdfId
        result = 31 * result + iterations
        result = 31 * result + salt.contentHashCode()
        result = 31 * result + iv.contentHashCode()
        return result
    }

    companion object {
        val MAGIC_BYTES: ByteArray = "HDFBAK01".toByteArray(StandardCharsets.US_ASCII)
        const val CURRENT_FORMAT_VERSION: Byte = 1
        const val HEADER_SIZE_BYTES: Int = 45
    }
}

class HdfbakCryptoException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

object HdfbakFormat {

    fun encrypt(
        plaintextZipBytes: ByteArray,
        passphrase: CharArray,
        iterations: Int = KdfParameterPolicy.PROJECT_TARGET_ITERATIONS
    ): ByteArray {
        val validation = KdfParameterPolicy.validatePassphraseForExport(passphrase)
        if (!validation.isValid) {
            throw HdfbakCryptoException(validation.errorMessageFa ?: "گذرواژه پشتیبان معتبر نیست.")
        }
        KdfParameterPolicy.validateRestoreIterations(iterations)

        val salt = KdfParameterPolicy.generateSecureRandomBytes(KdfParameterPolicy.SALT_LENGTH_BYTES)
        val iv = KdfParameterPolicy.generateSecureRandomBytes(KdfParameterPolicy.IV_LENGTH_BYTES)
        val header = HdfbakHeader(
            formatVersion = HdfbakHeader.CURRENT_FORMAT_VERSION,
            kdfId = KdfParameterPolicy.KDF_ID_PBKDF2_HMAC_SHA256,
            iterations = iterations,
            salt = salt,
            iv = iv
        )
        val headerBytes = header.toByteArray()
        require(headerBytes.size == HdfbakHeader.HEADER_SIZE_BYTES)

        val key = KdfParameterPolicy.deriveAes256Key(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            key,
            GCMParameterSpec(KdfParameterPolicy.GCM_TAG_BITS, iv)
        )
        cipher.updateAAD(headerBytes)
        val ciphertext = cipher.doFinal(plaintextZipBytes)

        val out = ByteArray(headerBytes.size + ciphertext.size)
        System.arraycopy(headerBytes, 0, out, 0, headerBytes.size)
        System.arraycopy(ciphertext, 0, out, headerBytes.size, ciphertext.size)
        return out
    }

    fun parseHeader(encryptedBytes: ByteArray): HdfbakHeader {
        if (encryptedBytes.size < HdfbakHeader.HEADER_SIZE_BYTES + 16) {
            throw HdfbakCryptoException("فایل پشتیبان خراب یا ناقص است.")
        }
        val buffer = ByteBuffer.wrap(encryptedBytes, 0, HdfbakHeader.HEADER_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(8)
        buffer.get(magic)
        if (!magic.contentEquals(HdfbakHeader.MAGIC_BYTES)) {
            throw HdfbakCryptoException("فرمت فایل پشتیبان .hdfbak معتبر نیست.")
        }
        val version = buffer.get()
        if (version != HdfbakHeader.CURRENT_FORMAT_VERSION) {
            throw HdfbakCryptoException("نسخه فایل پشتیبان ($version) پشتیبانی نمی‌شود.")
        }
        val kdfId = buffer.int
        if (kdfId != KdfParameterPolicy.KDF_ID_PBKDF2_HMAC_SHA256) {
            throw HdfbakCryptoException("الگوریتم مشتق‌سازی کلید ($kdfId) پشتیبانی نمی‌شود.")
        }
        val iterations = buffer.int
        try {
            KdfParameterPolicy.validateRestoreIterations(iterations)
        } catch (e: IllegalArgumentException) {
            throw HdfbakCryptoException(e.message ?: "پارامترهای KDF نامعتبر است.", e)
        }
        val salt = ByteArray(KdfParameterPolicy.SALT_LENGTH_BYTES)
        buffer.get(salt)
        val iv = ByteArray(KdfParameterPolicy.IV_LENGTH_BYTES)
        buffer.get(iv)
        return HdfbakHeader(
            formatVersion = version,
            kdfId = kdfId,
            iterations = iterations,
            salt = salt,
            iv = iv
        )
    }

    fun decrypt(
        encryptedBytes: ByteArray,
        passphrase: CharArray
    ): Pair<HdfbakHeader, ByteArray> {
        val header = parseHeader(encryptedBytes)
        val headerBytes = encryptedBytes.copyOfRange(0, HdfbakHeader.HEADER_SIZE_BYTES)
        val ciphertextLength = encryptedBytes.size - HdfbakHeader.HEADER_SIZE_BYTES
        val key = KdfParameterPolicy.deriveAes256Key(passphrase, header.salt, header.iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(KdfParameterPolicy.GCM_TAG_BITS, header.iv)
        )
        cipher.updateAAD(headerBytes)
        return try {
            val plaintext = cipher.doFinal(encryptedBytes, HdfbakHeader.HEADER_SIZE_BYTES, ciphertextLength)
            header to plaintext
        } catch (e: AEADBadTagException) {
            throw HdfbakCryptoException(
                "گذرواژه نادرست است یا فایل پشتیبان (یا هدر آن) دستکاری شده است.",
                e
            )
        } catch (e: Exception) {
            throw HdfbakCryptoException("خطا در رمزگشایی فایل پشتیبان: ${e.message}", e)
        }
    }
}
