# Android Keystore 1 Resilience Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Prevent transient Keystore 1 operation-handle evictions on Android 11 and older (API ≤ 30) from causing false `AuthenticationException` storms and `EncryptionException` write crashes in `encrypted-datastore-kmp`.

**Architecture:** Fix `JcaDataStoreCipher.decrypt()` so only `AEADBadTagException` and truncated ciphertext map to `AuthenticationException` while other JCA/Keystore failures map to `EncryptionException`, introduce an internal `SerializingRetryingCipher` in `commonJvmMain` that serializes Keystore calls with a shared `Mutex` and retries transient Keystore handle evictions with exponential backoff, and wrap `createAndroidKeystoreCipher` / `openAndroidKeystoreCipher` with a process-wide `Mutex`.

**Tech Stack:** Kotlin Multiplatform (`encrypted-datastore-kmp`), `javax.crypto.Cipher` / Android Keystore (`minSdk 24`, `compileSdk 37`), `kotlinx-coroutines-core`, `kotlin.test` + JUnit 5 (`jvmTest`), AndroidX Test (`androidDeviceTest`), Kotlin Binary Compatibility Validator (`apiCheck`).

**Spec:** Derived from production Android 11 (Samsung SM-T510, Keystore 1) incident logs: ~30 concurrent threads produced ~300 `AuthenticationException("DataStore ciphertext authentication failed")` errors over 3 seconds followed by an `EncryptionException("DataStore encryption failed")` crash caused by `IllegalBlockSizeException` → `android.security.KeyStoreException: Invalid operation handle`; restarting cleared the errors with no file corruption.

## Global Constraints

- Package: `com.dayanruben.datastore.encrypted.kmp`.
- Zero public API changes: `./gradlew :encrypted-datastore-kmp:apiCheck` (including `androidApiCheck`) must pass with no `.api` diffs.
- No new Gradle dependencies.
- Fresh `Cipher.getInstance("AES/GCM/NoPadding")` on every call and every retry attempt (never reuse a `Cipher` across calls or retries).
- Never catch or swallow `CancellationException`; clear decrypted plaintext buffer on cancellation.
- `EncryptionException` and all subclasses remain `okio.IOException` (never AndroidX `CorruptionException`).
- Never retry genuine authentication failures (`AuthenticationException` / `AEADBadTagException`) or key-unavailability errors (`KeyStorageException` / `InvalidKeyException`).
- All commits must be GPG-signed (`git commit -S`).

## Review Focus

- Genuine GCM tag mismatch (`AEADBadTagException`) or truncated ciphertext (`< 28` bytes) during `decrypt()` must fail immediately with `AuthenticationException` and 0 retries (Task 1 & Task 2).
- Non-authentication JCA/Keystore failure during `decrypt()` (e.g., `IllegalBlockSizeException` caused by `KeyStoreException("Invalid operation handle")`, or `ProviderException`) must throw `EncryptionException("DataStore decryption failed", cause)` — never `AuthenticationException` (Task 1 & Task 2).
- Coroutine cancellation while waiting on the Keystore `Mutex` or sleeping in retry backoff must cancel immediately and rethrow `CancellationException` without issuing another cipher call (Task 2).
- Two separate `DataStoreCipher` instances (two distinct Android Keystore aliases) in the same process share Keystore 1's operation-handle table and must serialize through a single process-wide `Mutex` (Task 2 & Task 3).
- Transient handle eviction on either `encrypt()` or `decrypt()` (e.g., evicted by another component in the process such as Firebase/App Check/Tink) must retry up to 3 total attempts with a fresh `Cipher` per attempt and succeed cleanly (Task 2 & Task 3).

---

### Task 1: Fix exception classification in `JcaDataStoreCipher.decrypt()`

**Files:**
- Modify: `encrypted-datastore-kmp/src/commonJvmMain/kotlin/JcaDataStoreCipher.kt:14-58`
- Test: `encrypted-datastore-kmp/src/jvmTest/kotlin/JcaDataStoreCipherTest.kt`

**Interfaces:**
- Consumes: `DataStoreCipher`, `AuthenticationException`, `EncryptionException`, `KeyStorageException`.
- Produces: `internal class JcaDataStoreCipher(private val key: SecretKey, private val cipherFactory: () -> Cipher = { Cipher.getInstance("AES/GCM/NoPadding") }) : DataStoreCipher`.

- [ ] **Step 1: Write the failing tests in `JcaDataStoreCipherTest.kt`**

Add tests using a `CipherSpi`-backed test `Cipher` subclass (via `cipherFactory`) for non-tag JCA failures, plus direct checks for `AEADBadTagException` and truncated ciphertext:

```kotlin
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
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :encrypted-datastore-kmp:jvmTest --tests "com.dayanruben.datastore.encrypted.kmp.JcaDataStoreCipherTest"`
Expected: FAIL because `JcaDataStoreCipher` does not accept `cipherFactory` and `decrypt()` wraps all `Exception`s (except `InvalidKeyException` and `CancellationException`) in `AuthenticationException`.

