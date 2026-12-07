package com.dayanruben.datastore.encrypted.kmp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.InvalidKeyException
import javax.crypto.AEADBadTagException

private const val MAX_CAUSE_DEPTH = 16
private val transientKeyStoreMarkers = listOf("invalid operation handle", "too_many_operations", "operation handle")

private fun Throwable.isTransientKeyStoreSignal(): Boolean {
    if (!javaClass.name.endsWith("KeyStoreException")) return false
    val message = message ?: return false
    val lower = message.lowercase()
    return transientKeyStoreMarkers.any { lower.contains(it) }
}

/**
 * True when the failure chain indicates a transient Android Keystore operation-handle eviction
 * (Keystore 1 devices can drop in-flight operation handles under concurrency). Genuine
 * authentication failures and key-availability errors are never transient.
 */
internal fun Throwable.isTransientKeystoreOperationFailure(): Boolean {
    var sawNonRetryable = false
    var sawTransientKeyStore = false
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH && visited.add(current)) {
        when (current) {
            is AuthenticationException,
            is AEADBadTagException,
            is InvalidKeyException,
            is KeyStorageException,
            -> sawNonRetryable = true
        }
        if (!sawTransientKeyStore && current.isTransientKeyStoreSignal()) sawTransientKeyStore = true
        current = current.cause
        depth++
    }
    return sawTransientKeyStore && !sawNonRetryable
}

/**
 * Serializes cipher calls through [mutex] and retries transient Keystore operation-handle
 * evictions with exponential backoff. A fresh delegate call (and therefore a fresh JCA
 * [javax.crypto.Cipher] inside [JcaDataStoreCipher]) runs on every attempt. The mutex is released
 * while backing off so other callers are not blocked by a retry delay.
 */
internal class SerializingRetryingCipher(
    private val delegate: DataStoreCipher,
    private val mutex: Mutex,
    private val maxAttempts: Int = 3,
    private val baseBackoffMillis: Long = 20L,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) : DataStoreCipher {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        require(baseBackoffMillis >= 0) { "baseBackoffMillis must be non-negative" }
    }

    override suspend fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
        retry { delegate.encrypt(plaintext, associatedData) }

    override suspend fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
        retry { delegate.decrypt(ciphertext, associatedData) }

    private suspend fun <T> retry(block: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return mutex.withLock { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt == maxAttempts || !e.isTransientKeystoreOperationFailure()) throw e
                delayFn(baseBackoffMillis * (1L shl (attempt - 1)))
                attempt++
            }
        }
    }
}
