package com.dayanruben.datastore.encrypted.kmp

import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import java.security.KeyStore
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidKeystoreCipherTest {
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Test
    fun createsNonExportableKeyAndReopens() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        try {
            val created = createAndroidKeystoreCipher(alias)
            val plaintext = "persisted".encodeToByteArray()
            val ciphertext = created.encrypt(plaintext, byteArrayOf(1))
            assertNull(keyStore().getKey(alias, null).encoded)
            assertContentEquals(plaintext, openAndroidKeystoreCipher(alias).decrypt(ciphertext, byteArrayOf(1)))
            assertFailsWith<AuthenticationException> { created.decrypt(ciphertext, byteArrayOf(2)) }
        } finally { keyStore().deleteEntry(alias) }
    }

    @Test
    fun duplicateCreationCannotReplaceTheExistingKey() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        try {
            val first = createAndroidKeystoreCipher(alias)
            val ciphertext = first.encrypt(byteArrayOf(7), byteArrayOf())
            assertFailsWith<KeyStorageException> { createAndroidKeystoreCipher(alias) }
            assertContentEquals(byteArrayOf(7), openAndroidKeystoreCipher(alias).decrypt(ciphertext, byteArrayOf()))
        } finally { keyStore().deleteEntry(alias) }
    }

    @Test
    fun concurrentCreatesHaveOnlyOneWinner() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        try {
            val results = (0 until 10).map {
                async(Dispatchers.Default) { runCatching { createAndroidKeystoreCipher(alias) } }
            }.awaitAll()
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(9, results.count { it.exceptionOrNull() is KeyStorageException })
            val ciphertext = results.single { it.isSuccess }.getOrThrow().encrypt(byteArrayOf(9), byteArrayOf())
            assertContentEquals(byteArrayOf(9), openAndroidKeystoreCipher(alias).decrypt(ciphertext, byteArrayOf()))
        } finally { keyStore().deleteEntry(alias) }
    }

    @Test
    fun missingKeyIsNotRecreatedAndBlankAliasIsRejected() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        assertFailsWith<KeyStorageException> { openAndroidKeystoreCipher(alias) }
        assertFalse(keyStore().containsAlias(alias))
        assertFailsWith<IllegalArgumentException> { createAndroidKeystoreCipher(" ") }
        assertFailsWith<IllegalArgumentException> { openAndroidKeystoreCipher("") }
    }

    @Test
    fun refusesAnExistingKeyWithTheWrongSecurityParameters() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        try {
            val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(128)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generator.generateKey()
            assertFailsWith<KeyStorageException> { openAndroidKeystoreCipher(alias) }
        } finally { keyStore().deleteEntry(alias) }
    }
    @Test
    fun unlockedDeviceKeyRoundTripsAndReopens() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        try {
            val cipher = createAndroidKeystoreCipher(alias, AndroidKeystoreKeyOptions(requireUnlockedDevice = true))
            val associatedData = "ad".encodeToByteArray()
            val plaintext = "v".encodeToByteArray()
            val ciphertext = cipher.encrypt(plaintext, associatedData)
            assertContentEquals(plaintext, openAndroidKeystoreCipher(alias).decrypt(ciphertext, associatedData))
        } finally { keyStore().deleteEntry(alias) }
    }

    @Test
    fun strongBoxRequestFailsWithoutLeavingKey() = runTest {
        val alias = "encrypted-datastore-test-${UUID.randomUUID()}"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            val options = AndroidKeystoreKeyOptions(requireStrongBox = true)
            if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)) {
                createAndroidKeystoreCipher(alias, options)
                assertTrue(keyStore().containsAlias(alias))
            } else {
                assertFailsWith<KeyStorageException> { createAndroidKeystoreCipher(alias, options) }
                assertFalse(keyStore().containsAlias(alias))
                assertNotNull(createAndroidKeystoreCipher(alias))
            }
        } finally { keyStore().deleteEntry(alias) }
    }

    @Test
    fun concurrentEncryptAndDecryptAcrossMultipleAliasesSucceeds() = runTest {
        val aliasA = "encrypted-datastore-test-${UUID.randomUUID()}"
        val aliasB = "encrypted-datastore-test-${UUID.randomUUID()}"
        try {
            val cipherA = createAndroidKeystoreCipher(aliasA)
            val cipherB = createAndroidKeystoreCipher(aliasB)
            val ciphers = listOf(cipherA, openAndroidKeystoreCipher(aliasA), cipherB, openAndroidKeystoreCipher(aliasB))
            (0 until 40).map { index ->
                async(Dispatchers.Default) {
                    val cipher = ciphers[index % ciphers.size]
                    val plaintext = "payload-$index".encodeToByteArray()
                    val associatedData = byteArrayOf(index.toByte())
                    val ciphertext = cipher.encrypt(plaintext, associatedData)
                    assertContentEquals(plaintext, cipher.decrypt(ciphertext, associatedData))
                }
            }.awaitAll()
        } finally {
            keyStore().deleteEntry(aliasA)
            keyStore().deleteEntry(aliasB)
        }
    }

    @Test
    fun defaultOptionsEqualExplicitDefaults() {
        assertEquals(AndroidKeystoreKeyOptions(), AndroidKeystoreKeyOptions(requireStrongBox = false, requireUnlockedDevice = false))
    }
}
