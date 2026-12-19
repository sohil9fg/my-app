package com.hadafmand.app.storage

import com.hadafmand.app.core.storage.BoundedStreamReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class BoundedStreamReaderTest {
    @Test
    fun readBytesBounded_readsPayloadWithinLimit() {
        val payload = ByteArray(1024) { (it % 127).toByte() }
        val result = BoundedStreamReader.readBytesBounded(ByteArrayInputStream(payload), maxBytes = 1024L)
        assertArrayEquals(payload, result)
    }

    @Test
    fun readBytesBounded_rejectsPayloadExceedingLimit() {
        val payload = ByteArray(2048) { 1 }
        assertThrows(IllegalArgumentException::class.java) {
            BoundedStreamReader.readBytesBounded(
                input = ByteArrayInputStream(payload),
                maxBytes = 1024L,
                limitExceededMessageFa = "بیش از سقف مجاز"
            )
        }
    }
}
