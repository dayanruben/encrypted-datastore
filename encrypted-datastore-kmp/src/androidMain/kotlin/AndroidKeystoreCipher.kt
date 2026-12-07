package com.dayanruben.datastore.encrypted.kmp

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private val keyCreationMutex = Mutex()
private val keystoreOperationMutex = Mutex()

/**
 * Optional Android 9+ protections for a newly provisioned Keystore key.
 *
 * With [requireUnlockedDevice], API 28–30 still allow symmetric encryption while locked.
 * On API 31–34, removing the secure screen lock can delete the key and prevent recovery of
 * existing ciphertext. See
 * [Android's API notes](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setUnlockedDeviceRequired(boolean)).
 */
public class AndroidKeystoreKeyOptions(
    public val requireStrongBox: Boolean = false,
    public val requireUnlockedDevice: Boolean = false,
) {
    override fun equals(other: Any?): Boolean = other is AndroidKeystoreKeyOptions &&
        requireStrongBox == other.requireStrongBox && requireUnlockedDevice == other.requireUnlockedDevice

    override fun hashCode(): Int = 31 * requireStrongBox.hashCode() + requireUnlockedDevice.hashCode()

    override fun toString(): String =
        "AndroidKeystoreKeyOptions(requireStrongBox=$requireStrongBox, requireUnlockedDevice=$requireUnlockedDevice)"
}

/** Creates a new nonexportable AES-256-GCM key with the default [AndroidKeystoreKeyOptions]. */
public suspend fun createAndroidKeystoreCipher(alias: String): DataStoreCipher =
    createAndroidKeystoreCipher(alias, AndroidKeystoreKeyOptions())

/**
 * Explicitly creates a new nonexportable AES-256-GCM key. An existing [alias] is never replaced.
 *
 * Use only during first-time provisioning; reopen with [openAndroidKeystoreCipher] on subsequent
 * launches. Creation is serialized within this process. Coordinate provisioning outside this API
 * if multiple processes share the alias. Use [options] to require StrongBox or an unlocked device
 * on Android 9 or newer. Cancellation can occur after the platform persists a key; inspect/open
 * it on retry.
 */
public suspend fun createAndroidKeystoreCipher(
    alias: String,
    options: AndroidKeystoreKeyOptions,
): DataStoreCipher {
    require(alias.isNotBlank()) { "Keystore alias must not be blank" }
    if (Build.VERSION.SDK_INT < 28) {
        if (options.requireStrongBox) throw KeyStorageException("StrongBox requires Android 9 (API 28) or newer")
        if (options.requireUnlockedDevice) {
            throw KeyStorageException("Unlocked-device protection requires Android 9 (API 28) or newer")
        }
    }
    return withContext(Dispatchers.IO) {
        keyCreationMutex.withLock {
            try {
                val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (store.containsAlias(alias)) throw KeyStorageException("DataStore key already exists")
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                if (Build.VERSION.SDK_INT >= 28) {
                    if (options.requireStrongBox) spec.setIsStrongBoxBacked(true)
                    if (options.requireUnlockedDevice) spec.setUnlockedDeviceRequired(true)
                }
                try {
                    generator.init(spec.build())
                    SerializingRetryingCipher(JcaDataStoreCipher(generator.generateKey()), mutex = keystoreOperationMutex)
                } catch (e: StrongBoxUnavailableException) {
                    val failure = KeyStorageException("StrongBox is not available on this device", cause = e)
                    try {
                        if (store.containsAlias(alias)) store.deleteEntry(alias)
                    } catch (cleanup: Exception) {
                        failure.addSuppressed(cleanup)
                    }
                    throw failure
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: KeyStorageException) {
                throw e
            } catch (e: Exception) {
                throw KeyStorageException("DataStore key creation failed", cause = e)
            }
        }
    }
}

/** Opens an existing key. A missing, invalidated, or inaccessible key is never recreated. */
public suspend fun openAndroidKeystoreCipher(alias: String): DataStoreCipher {
    require(alias.isNotBlank()) { "Keystore alias must not be blank" }
    return withContext(Dispatchers.IO) {
        keyCreationMutex.withLock {
            try {
                val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                val key = store.getKey(alias, null) as? SecretKey
                    ?: throw KeyStorageException("DataStore key does not exist or is not an AES key")
                if (key.algorithm != KeyProperties.KEY_ALGORITHM_AES) {
                    throw KeyStorageException("DataStore key is not an AES key")
                }
                val info = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                    .getKeySpec(key, KeyInfo::class.java) as KeyInfo
                val requiredPurposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                if (info.keySize != 256 || info.purposes and requiredPurposes != requiredPurposes ||
                    KeyProperties.BLOCK_MODE_GCM !in info.blockModes ||
                    KeyProperties.ENCRYPTION_PADDING_NONE !in info.encryptionPaddings
                ) {
                    throw KeyStorageException("DataStore key does not meet AES-256-GCM requirements")
                }
                SerializingRetryingCipher(JcaDataStoreCipher(key), mutex = keystoreOperationMutex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: KeyStorageException) {
                throw e
            } catch (e: Exception) {
                throw KeyStorageException("DataStore key could not be opened", cause = e)
            }
        }
    }
}
