package com.cydoniancitizen.bingee.data.credential

import com.cydoniancitizen.bingee.core.credential.TmdbCredential
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class EncryptedTmdbCredentialStore @Inject constructor(
    private val cipher: TmdbCredentialCipher,
    private val file: TmdbCredentialFile
) : TmdbCredentialStore {
    private val accessMutex = Mutex()

    override suspend fun read(): AppResult<TmdbCredential?> = access {
        file.read()?.let { TmdbCredential(cipher.decrypt(it)) }
    }

    override suspend fun save(credential: TmdbCredential): AppResult<Unit> = access {
        file.write(cipher.encrypt(credential.reveal()))
    }

    override suspend fun delete(): AppResult<Unit> = access {
        file.delete()
        cipher.deleteKey()
    }

    private suspend fun <T> access(block: () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        accessMutex.withLock {
            try {
                AppResult.Success(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppResult.Failure(AppError.CorruptedData)
            }
        }
    }
}

internal interface TmdbCredentialCipher {
    fun encrypt(value: String): ByteArray

    fun decrypt(value: ByteArray): String

    fun deleteKey()
}

internal interface TmdbCredentialFile {
    fun read(): ByteArray?

    fun write(value: ByteArray)

    fun delete()
}
