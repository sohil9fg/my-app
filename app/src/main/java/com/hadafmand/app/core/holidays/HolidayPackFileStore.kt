package com.hadafmand.app.core.holidays

import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Injectable filesystem abstraction for [OfficialHolidayPackManager].
 *
 * Isolates disk writes, `fsync`, best-effort parent-directory sync, atomic rename, and
 * cleanup so production uses real local storage while unit tests can deterministically
 * inject I/O failures at any commit/rollback stage.
 */
interface HolidayPackFileStore {
    fun ensureDirectory(dir: File)
    fun exists(file: File): Boolean
    fun isFile(file: File): Boolean
    fun listFiles(dir: File): List<File>
    fun lastModified(file: File): Long
    fun readBoundedFileBytes(file: File, maxBytes: Int): ByteArray
    fun readBoundedStreamBytes(inputStream: InputStream, maxBytes: Int): ByteArray
    fun writeAndSync(file: File, data: ByteArray)
    fun copyAndSync(source: File, destination: File, maxBytes: Int): ByteArray
    fun syncDirectoryBestEffort(dir: File): Boolean
    fun rename(from: File, to: File): Boolean
    fun delete(file: File): Boolean
}

/**
 * Default local filesystem implementation of [HolidayPackFileStore].
 *
 * Durability note:
 * - File writes and fallback copies always flush and invoke [java.io.FileDescriptor.sync].
 * - Parent directory fsync is attempted via `FileChannel.open(dir.toPath(), READ).force(true)`
 *   on Android API 26+ (best-effort; Android `minSdk = 24` and certain FUSE/sandboxed
 *   filesystems do not expose `O_RDONLY` directory `fsync` through Java NIO).
 * - Because POSIX `rename` cannot be combined with universal directory fsync on API 24–25,
 *   [OfficialHolidayPackManager] pairs deterministic `.tmp`, `.bak`, `.quarantined`, and `.journal`
 *   paths with SHA-256-verified startup recovery (including Copy + Flush + Sync + Verify fallback
 *   when `rename` fails) to survive mid-commit crashes.
 */
class DefaultHolidayPackFileStore : HolidayPackFileStore {

    override fun ensureDirectory(dir: File) {
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Unable to create holiday pack storage directory: ${dir.path}")
        }
        if (!dir.isDirectory) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_STORAGE_PATH,
                message = "Holiday pack storage path is not a directory: ${dir.path}"
            )
        }
    }

    override fun exists(file: File): Boolean = file.exists()

    override fun isFile(file: File): Boolean = file.isFile

    override fun listFiles(dir: File): List<File> =
        if (dir.exists() && dir.isDirectory) dir.listFiles()?.toList().orEmpty() else emptyList()

    override fun lastModified(file: File): Long = file.lastModified()

    override fun readBoundedFileBytes(file: File, maxBytes: Int): ByteArray {
        val length = file.length()
        if (length > maxBytes.toLong()) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.FILE_TOO_LARGE,
                message = "Persisted holiday pack size $length exceeds maximum allowed $maxBytes bytes"
            )
        }
        return file.inputStream().use { readBoundedStreamBytes(it, maxBytes) }
    }

    override fun readBoundedStreamBytes(inputStream: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(DEFAULT_IO_BUFFER_SIZE)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = inputStream.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.FILE_TOO_LARGE,
                    message = "Holiday pack stream exceeded maximum allowed size of $maxBytes bytes"
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    override fun writeAndSync(file: File, data: ByteArray) {
        FileOutputStream(file).use { fos ->
            fos.write(data)
            fos.flush()
            fos.fd.sync()
        }
        if (!file.exists() || !file.isFile || file.length() != data.size.toLong()) {
            throw IOException("Holiday pack file verification failed after sync: ${file.name}")
        }
    }

    override fun copyAndSync(source: File, destination: File, maxBytes: Int): ByteArray {
        val bytes = readBoundedFileBytes(source, maxBytes)
        writeAndSync(destination, bytes)
        return bytes
    }

    override fun syncDirectoryBestEffort(dir: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        return runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
            true
        }.getOrDefault(false)
    }

    override fun rename(from: File, to: File): Boolean = from.renameTo(to)

    override fun delete(file: File): Boolean = file.delete()

    companion object {
        private const val DEFAULT_IO_BUFFER_SIZE: Int = 8 * 1024
    }
}
