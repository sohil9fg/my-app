package com.hadafmand.app.ui.profile

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.backup.BackupArchiveManager
import com.hadafmand.app.core.backup.BackupPreview
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.work.ReminderScheduler
import com.hadafmand.app.core.storage.BoundedStreamReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BackupUiState(
    val isBusy: Boolean = false,
    val pendingRestorePreview: BackupPreview? = null,
    val statusMessageFa: String? = null,
    val errorMessageFa: String? = null
)

/**
 * ViewModel managing encrypted `.hdfbak` export, non-destructive inspect/preview,
 * generational crash-safe restore, and manual attachment GC + reminder reconciliation.
 */
class BackupViewModel(
    private val backupArchiveManager: BackupArchiveManager,
    private val attachmentStorageManager: AttachmentStorageManager,
    private val reminderScheduler: ReminderScheduler
) : ViewModel() {

    private val _uiState = MutableStateFlow(BackupUiState())
    val uiState: StateFlow<BackupUiState> = _uiState.asStateFlow()

    private var stagedEncryptedBytes: ByteArray? = null
    private var stagedPassphrase: CharArray? = null

    fun exportBackupToUri(context: Context, uri: Uri, passphraseText: String) {
        val passChars = passphraseText.toCharArray()
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessageFa = null, errorMessageFa = null) }
            try {
                val encrypted = backupArchiveManager.exportEncryptedBackup(passphrase = passChars)
                withContext(Dispatchers.IO) {
                    context.applicationContext.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(encrypted)
                        out.flush()
                    } ?: throw IllegalStateException("امکان ذخیره فایل پشتیبان در مسیر انتخاب‌شده وجود ندارد.")
                }
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        statusMessageFa = "پشتیبان رمزنگاری‌شده (.hdfbak) با موفقیت ایجاد و ذخیره شد (${encrypted.size / 1024} کیلوبایت)."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessageFa = t.message ?: "خطا در ایجاد پشتیبان رمزنگاری‌شده."
                    )
                }
            } finally {
                passChars.fill('\u0000')
            }
        }
    }

    fun inspectBackupFromUri(context: Context, uri: Uri, passphraseText: String) {
        val passChars = passphraseText.toCharArray()
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessageFa = null, errorMessageFa = null) }
            try {
                val bytes = withContext(Dispatchers.IO) {
                    context.applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                        BoundedStreamReader.readBytesBounded(
                            input = input,
                            maxBytes = 128L * 1024L * 1024L,
                            limitExceededMessageFa = "حجم فایل پشتیبان بیش از سقف امن مجاز (۱۲۸ مگابایت) است."
                        )
                    } ?: throw IllegalStateException("امکان خواندن فایل پشتیبان وجود ندارد.")
                }
                val preview = backupArchiveManager.inspectBackup(bytes, passChars.copyOf())
                clearStagedRestore()
                stagedEncryptedBytes = bytes
                stagedPassphrase = passChars.copyOf()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        pendingRestorePreview = preview
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessageFa = t.message ?: "رمزگشایی یا اعتبارسنجی فایل پشتیبان ناموفق بود."
                    )
                }
            } finally {
                passChars.fill('\u0000')
            }
        }
    }

    fun confirmAndExecuteRestore() {
        val bytes = stagedEncryptedBytes ?: return
        val pass = stagedPassphrase ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessageFa = null, errorMessageFa = null) }
            try {
                val result = backupArchiveManager.restoreBackup(bytes, pass.copyOf())
                reminderScheduler.reconcileRemindersOnStartup()
                clearStagedRestore()
                val totalRows = result.restoredTableRowCounts.values.sum()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        pendingRestorePreview = null,
                        statusMessageFa = "بازیابی کامل با موفقیت انجام شد ($totalRows رکورد دیتابیس و ${result.restoredAttachmentCount} فایل پیوست)."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessageFa = t.message ?: "بازیابی فایل پشتیبان با خطا مواجه شد."
                    )
                }
            }
        }
    }

    fun cancelPendingRestore() {
        clearStagedRestore()
        _uiState.update { it.copy(pendingRestorePreview = null) }
    }

    fun runStorageAndReminderHealthCheck() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessageFa = null, errorMessageFa = null) }
            try {
                val recovery = backupArchiveManager.reconcileInterruptedRestoreOnStartup()
                val gc = attachmentStorageManager.runIdempotentGarbageCollection()
                val reminders = reminderScheduler.reconcileRemindersOnStartup()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        statusMessageFa = "بررسی سلامت انجام شد: ${gc.deletedPendingRecords} رکورد پیوست پاک‌سازی، ${gc.markedMissingFiles} پیوست مفقود مشخص و ${reminders.ensuredActiveWorkCount} یادآور فعال همگام‌سازی شد." +
                            if (recovery.hadInterruptedRestore) " (${recovery.messageFa})" else ""
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessageFa = t.message ?: "خطا در بررسی سلامت حافظه و یادآورها."
                    )
                }
            }
        }
    }

    fun dismissMessages() {
        _uiState.update { it.copy(statusMessageFa = null, errorMessageFa = null) }
    }

    override fun onCleared() {
        super.onCleared()
        clearStagedRestore()
    }

    private fun clearStagedRestore() {
        stagedPassphrase?.fill('\u0000')
        stagedPassphrase = null
        stagedEncryptedBytes = null
    }

    companion object {
        fun factory(
            backupArchiveManager: BackupArchiveManager,
            attachmentStorageManager: AttachmentStorageManager,
            reminderScheduler: ReminderScheduler
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return BackupViewModel(
                    backupArchiveManager = backupArchiveManager,
                    attachmentStorageManager = attachmentStorageManager,
                    reminderScheduler = reminderScheduler
                ) as T
            }
        }
    }
}
