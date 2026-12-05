# Post-quantum cryptography

## Summary

Encrypted DataStore uses symmetric authenticated encryption. The KMP record cipher uses AES-256-GCM. The Tink helpers default to AES-256 and use HKDF-SHA-512 for new streaming keys, following the relevant algorithm choices in the CNSA 2.0 table. ML-KEM-1024 is relevant to application key establishment and ML-DSA-87 to release signing. The library data path performs neither operation. [NSA advisory PP-26-4956](https://media.defense.gov/2026/Dec/01/2004039413/-1/-1/0/CSA_Immediate_Actions_Push_Toward_PQC.PDF)

## Module inventory

| Modules | Encryption | Key storage | CNSA 2.0 alignment |
| --- | --- | --- | --- |
| `encrypted-datastore-kmp` | AES-256-GCM | Android Keystore, Apple Keychain, or a caller-provided 32-byte JVM key | Meets the symmetric algorithm choice |
| `encrypted-datastore`, `encrypted-datastore-preferences` | Validated AES-256-GCM or AES-256-GCM-SIV for AEAD, or AES-256-GCM with HKDF-SHA-512 for streaming | Application-managed Tink keyset | The default `CNSA_2_0` policy applies to the primary key. Enabled older keys may use the compatibility policy during rotation. |
| `security-crypto-datastore`, `security-crypto-datastore-preferences` | AES-256-GCM with HKDF-SHA-256 fixed by AndroidX Security Crypto | AndroidX-managed Tink keyset protected by an Android Keystore master key | AES-256 provides quantum-resistant symmetric encryption. For a CNSA 2.0-aligned storage path, use `encrypted-datastore-kmp`. |
| `encrypted-datastore-bom` | Dependency alignment only | None | No encryption operations |

The Tink policy is enforced when creating a primitive through `quantumResistantAead()` or `quantumResistantStreamingAead()`. APIs that accept an already-constructed primitive continue to use the one provided by the caller.

## Migrating Tink keysets

The Tink `AES256_GCM_HKDF_4KB` template uses HKDF-SHA-256. Add a key from `cnsa2StreamingAeadParameters()` to the existing keyset, make it the primary, and keep the older key enabled. Persist the updated keyset before writing with the new primary. Read and rewrite each affected store, then reopen it to confirm the migration before disabling the old key. Keep the old key available while any retained ciphertext still needs it.

Use `quantumResistantStreamingAead(KeysetPolicy.SYMMETRIC_256)` when the SHA-256 key must remain primary during the transition. The default policy raises `WeakKeysetException` for that primary.

## Apple

The Secure Enclave signing and key-agreement APIs use P-256 keys. The KMP module persists its AES-256 key in the Apple Keychain with device-only, unlocked accessibility and imports it for AES-GCM operations. [Apple Secure Enclave key storage](https://developer.apple.com/documentation/security/protecting-keys-with-the-secure-enclave)

## JVM key delivery

The application supplies the 32-byte data key. For remote key delivery, use TLS 1.3. Where the JDK and KMS support hybrid key agreement, `SecP384r1MLKEM1024` combines P-384 with the CNSA 2.0 ML-KEM parameter set. `X25519MLKEM768` is an option for deployments using a general-purpose hybrid profile. Validate the negotiated group and the rest of the TLS profile independently. [RFC 10024](https://www.rfc-editor.org/rfc/rfc10024.html)

## Cryptographic agility

A KMP record begins with the four-byte magic `EDSK`, version byte `1`, and suite byte `1`. Suite 1 uses AES-256-GCM with a 12-byte nonce and a 16-byte tag. Readers raise `UnsupportedFormatException` for an unknown header. Future suites get new IDs. An existing ID always keeps its original interpretation.

## Verifying releases

For a release that includes ML-DSA-87 assets, obtain the public key from the trusted checkout at `docs/release-signing/ml-dsa-87.pub.pem`. Place a copy named `ml-dsa-87.pub.pem` beside the downloaded `SHA512SUMS` and `SHA512SUMS.mldsa87.sig`, then verify the manifest using OpenSSL 3.5 or later.

```bash
openssl pkeyutl -verify -pubin -inkey ml-dsa-87.pub.pem -rawin \
  -in SHA512SUMS -sigfile SHA512SUMS.mldsa87.sig
```

After signature verification succeeds, use the manifest to check the artifacts from the downloaded Maven repository root. To inspect an individual file, compare the digest printed by `openssl dgst -sha512 <file>` with its manifest entry.

```bash
shasum -a 512 -c SHA512SUMS
```

Maven Central publishes its OpenPGP signatures separately. The [CycloneDX CBOM](../cbom.cdx.json) inventories the cryptography used by the modules and the release process.
