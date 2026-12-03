package com.hadafmand.app.core.backup

import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic KDF & Passphrase policy for `.hdfbak` encrypted backups.
 *
 * Security invariants:
 * - Default export iterations: [PROJECT_TARGET_ITERATIONS] = 600,000 (PBKDF2WithHmacSHA256).
 * - Minimum accepted iterations on restore: [MINIMUM_RESTORE_FLOOR] = 150,000.
 * - Maximum accepted iterations on restore: [MAXIMUM_RESTORE_CEILING] = 2,000,000 (prevents CPU DoS).
 * - Strong passphrase policy: minimum 12 chars, >= 4 distinct chars, rejects simple repeats and
 *   obvious sequential strings.
 */
object KdfParameterPolicy {

    const val KDF_ID_PBKDF2_HMAC_SHA256: Int = 1
    const val PROJECT_TARGET_ITERATIONS: Int = 600_000
    const val MINIMUM_RESTORE_FLOOR: Int = 150_000
    const val MAXIMUM_RESTORE_CEILING: Int = 2_000_000

    const val KEY_LENGTH_BITS: Int = 256
    const val SALT_LENGTH_BYTES: Int = 16
    const val IV_LENGTH_BYTES: Int = 12
    const val GCM_TAG_BITS: Int = 128

    const val MIN_PASSPHRASE_LENGTH: Int = 12
    const val MIN_DISTINCT_CHARS: Int = 4

    data class PassphraseValidationResult(
        val isValid: Boolean,
        val errorMessageFa: String? = null
    )

    fun validatePassphraseForExport(passphrase: CharArray): PassphraseValidationResult {
        if (passphrase.size < MIN_PASSPHRASE_LENGTH) {
            return PassphraseValidationResult(
                isValid = false,
                errorMessageFa = "گذرواژه پشتیبان باید حداقل $MIN_PASSPHRASE_LENGTH کاراکتر باشد."
            )
        }
        val asString = String(passphrase)
        if (asString.isBlank()) {
            return PassphraseValidationResult(
                isValid = false,
                errorMessageFa = "گذرواژه نمی‌تواند خالی یا فقط فاصله باشد."
            )
        }
        val distinctCount = passphrase.toSet().size
        if (distinctCount < MIN_DISTINCT_CHARS) {
            return PassphraseValidationResult(
                isValid = false,
                errorMessageFa = "گذرواژه بیش از حد تکراری است؛ حداقل $MIN_DISTINCT_CHARS کاراکتر متفاوت استفاده کنید."
            )
        }
        if (isSimpleSequential(asString)) {
            return PassphraseValidationResult(
                isValid = false,
                errorMessageFa = "گذرواژه‌های ترتیبی ساده (مانند 123456789012 یا abcdefghijkl) مجاز نیستند."
            )
        }
        return PassphraseValidationResult(isValid = true)
    }

    fun validateRestoreIterations(iterations: Int) {
        require(iterations in MINIMUM_RESTORE_FLOOR..MAXIMUM_RESTORE_CEILING) {
            "تعداد تکرار KDF ($iterations) خارج از بازه امن مجاز ($MINIMUM_RESTORE_FLOOR..$MAXIMUM_RESTORE_CEILING) است."
        }
    }

    fun deriveAes256Key(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int
    ): SecretKeySpec {
        validateRestoreIterations(iterations)
        require(salt.size == SALT_LENGTH_BYTES) {
            "Salt length must be $SALT_LENGTH_BYTES bytes"
        }
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_LENGTH_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val keyBytes = factory.generateSecret(spec).encoded
            try {
                SecretKeySpec(keyBytes, "AES")
            } finally {
                keyBytes.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    fun generateSecureRandomBytes(length: Int): ByteArray =
        ByteArray(length).also { SecureRandom().nextBytes(it) }

    private fun isSimpleSequential(text: String): Boolean {
        val lower = text.lowercase()
        var ascendingSteps = 0
        var descendingSteps = 0
        for (i in 1 until lower.length) {
            val diff = lower[i].code - lower[i - 1].code
            if (diff == 1) ascendingSteps++
            if (diff == -1) descendingSteps++
        }
        val threshold = lower.length - 2
        return ascendingSteps >= threshold || descendingSteps >= threshold
    }
}
