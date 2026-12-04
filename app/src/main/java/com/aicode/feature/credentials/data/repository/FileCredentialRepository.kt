package com.aicode.feature.credentials.data.repository

import android.content.Context
import com.aicode.core.util.FileLogger
import com.aicode.feature.credentials.domain.model.GitCredential
import com.aicode.feature.credentials.domain.repository.CredentialRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** App and local Git helpers share the same encoded file through a stable private directory. */
@Singleton
class FileCredentialRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : CredentialRepository {
    private val store = GitCredentialFileStore(context.filesDir.canonicalFile)
    private val mutex = Mutex()
    // An unavailable store does not crash App startup. Mutations still revalidate and fail closed.
    private val _credentials = MutableStateFlow(initialCredentials())
    override fun getAll(): Flow<List<GitCredential>> = _credentials

    private fun initialCredentials(): List<GitCredential> = try {
        store.read()
    } catch (_: Exception) {
        FileLogger.w(TAG, "Git credential storage is unavailable")
        emptyList()
    }

    override suspend fun findForHost(host: String): GitCredential? = mutex.withLock {
        val normalized = runCatching { GitCredentialFileCodec.normalizeHost(host) }.getOrNull() ?: return@withLock null
        val current = store.read()
        _credentials.value = current
        current.firstOrNull { it.host == normalized }
    }

    override suspend fun save(credential: GitCredential) = mutex.withLock {
        val host = GitCredentialFileCodec.normalizeHost(credential.host)
        val current = store.read()
        val updated = current.filterNot { it.host == host } +
            GitCredential(host, host, credential.username.trim(), credential.token)
        store.write(updated)
        _credentials.value = updated
        FileLogger.i(TAG, "Git credential saved")
    }

    override suspend fun delete(id: String) = mutex.withLock {
        val current = store.read()
        val updated = current.filterNot { it.id == id }
        store.write(updated)
        _credentials.value = updated
        FileLogger.i(TAG, "Git credential deleted")
    }

    /** Synchronous store preparation is also used by every capture; startup migration is idempotent. */
    suspend fun migrateToEncoded() = mutex.withLock {
        try {
            _credentials.value = store.read()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            _credentials.value = emptyList()
            FileLogger.w(TAG, "Git credential migration is unavailable")
        }
    }

    private companion object { const val TAG = "FileCredentialRepo" }
}
