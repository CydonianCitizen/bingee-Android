package com.cydoniancitizen.bingee.data.importexport

import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class StagedBackupFile(val file: File, val byteCount: Long, val sha256Hex: String) {
    fun delete() {
        file.delete()
    }

    /**
     * Re-computes SHA-256 over [file] in bounded chunks and verifies that both exact byte length
     * and cryptographic digest still match the originally acquired source.
     */
    fun verifyIntegrity(): Boolean {
        if (!file.isFile || file.length() != byteCount) return false
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var total = 0L
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                    total += read
                }
            }
            total == byteCount && digest.digest().toHexLower() == sha256Hex
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private companion object {
        const val STREAM_BUFFER_BYTES = 64 * 1024
    }
}

internal sealed interface BackupAcquireResult {
    data class Success(val staged: StagedBackupFile) : BackupAcquireResult

    data class Failure(val kind: BackupFailureKind) : BackupAcquireResult
}

/**
 * Private staging storage for restore acquisition and export temp files under `noBackupFilesDir`.
 *
 * `noBackupFilesDir` is excluded from Android Auto Backup and Device-to-Device transfer by
 * platform contract and is outside the `FileProvider` `cache-path` (`backup_exports/`), preventing
 * unauthorized sharing or cloud backup leakage of staged user history.
 */
@Singleton
internal class BackupStagingFileStore internal constructor(private val rootDirectory: File) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, STAGING_ROOT_DIR))

    private val restoreDirectory = File(rootDirectory, RESTORE_SUBDIR)
    private val exportDirectory = File(rootDirectory, EXPORT_SUBDIR)

    fun cleanupStale(maxAgeMillis: Long = STALE_FILE_MAX_AGE_MILLIS) {
        cleanupBefore(System.currentTimeMillis() - maxAgeMillis)
    }

    fun cleanupBefore(cutoff: Long) {
        cleanupDirectory(restoreDirectory, cutoff)
        cleanupDirectory(exportDirectory, cutoff)
    }

    /**
     * Acquires a backup from a single non-seekable [InputStream] open into a private temporary file,
     * copying incrementally in bounded chunks while computing SHA-256 and enforcing [maxBytes].
     */
    suspend fun acquireFromStream(
        openStream: () -> InputStream?,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES
    ): BackupAcquireResult = withContext(Dispatchers.IO) {
        var tempFile: File? = null
        var committed = false
        try {
            if (!restoreDirectory.exists() && !restoreDirectory.mkdirs()) {
                return@withContext BackupAcquireResult.Failure(BackupFailureKind.UNREADABLE)
            }
            cleanupStale()
            val target = File.createTempFile(RESTORE_FILENAME_PREFIX, ".json", restoreDirectory)
            tempFile = target

            val source = openStream()
                ?: return@withContext BackupAcquireResult.Failure(BackupFailureKind.UNREADABLE)

            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var totalBytes = 0L
            var exceededLimit = false

            source.use { input ->
                FileOutputStream(target).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (totalBytes + read > maxBytes) {
                            exceededLimit = true
                            break
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalBytes += read
                    }
                    if (!exceededLimit) output.flush()
                }
            }
            if (exceededLimit) {
                return@withContext BackupAcquireResult.Failure(BackupFailureKind.TOO_LARGE)
            }

            committed = true
            BackupAcquireResult.Success(
                StagedBackupFile(
                    file = target,
                    byteCount = totalBytes,
                    sha256Hex = digest.digest().toHexLower()
                )
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            val kind = when {
                failure.isInsufficientStorageError() -> BackupFailureKind.INSUFFICIENT_STORAGE
                failure is IOException || failure is SecurityException -> BackupFailureKind.UNREADABLE
                else -> BackupFailureKind.UNREADABLE
            }
            BackupAcquireResult.Failure(kind)
        } finally {
            // Runs after FileOutputStream is closed so deletion succeeds on Windows as well as POSIX/Android.
            if (!committed) tempFile?.delete()
        }
    }

    /**
     * Creates a private temporary file outside the FileProvider share path for streaming v4 export
     * prior to copying to a SAF output URI. Deletes the temporary file on any error or cancellation.
     */
    suspend fun createExportTempFile(write: suspend (File) -> Unit): File = withContext(Dispatchers.IO) {
        if (!exportDirectory.exists() && !exportDirectory.mkdirs()) {
            throw IOException("Unable to create export staging directory")
        }
        cleanupStale()
        val file = File.createTempFile(EXPORT_FILENAME_PREFIX, ".json", exportDirectory)
        try {
            write(file)
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
        file
    }

    private fun cleanupDirectory(directory: File, cutoffMillis: Long) {
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoffMillis) {
                file.delete()
            }
        }
    }

    private companion object {
        const val STAGING_ROOT_DIR = "backup_staging"
        const val RESTORE_SUBDIR = "restore"
        const val EXPORT_SUBDIR = "export"
        const val RESTORE_FILENAME_PREFIX = "bingee-restore-"
        const val EXPORT_FILENAME_PREFIX = "bingee-export-"
        const val STREAM_BUFFER_BYTES = 64 * 1024
        val STALE_FILE_MAX_AGE_MILLIS = TimeUnit.HOURS.toMillis(6)
    }
}

internal fun ByteArray.toHexLower(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val value = this[i].toInt() and 0xFF
        chars[i * 2] = HEX_DIGITS[value ushr 4]
        chars[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
    }
    return String(chars)
}

internal fun Throwable.isInsufficientStorageError(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 12) {
        if (current is SQLiteFullException) return true
        val isErrnoNoSpace = try {
            current is ErrnoException && current.errno == OsConstants.ENOSPC
        } catch (_: LinkageError) {
            false
        } catch (_: RuntimeException) {
            // Host JVM stub android.jar throws RuntimeException("Stub!") on Android-only classes.
            false
        }
        if (isErrnoNoSpace) return true
        val message = current.message
        if (message != null && (
                message.contains("ENOSPC", ignoreCase = true) ||
                    message.contains("No space left on device", ignoreCase = true) ||
                    message.contains("not enough space", ignoreCase = true) ||
                    message.contains("database or disk is full", ignoreCase = true)
                )
        ) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

private val HEX_DIGITS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
)
