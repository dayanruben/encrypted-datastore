package com.dayanruben.datastore.encrypted.kmp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.decodeHex
import java.security.InvalidKeyException
import java.security.Key
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.Cipher
import javax.crypto.CipherSpi
import javax.crypto.IllegalBlockSizeException
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class JcaDataStoreCipherTest {
    @Test
    fun decryptsTheIndependentKnownAnswer() = runTest {
        val cipher = JcaDataStoreCipher(SecretKeySpec(ByteArray(32), "AES"))
        assertContentEquals(byteArrayOf(), cipher.decrypt(
            ("00".repeat(12) + "530f8afbc74536b9a963b4f1c4cb738b").decodeHex().toByteArray(), byteArrayOf(),
        ))
    }

    @Test
    fun interoperatesWithThePortableProviderInBothDirections() = runTest {
        val jca = JcaDataStoreCipher(SecretKeySpec(ByteArray(32), "AES"))
        val portable = aesGcmCipher(ByteArray(32))
        val plaintext = "cross-provider".encodeToByteArray()
        val aad = byteArrayOf(1, 2)
        assertContentEquals(plaintext, portable.decrypt(jca.encrypt(plaintext, aad), aad))
        assertContentEquals(plaintext, jca.decrypt(portable.encrypt(plaintext, aad), aad))
        assertFailsWith<AuthenticationException> { jca.decrypt(portable.encrypt(plaintext, aad), byteArrayOf(3)) }
    }

    @Test
    fun concurrentOperationsHaveIndependentCipherState() = runTest {
        val jca = JcaDataStoreCipher(SecretKeySpec(ByteArray(32), "AES"))
        (0 until 100).map { value ->
            async(Dispatchers.Default) {
                val plaintext = value.toString().encodeToByteArray()
                assertContentEquals(plaintext, jca.decrypt(jca.encrypt(plaintext, byteArrayOf()), byteArrayOf()))
            }
        }.awaitAll()
    }

    @Test
    fun decryptMapsAeadBadTagExceptionToAuthenticationException() = runTest {
        val cipher = JcaDataStoreCipher(SecretKeySpec(ByteArray(32), "AES"))
        val encrypted = cipher.encrypt("hello".encodeToByteArray(), byteArrayOf(1))
        val tampered = encrypted.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0xFF).toByte() }
        assertFailsWith<AuthenticationException> { cipher.decrypt(tampered, byteArrayOf(1)) }
    }

    @Test
    fun decryptMapsTruncatedCiphertextToAuthenticationException() = runTest {
        val cipher = JcaDataStoreCipher(SecretKeySpec(ByteArray(32), "AES"))
        assertFailsWith<AuthenticationException> { cipher.decrypt(ByteArray(27), byteArrayOf()) }
    }

    @Test
    fun decryptMapsIllegalBlockSizeExceptionToEncryptionExceptionNotAuthenticationException() = runTest {
        val cipher = JcaDataStoreCipher(
            key = SecretKeySpec(ByteArray(32), "AES"),
            cipherFactory = { throwingCipher(IllegalBlockSizeException("evicted").apply { initCause(Exception("Invalid operation handle")) }) },
        )
        val ex = assertFailsWith<EncryptionException> { cipher.decrypt(ByteArray(32), byteArrayOf()) }
        assertFalse(ex is AuthenticationException)
        assertEquals("DataStore decryption failed", ex.message)
    }

    @Test
    fun decryptMapsProviderExceptionToEncryptionExceptionNotAuthenticationException() = runTest {
        val cipher = JcaDataStoreCipher(
            key = SecretKeySpec(ByteArray(32), "AES"),
            cipherFactory = { throwingCipher(ProviderException("Keystore error")) },
        )
        val ex = assertFailsWith<EncryptionException> { cipher.decrypt(ByteArray(32), byteArrayOf()) }
        assertFalse(ex is AuthenticationException)
        assertEquals("DataStore decryption failed", ex.message)
    }

    @Test
    fun decryptMapsInvalidKeyExceptionToKeyStorageException() = runTest {
        val cipher = JcaDataStoreCipher(
            key = SecretKeySpec(ByteArray(32), "AES"),
            cipherFactory = { throwingCipher(InvalidKeyException("key invalidated")) },
        )
        assertFailsWith<KeyStorageException> { cipher.decrypt(ByteArray(32), byteArrayOf()) }
    }
}

private val throwingCipherProvider: Provider = Cipher.getInstance("AES/GCM/NoPadding").provider

private fun throwingCipher(failure: Exception): Cipher =
    object : Cipher(ThrowingCipherSpi(failure), throwingCipherProvider, "AES/GCM/NoPadding") {}

private class ThrowingCipherSpi(private val failure: Exception) : CipherSpi() {
    override fun engineGetBlockSize(): Int = 16
    override fun engineGetOutputSize(inputLen: Int): Int = inputLen + 16
    override fun engineGetIV(): ByteArray = ByteArray(12)
    override fun engineGetParameters(): java.security.AlgorithmParameters? = null
    override fun engineInit(opmode: Int, key: Key?, random: SecureRandom?) = throw failure
    override fun engineInit(opmode: Int, key: Key?, params: java.security.AlgorithmParameters?, random: SecureRandom?) =
        throw failure
    override fun engineInit(opmode: Int, key: Key?, params: AlgorithmParameterSpec?, random: SecureRandom?) = throw failure
    override fun engineSetMode(mode: String?) {}
    override fun engineSetPadding(padding: String?) {}
    override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray? = null
    override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int, output: ByteArray?, outputOffset: Int): Int = 0
    override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray? = throw failure
    override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int, output: ByteArray?, outputOffset: Int): Int =
        throw failure
}
