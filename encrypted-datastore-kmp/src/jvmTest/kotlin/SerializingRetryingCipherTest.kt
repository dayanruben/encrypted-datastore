package com.dayanruben.datastore.encrypted.kmp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.security.InvalidKeyException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.IllegalBlockSizeException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class FakeKeyStoreException(message: String) : Exception(message)

private class FakeDataStoreCipher(
    private val behavior: suspend (attempt: Int) -> ByteArray,
) : DataStoreCipher {
    val attempts = AtomicInteger(0)

    override suspend fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
        behavior(attempts.incrementAndGet())

    override suspend fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
        behavior(attempts.incrementAndGet())
}

private fun transientHandleEviction(): EncryptionException = EncryptionException(
    "DataStore decryption failed",
    IllegalBlockSizeException("evicted").apply { initCause(FakeKeyStoreException("Invalid operation handle")) },
)

class SerializingRetryingCipherTest {
    @Test
    fun serializesConcurrentCallsAcrossDistinctCipherInstancesSharingOneMutex() = runTest {
        val mutex = Mutex()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val delegate = object : DataStoreCipher {
            override suspend fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                val now = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                try {
                    delay(1)
                    return plaintext
                } finally {
                    inFlight.decrementAndGet()
                }
            }

            override suspend fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
                encrypt(ciphertext, associatedData)
        }
        val ciphers = listOf(
            SerializingRetryingCipher(delegate, mutex),
            SerializingRetryingCipher(delegate, mutex),
        )
        (0 until 30).map { index ->
            async(Dispatchers.Default) {
                val cipher = ciphers[index % ciphers.size]
                cipher.encrypt(byteArrayOf(index.toByte()), byteArrayOf())
                cipher.decrypt(byteArrayOf(index.toByte()), byteArrayOf())
            }
        }.awaitAll()
        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun retriesTransientHandleEvictionOnEncryptAndDecryptUntilSuccess() = runTest {
        val delays = mutableListOf<Long>()
        val delegate = FakeDataStoreCipher { attempt ->
            if (attempt <= 2) throw transientHandleEviction()
            byteArrayOf(42)
        }
        val cipher = SerializingRetryingCipher(delegate, Mutex(), delayFn = { delays += it })

        assertContentEquals(byteArrayOf(42), cipher.encrypt(byteArrayOf(1), byteArrayOf()))
        assertEquals(3, delegate.attempts.get())
        assertEquals(listOf(20L, 40L), delays)

        delays.clear()
        delegate.attempts.set(0)
        assertContentEquals(byteArrayOf(42), cipher.decrypt(ByteArray(32), byteArrayOf()))
        assertEquals(3, delegate.attempts.get())
        assertEquals(listOf(20L, 40L), delays)
    }

    @Test
    fun doesNotRetryAuthenticationExceptionOrKeyStorageException() = runTest {
        val nonRetryable = listOf<Throwable>(
            AuthenticationException(),
            KeyStorageException("key unavailable"),
            EncryptionException("wrapped", AuthenticationException()),
            EncryptionException("wrapped", KeyStorageException("inner")),
            EncryptionException("wrapped", InvalidKeyException("inner")),
        )
        for (failure in nonRetryable) {
            val delegate = FakeDataStoreCipher { throw failure }
            val cipher = SerializingRetryingCipher(delegate, Mutex())
            assertFailsWith<EncryptionException> { cipher.encrypt(byteArrayOf(1), byteArrayOf()) }
            assertEquals(1, delegate.attempts.get(), "expected no retry for $failure")
        }
    }

    @Test
    fun rethrowsLastExceptionWhenMaxAttemptsExhausted() = runTest {
        val delays = mutableListOf<Long>()
        var failureCount = 0
        val delegate = FakeDataStoreCipher {
            failureCount++
            throw EncryptionException("failure-$failureCount", transientHandleEviction().cause)
        }
        val cipher = SerializingRetryingCipher(delegate, Mutex(), delayFn = { delays += it })

        val ex = assertFailsWith<EncryptionException> { cipher.encrypt(byteArrayOf(1), byteArrayOf()) }
        assertEquals("failure-3", ex.message)
        assertEquals(3, delegate.attempts.get())
        assertEquals(listOf(20L, 40L), delays)
    }

    @Test
    fun propagatesCancellationImmediatelyDuringBackoff() = runTest {
        val enteredBackoff = CompletableDeferred<Unit>()
        val delegate = FakeDataStoreCipher { throw transientHandleEviction() }
        val cipher = SerializingRetryingCipher(
            delegate,
            Mutex(),
            delayFn = {
                enteredBackoff.complete(Unit)
                delay(Long.MAX_VALUE)
            },
        )
        val job = async { cipher.encrypt(byteArrayOf(1), byteArrayOf()) }
        enteredBackoff.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertEquals(1, delegate.attempts.get())
    }

    @Test
    fun propagatesCancellationImmediatelyWhileWaitingForMutex() = runTest {
        val mutex = Mutex()
        mutex.lock()
        val delegate = FakeDataStoreCipher { byteArrayOf(1) }
        val cipher = SerializingRetryingCipher(delegate, mutex)
        val job = async(start = CoroutineStart.UNDISPATCHED) { cipher.encrypt(byteArrayOf(1), byteArrayOf()) }
        yield()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertEquals(0, delegate.attempts.get())
        mutex.unlock()
    }
}
