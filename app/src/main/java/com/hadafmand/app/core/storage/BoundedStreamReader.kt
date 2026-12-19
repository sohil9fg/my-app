package com.hadafmand.app.core.storage

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Bounded streaming reader preventing unbounded `InputStream.readBytes()` allocations on
 * user-supplied SAF URIs (MEDIUM-01). Reads in 8 KiB chunks and fails fast if [maxBytes] is exceeded.
 */
object BoundedStreamReader {
    private const val BUFFER_SIZE = 8 * 1024

    fun readBytesBounded(
        input: InputStream,
        maxBytes: Long,
        limitExceededMessageFa: String = "حجم فایل انتخاب‌شده بیش از سقف مجاز است."
    ): ByteArray {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException(limitExceededMessageFa)
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
