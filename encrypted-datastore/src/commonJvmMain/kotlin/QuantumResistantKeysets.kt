package com.dayanruben.datastore.encrypted

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.Parameters
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.aead.AesGcmParameters
import com.google.crypto.tink.aead.AesGcmSivParameters
import com.google.crypto.tink.aead.ChaCha20Poly1305Parameters
import com.google.crypto.tink.aead.XChaCha20Poly1305Parameters
import com.google.crypto.tink.proto.KeyStatusType
import com.google.crypto.tink.streamingaead.AesCtrHmacStreamingParameters
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingParameters
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingParameters.HashType
import java.security.GeneralSecurityException

/**
 * Validation policy for Tink keysets. CNSA 2.0 specifies AES-256 and SHA-384 or SHA-512
 * (NSA advisory PP-26-4956). The default uses HKDF-SHA-512 for streaming keys.
 *
 * During rotation, enabled non-primary keys may meet [SYMMETRIC_256] so they can still
 * decrypt existing ciphertext. Disabled and destroyed keys are ignored.
 */
public enum class KeysetPolicy {
    CNSA_2_0,
    SYMMETRIC_256,
}

/** A keyset contains an enabled key outside the selected policy. */
public class WeakKeysetException(message: String) : GeneralSecurityException(message)

/** Validates the keyset before obtaining a registered Tink AEAD primitive. */
@JvmOverloads
@Throws(GeneralSecurityException::class)
public fun KeysetHandle.quantumResistantAead(policy: KeysetPolicy = KeysetPolicy.CNSA_2_0): Aead {
    validatePolicy(policy, "cnsa2AeadParameters()")
    return getPrimitive(RegistryConfiguration.get(), Aead::class.java)
}

/** Validates the keyset before obtaining a registered Tink streaming AEAD primitive. */
@JvmOverloads
@Throws(GeneralSecurityException::class)
public fun KeysetHandle.quantumResistantStreamingAead(
    policy: KeysetPolicy = KeysetPolicy.CNSA_2_0,
): StreamingAead {
    validatePolicy(policy, "cnsa2StreamingAeadParameters()")
    return getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
}

/** AES-256-GCM parameters with a 12-byte IV and a 16-byte tag. */
public fun cnsa2AeadParameters(): AesGcmParameters = AesGcmParameters.builder()
    .setKeySizeBytes(32)
    .setIvSizeBytes(12)
    .setTagSizeBytes(16)
    .setVariant(AesGcmParameters.Variant.TINK)
    .build()

/** AES-256-GCM streaming parameters with HKDF-SHA-512 and a 256-bit derived key. */
@JvmOverloads
public fun cnsa2StreamingAeadParameters(
    ciphertextSegmentSizeBytes: Int = 4096,
): AesGcmHkdfStreamingParameters = AesGcmHkdfStreamingParameters.builder()
    .setKeySizeBytes(32)
    .setDerivedAesGcmKeySizeBytes(32)
    .setHkdfHashType(HashType.SHA512)
    .setCiphertextSegmentSizeBytes(ciphertextSegmentSizeBytes)
    .build()

private fun KeysetHandle.validatePolicy(policy: KeysetPolicy, replacement: String) {
    // Tink may be unable to parse a destroyed entry. Inspect its status before accessing the key.
    keysetInfo.keyInfoList.forEachIndexed { index, info ->
        if (info.status != KeyStatusType.ENABLED) return@forEachIndexed
        val entry = getAt(index)
        val parameters = entry.key.parameters
        val required = if (entry.isPrimary) policy else KeysetPolicy.SYMMETRIC_256
        if (!parameters.meets(required)) {
            val guidance = if (required == KeysetPolicy.CNSA_2_0 && parameters.meets(KeysetPolicy.SYMMETRIC_256)) {
                " Rotate to a primary from $replacement or explicitly select KeysetPolicy.SYMMETRIC_256."
            } else {
                ""
            }
            throw WeakKeysetException("${parameters.javaClass.simpleName} is outside KeysetPolicy.$required.$guidance")
        }
    }
}

private fun Parameters.meets(policy: KeysetPolicy): Boolean = when (this) {
    is AesGcmParameters -> keySizeBytes == 32 && ivSizeBytes == 12 && tagSizeBytes == 16
    is AesGcmSivParameters -> keySizeBytes == 32
    is AesGcmHkdfStreamingParameters -> keySizeBytes == 32 && derivedAesGcmKeySizeBytes == 32 &&
        (hkdfHashType == HashType.SHA512 ||
            (policy == KeysetPolicy.SYMMETRIC_256 && hkdfHashType == HashType.SHA256))
    is ChaCha20Poly1305Parameters, is XChaCha20Poly1305Parameters -> policy == KeysetPolicy.SYMMETRIC_256
    is AesCtrHmacStreamingParameters ->
        policy == KeysetPolicy.SYMMETRIC_256 && keySizeBytes == 32 && derivedKeySizeBytes == 32
    else -> false
}