- [ ] **Step 3: Update `JcaDataStoreCipher` in `encrypted-datastore-kmp/src/commonJvmMain/kotlin/JcaDataStoreCipher.kt`**

Add `private val cipherFactory: () -> Cipher = { Cipher.getInstance("AES/GCM/NoPadding") }` to `JcaDataStoreCipher`, call `cipherFactory()` in both `encrypt()` and `decrypt()`, and update `decrypt()` catch blocks to:
- `catch (e: CancellationException) { throw e }`
- `catch (e: AEADBadTagException) { throw AuthenticationException(e) }`
- `catch (e: InvalidKeyException) { throw KeyStorageException("DataStore key is unavailable", cause = e) }`
- `catch (e: Exception) { throw EncryptionException("DataStore decryption failed", e) }`

- [ ] **Step 4: Run tests and BCV API check to verify they pass**

Run: `./gradlew :encrypted-datastore-kmp:jvmTest :encrypted-datastore-kmp:apiCheck`
Expected: PASS with no API diffs.

- [ ] **Step 5: Commit**

```bash
git add encrypted-datastore-kmp/src/commonJvmMain/kotlin/JcaDataStoreCipher.kt \
  encrypted-datastore-kmp/src/jvmTest/kotlin/JcaDataStoreCipherTest.kt
git commit -S -m "fix(kmp): classify non-tag JCA decrypt failures as EncryptionException"
```

---

### Task 2: Add `SerializingRetryingCipher` in `commonJvmMain`

**Files:**
- Create: `encrypted-datastore-kmp/src/commonJvmMain/kotlin/SerializingRetryingCipher.kt`
- Test: `encrypted-datastore-kmp/src/jvmTest/kotlin/SerializingRetryingCipherTest.kt`

**Interfaces:**
- Consumes: `DataStoreCipher`, `EncryptionException`, `AuthenticationException`, `KeyStorageException`.
- Produces:
  - `internal fun Throwable.isTransientKeystoreOperationFailure(): Boolean`
  - `internal class SerializingRetryingCipher(private val delegate: DataStoreCipher, private val mutex: Mutex, private val maxAttempts: Int = 3, private val baseBackoffMillis: Long = 20L, private val delayFn: suspend (Long) -> Unit = { delay(it) }) : DataStoreCipher`

- [ ] **Step 1: Write the failing tests in `SerializingRetryingCipherTest.kt`**

Write unit tests covering:
- `serializesConcurrentCallsAcrossDistinctCipherInstancesSharingOneMutex`: launch 30 `async(Dispatchers.Default)` calls across 2 `SerializingRetryingCipher` instances sharing one `Mutex`, track concurrent `inFlight` counter inside a fake `DataStoreCipher`, assert `maxInFlight == 1`.
- `retriesTransientHandleEvictionOnEncryptAndDecryptUntilSuccess`: fake delegate fails twice with `EncryptionException("...", IllegalBlockSizeException().apply { initCause(FakeKeyStoreException("Invalid operation handle")) })` and succeeds on attempt 3 for both `encrypt` and `decrypt`; verify `attempts == 3` and recorded `delayFn` delays equal `[20L, 40L]`.
- `doesNotRetryAuthenticationExceptionOrKeyStorageException`: verify `attempts == 1` when delegate throws `AuthenticationException` or `KeyStorageException` (even if wrapped or with a cause).
- `rethrowsLastExceptionWhenMaxAttemptsExhausted`: 3 consecutive transient failures throw the third `EncryptionException` with `attempts == 3` and delays `[20L, 40L]`.
- `propagatesCancellationImmediatelyDuringBackoffOrMutexWait`: cancel coroutine while suspended in `delayFn` (or waiting on `Mutex`), assert `CancellationException` is thrown and no extra attempt executes.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew :encrypted-datastore-kmp:jvmTest --tests "com.dayanruben.datastore.encrypted.kmp.SerializingRetryingCipherTest"`
Expected: FAIL with unresolved reference `SerializingRetryingCipher`.

- [ ] **Step 3: Implement `SerializingRetryingCipher` and `isTransientKeystoreOperationFailure` in `encrypted-datastore-kmp/src/commonJvmMain/kotlin/SerializingRetryingCipher.kt`**

Rules for `Throwable.isTransientKeystoreOperationFailure()`:
- Walk the `cause` chain up to depth 16 using an `IdentityHashMap`-backed visited set to guard against cycles.
- Return `false` immediately if any throwable in the chain is `AuthenticationException`, `AEADBadTagException`, `InvalidKeyException`, or `KeyStorageException`.
- Return `true` if any throwable in the chain is:
  - `IllegalBlockSizeException` or `ProviderException` whose cause chain contains a class named `"android.security.KeyStoreException"` (or whose `KeyStoreException`-like cause/message contains `"Invalid operation handle"`, `"TOO_MANY_OPERATIONS"`, or `"operation handle"`, case-insensitive), OR
  - Any throwable whose class name is `"android.security.KeyStoreException"` (or `"FakeKeyStoreException"` in tests if matched via `"KeyStoreException"` suffix/name, or keep the test helper named `KeyStoreException` / message `"Invalid operation handle"`) with message containing `"Invalid operation handle"`, `"TOO_MANY_OPERATIONS"`, or `"operation handle"` (case-insensitive).

Rules for `SerializingRetryingCipher`:
- Require `maxAttempts >= 1` and `baseBackoffMillis >= 0`.
- For both `encrypt` and `decrypt`, loop `attempt` from `1..maxAttempts`:
  - Execute `return mutex.withLock { block() }` inside `try`.
  - `catch (e: CancellationException) { throw e }`
  - `catch (e: Exception)`: if `attempt == maxAttempts || !e.isTransientKeystoreOperationFailure()` then `throw e`.
  - Call `delayFn(baseBackoffMillis * (1L shl (attempt - 1)))` **outside** `mutex.withLock` so the lock is released during backoff.

- [ ] **Step 4: Run tests and BCV API check to verify they pass**

Run: `./gradlew :encrypted-datastore-kmp:jvmTest :encrypted-datastore-kmp:apiCheck`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add encrypted-datastore-kmp/src/commonJvmMain/kotlin/SerializingRetryingCipher.kt \
  encrypted-datastore-kmp/src/jvmTest/kotlin/SerializingRetryingCipherTest.kt
git commit -S -m "feat(kmp): add SerializingRetryingCipher for Keystore operation limits"
```

