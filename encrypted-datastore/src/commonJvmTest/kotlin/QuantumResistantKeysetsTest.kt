package com.dayanruben.datastore.encrypted

import com.google.crypto.tink.KeyStatus
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.Parameters
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.streamingaead.AesCtrHmacStreamingParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

internal class QuantumResistantKeysetsTest {
    init {
        AeadConfig.register()
        StreamingAeadConfig.register()
    }

    private fun gen(name: String) = KeysetHandle.generateNew(KeyTemplates.get(name))

    private fun entry(parameters: Parameters) =
        KeysetHandle.generateEntryFromParameters(parameters).withRandomId()

    @Test
    fun cnsaAcceptsAes256Gcm() { assertNotNull(gen("AES256_GCM").quantumResistantAead()) }
    @Test
    fun cnsaAcceptsCnsa2Parameters() {
        assertNotNull(KeysetHandle.generateNew(cnsa2AeadParameters()).quantumResistantAead())
        assertNotNull(KeysetHandle.generateNew(cnsa2StreamingAeadParameters()).quantumResistantStreamingAead())
    }
    @Test
    fun cnsaRejectsAes128Gcm() {
        assertContains(assertFailsWith<WeakKeysetException> { gen("AES128_GCM").quantumResistantAead() }.message!!, "AesGcmParameters")
    }
    @Test
    fun cnsaRejectsXChaChaButSymmetric256AcceptsIt() {
        assertFailsWith<WeakKeysetException> { gen("XCHACHA20_POLY1305").quantumResistantAead() }
        assertNotNull(gen("XCHACHA20_POLY1305").quantumResistantAead(KeysetPolicy.SYMMETRIC_256))
    }
    @Test
    fun rejectsUnsupportedAeadTypeUnderBothPolicies() {
        KeysetPolicy.entries.forEach { p ->
            assertContains(assertFailsWith<WeakKeysetException> { gen("AES256_CTR_HMAC_SHA256").quantumResistantAead(p) }.message!!, "AesCtrHmacAeadParameters")
        }
    }
    @Test
    fun defaultPolicyRejectsSha256StreamingPrimaryWithGuidance() {
        val e = assertFailsWith<WeakKeysetException> { gen("AES256_GCM_HKDF_4KB").quantumResistantStreamingAead() }
        assertContains(e.message!!, "SYMMETRIC_256")
        assertContains(e.message!!, "cnsa2StreamingAeadParameters")
        assertNotNull(gen("AES256_GCM_HKDF_4KB").quantumResistantStreamingAead(KeysetPolicy.SYMMETRIC_256))
    }
    @Test
    fun cnsaAcceptsRotationFromSha256StreamingKey() {
        val h = KeysetHandle.newBuilder()
            .addEntry(entry(cnsa2StreamingAeadParameters()).makePrimary())
            .addEntry(KeysetHandle.generateEntryFromParametersName("AES256_GCM_HKDF_4KB").withRandomId())
            .build()
        assertNotNull(h.quantumResistantStreamingAead())
    }
    @Test
    fun rejectsEnabledWeakNonPrimaryKey() {
        val h = KeysetHandle.newBuilder()
            .addEntry(KeysetHandle.generateEntryFromParametersName("AES256_GCM").withRandomId().makePrimary())
            .addEntry(KeysetHandle.generateEntryFromParametersName("AES128_GCM").withRandomId())
            .build()
        KeysetPolicy.entries.forEach { p -> assertFailsWith<WeakKeysetException> { h.quantumResistantAead(p) } }
    }
    @Test
    fun ignoresDisabledWeakKey() {
        val h = KeysetHandle.newBuilder()
            .addEntry(KeysetHandle.generateEntryFromParametersName("AES256_GCM").withRandomId().makePrimary())
            .addEntry(KeysetHandle.generateEntryFromParametersName("AES128_GCM").withRandomId().setStatus(KeyStatus.DISABLED))
            .build()
        val aead = h.quantumResistantAead()
        assertContentEquals("x".toByteArray(), aead.decrypt(aead.encrypt("x".toByteArray(), ByteArray(0)), ByteArray(0)))
    }
    @Test
    fun symmetric256RejectsStreamingKeyWithShortDerivedKey() {
        val params = AesCtrHmacStreamingParameters.builder()
            .setKeySizeBytes(32).setDerivedKeySizeBytes(16)
            .setHkdfHashType(AesCtrHmacStreamingParameters.HashType.SHA256)
            .setHmacHashType(AesCtrHmacStreamingParameters.HashType.SHA256)
            .setHmacTagSizeBytes(32).setCiphertextSegmentSizeBytes(4096).build()
        assertFailsWith<WeakKeysetException> { KeysetHandle.generateNew(params).quantumResistantStreamingAead(KeysetPolicy.SYMMETRIC_256) }
    }
    @Test
    fun validatedStreamingAeadWorksWithEncryptedSerializer() = runBlocking {
        val serializer = AlwaysOpenStreamSerializer.encrypted(KeysetHandle.generateNew(cnsa2StreamingAeadParameters()).quantumResistantStreamingAead())
        val out = ByteArrayOutputStream()
        serializer.writeTo("Plaintext".toByteArray(), out)
        assertContentEquals("Plaintext".toByteArray(), serializer.readFrom(ByteArrayInputStream(out.toByteArray())))
    }
}