---

### Task 3: Wire process-wide `SerializingRetryingCipher` into `AndroidKeystoreCipher.kt`

**Files:**
- Modify: `encrypted-datastore-kmp/src/androidMain/kotlin/AndroidKeystoreCipher.kt:18-20,83,125`
- Test: `encrypted-datastore-kmp/src/androidDeviceTest/kotlin/AndroidKeystoreCipherTest.kt`

**Interfaces:**
- Consumes: `JcaDataStoreCipher`, `SerializingRetryingCipher` (from Task 2).
- Produces: unchanged public `createAndroidKeystoreCipher` and `openAndroidKeystoreCipher` signatures, returning `SerializingRetryingCipher(JcaDataStoreCipher(key), mutex = keystoreOperationMutex)`.

- [ ] **Step 1: Add concurrency test in `AndroidKeystoreCipherTest.kt`**

Add `concurrentEncryptAndDecryptAcrossMultipleAliasesSucceeds()` launching 40 concurrent coroutines (`async(Dispatchers.Default)`) across 2 distinct Android Keystore aliases, each performing `encrypt` + `decrypt` roundtrips and asserting `assertContentEquals(plaintext, decrypted)`.

- [ ] **Step 2: Update `AndroidKeystoreCipher.kt`**

Add `private val keystoreOperationMutex = Mutex()` alongside `keyCreationMutex`, and wrap `JcaDataStoreCipher(generator.generateKey())` (line 83) and `JcaDataStoreCipher(key)` (line 125) with `SerializingRetryingCipher(..., mutex = keystoreOperationMutex)`.

- [ ] **Step 3: Run verification tasks**

Run: `./gradlew :encrypted-datastore-kmp:check :encrypted-datastore-kmp:apiCheck`
Expected: PASS (and run `./gradlew :encrypted-datastore-kmp:connectedAndroidDeviceTest` when an Android device/emulator is attached, especially Android 11 / API 30).

- [ ] **Step 4: Commit**

```bash
git add encrypted-datastore-kmp/src/androidMain/kotlin/AndroidKeystoreCipher.kt \
  encrypted-datastore-kmp/src/androidDeviceTest/kotlin/AndroidKeystoreCipherTest.kt
git commit -S -m "fix(android): serialize and retry Android Keystore cipher operations"
```

---

### Task 4: Document Keystore 1 serialization, retry, and exception semantics in `docs/kmp-security.md`

**Files:**
- Modify: `docs/kmp-security.md:54,80-89`

- [ ] **Step 1: Update `docs/kmp-security.md`**

- Under **Platform keys** (around line 54): document that Android Keystore cipher operations are serialized per process and retry transient Keystore operation-handle evictions (protecting Android 11 / Keystore 1 devices with small Keymaster handle tables).
- Under **Failure and recovery** (around lines 80–89): clarify that `AuthenticationException` indicates GCM tag verification failure or truncated ciphertext, while Keystore/provider failures during decryption raise `EncryptionException` (or `KeyStorageException` for `InvalidKeyException`).
- Add a brief note explaining that envelope encryption (DEK wrapped by Keystore KEK) is intentionally deferred to preserve the nonexportable-key-only threat model and v1 wire format with zero public API changes.

- [ ] **Step 2: Run full module check**

Run: `./gradlew :encrypted-datastore-kmp:check :encrypted-datastore-kmp:apiCheck`
Expected: PASS.

- [ ] **Step 3: Commit**

```bash
git add docs/kmp-security.md
git commit -S -m "docs(kmp): document Android Keystore serialization and exception semantics"
```
