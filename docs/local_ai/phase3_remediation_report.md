# Hadafmand Local AI — Phase 3: Critical Defect Remediation Report (Batch 1)

**Application:** Hadafmand (`com.hadafmand.app`)  
**Phase Scope:** Batch 1 ONLY — Remediation of the **2 P0** and **5 P1** defects confirmed in `docs/local_ai/independent_verification.md`  
**Date:** 2026-12-04  
**Release Readiness Status:** **BATCH 1 REMEDIATION COMPLETE (HOST VERIFIED) — NOT PRODUCTION-READY UNTIL BATCH 2 (P2/P3) & PHYSICAL ARM64 DEVICE VALIDATION COMPLETE**

---

## 1. Mandatory Constraints & Architecture Verification

| Constraint | Verification Status | Observed Evidence |
|---|---|---|
| **Room Schema v1 Preserved** | **CONFIRMED UNCHANGED** | `app/schemas/com.hadafmand.app.data.local.db.HadafmandDatabase/1.json` verified directly: `version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06`, `11` entities. `DatabaseSchemaAndMigrationTest` (7/7) and `DatabaseV1IntegrityTest` (5/5) passed. |
| **5 Primary Navigation Tabs Preserved** | **CONFIRMED UNCHANGED** | `HOME`, `CALENDAR`, `ASSIGNMENTS`, `SMART`, `PROFILE` untouched. `HadafmandNavigationAndUiTest` (4/4) and `LocalAiUiAndNavigationTest` (3/3) passed. |
| **Manual DI (`AppContainer`) Preserved** | **CONFIRMED UNCHANGED** | No Hilt or DI framework added; all wiring remains constructor-injected in `AppContainer.kt` and `MainActivity.kt`. |
| **100% Offline Inference** | **CONFIRMED UNCHANGED** | Zero cloud AI APIs, Firebase, or backend services introduced; `ModelDownloader.kt` remains the sole network-capable Local AI file (restricted to HTTPS allowlisted model downloads). |
| **LiteRT-LM Runtime & Dependencies Unchanged** | **CONFIRMED UNCHANGED** | Kept `com.google.ai.edge.litertlm:litertlm-android:0.20.0`; zero dependency upgrades or removals. |
| **Scope Control (Batch 1 Only)** | **CONFIRMED** | Only the 2 P0 and 5 P1 defects were remediated; Batch 2 (P2/P3) items were intentionally left untouched. |

---

## 2. Verification Command Results

> Note: In this cloud build container, the Gradle wrapper (`./gradlew`) is unsupported; all commands were executed with system `gradle`.

| Verification Gate | Command Executed | Result | Details |
|---|---|---|---|
| **Unit & Robolectric Tests** | `gradle :app:testDebugUnitTest --rerun --console=plain` | **PASS** | **270 tests executed, 270 passed, 0 failed, 0 skipped** across 40 test suites (`257` pre-existing + `13` new Phase 3 regression tests). |
| **Debug APK Assembly** | `gradle :app:assembleDebug --console=plain` | **PASS** | `BUILD SUCCESSFUL` (Kotlin compilation, KSP, D8 dexing, resource packaging, APK signing succeeded). |
| **Android Lint** | `gradle :app:lintDebug --console=plain` | **PASS** | `BUILD SUCCESSFUL` — **0 errors**, 47 pre-existing warnings (`0` warnings in any Phase 3 modified file). |

---

## 3. Defect-by-Defect Remediation Report

---

### P0-1 — Download Lifecycle & Resumable Partial Preservation

#### Original Problem
Model downloads ran inside `LocalAiModelsViewModel.viewModelScope`. Navigating back from `LocalAiModelsScreen` cancelled `viewModelScope`, pausing the download and leaving `<modelId>.litertlm.part` on disk. Re-opening `LocalAiModelsScreen` or restarting the app triggered `ModelManager.initialize()`, which called `storageManager.sweepOrphanStagingFiles(activeDownloadModelIds = emptySet())` and wiped every `.part` file—breaking resumable downloads across navigation and process restarts.

#### Root Cause
1. Download coroutine ownership was tied to a screen-scoped `ViewModel` (`viewModelScope`) instead of an application-scoped owner.
2. `ModelStorageManager.sweepOrphanStagingFiles()` treated all `.part` files not in `activeDownloadModelIds` as orphans, deleting valid paused or interrupted downloads.
3. Process startup had no recovery mechanism to discover valid `.litertlm.part` files on disk and restore `PAUSED` progress state for resume.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelManager.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelStorageManager.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelDownloader.kt`
- `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsViewModel.kt`
- `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsScreen.kt`
- `app/src/main/java/com/hadafmand/app/di/AppContainer.kt`

#### Technical Solution
- **Application-Scoped Download Ownership:** Added `downloadScope: CoroutineScope` (wired to `AppContainer.applicationScope`), `catalogSpecsProvider`, `activeDownloadTasks`, `activeDownloadModelIds()`, and `startDownloadInBackground(spec): Deferred<ModelInstallResult>` to `ModelManager`. Downloads are deduplicated per `modelId` and continue running unaffected when `LocalAiModelsViewModel` is cleared on Back navigation.
- **ViewModel Delegation:** Updated `LocalAiModelsViewModel.startDownload()` to call `modelManager.startDownloadInBackground(spec)` and observe completion without cancelling the underlying app-scoped download when `viewModelScope` cancels.
- **Safe Orphan Sweeping:** Updated `ModelStorageManager.sweepOrphanStagingFiles(activeDownloadModelIds, installedModelIds, knownCatalogSpecs)` to sweep only true orphans (`.tmp`, `.incoming`, empty/oversized/unknown `.part` files, and `.part` files belonging to already-installed models) while strictly preserving active and valid resumable partial `.litertlm.part` files.
- **Process Restart Recovery:** Added `ModelStorageManager.discoverResumablePartials(...)` and `ModelDownloader.restoreResumableProgress(spec, bytesDownloaded)` so `ModelManager.initialize()` discovers valid partial downloads after process termination and restores `ModelDownloadStatus.PAUSED` without clobbering active downloads.
- **Immediate Pause/Cancel Guard:** Added post-`input.read(buffer)` pause and cancel checks in `ModelDownloader.downloadToStaging()` so pausing while blocked on a stream read does not write post-pause chunks.
- **UI Cancel Control for Paused Partials:** Added a Cancel (`لغو`) action alongside Resume (`ادامه دانلود`) in `LocalAiModelsScreen` for paused downloads so users can explicitly delete resumable `.part` files if desired.

#### Tests Added
- `Phase3DownloadAndRuntimeRegressionTest.p0_1_downloadSurvivesScreenScopeCancellation_andSupportsPauseResumeAndCancel`
- `Phase3DownloadAndRuntimeRegressionTest.p0_1_appRestartDuringDownload_preservesPartial_sweepsOnlyOrphans_andResumesCleanly`

#### Test Results
- Both new regression tests **PASSED** (verifying ViewModel/screen scope teardown survival, `initialize()` preservation of active and paused `.part` files, HTTP `206` resume from exact byte offset, explicit cancel deletion, process restart partial discovery, and selective orphan `.incoming` cleanup).
- Existing `ModelDownloadInstallAndSafTest` (4/4) **PASSED**.

#### Remaining Limitations
- Process-death recovery and multi-hundred-MB HTTP `206` resume through live Hugging Face/XetHub redirects have been verified in Robolectric/JVM tests with mocked HTTP streams, not yet on a physical Android device with real OS background process kills (WorkManager/ForegroundService for long OS-backgrounded downloads remains outside Batch 1 scope).

---

### P0-2 — Corrupted Partial Downloads & Retry Recovery

#### Original Problem
When `ModelInstaller.installDownloadedArtifact()` rejected a full-length staged `.part` file (`CHECKSUM_MISMATCH`, `SIZE_MISMATCH`, or `INVALID_FORMAT_HEADER`), it returned `Failure` without deleting `stagedPartFile`. Subsequent retry attempts saw `existingBytes == spec.fileSizeBytes` in `ModelDownloader.downloadToStaging()` and immediately re-returned the same corrupted file, creating an infinite retry deadlock.

#### Root Cause
1. `ModelInstaller.installDownloadedArtifact()` left failed validation artifacts on disk in `staging/`.
2. `ModelDownloader.downloadToStaging()` only checked byte length (`existingBytes == spec.fileSizeBytes`) without validating header integrity, checking for oversized staging files, or capping streamed bytes during transfer.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelStorageManager.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelDownloader.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelInstaller.kt`

#### Technical Solution
- **Verified Discard / Quarantine:** Added `ModelStorageManager.discardCorruptedStagingFile(file, modelId, reason)` which deletes the corrupted staging artifact and verifies `!file.exists()`; if the filesystem blocks deletion, it atomically renames the file to a `.corrupt_<timestamp>.tmp` quarantine file so it can never be reused by future download attempts.
- **Installer Cleanup on Validation Failure:** Updated `ModelInstaller.installDownloadedArtifact()` to call `storageManager.discardCorruptedStagingFile(stagedPartFile, spec.id, validation.code)` immediately upon `ModelValidationResult.Invalid`, while leaving any previously installed valid model artifact untouched.
- **Downloader Pre-Flight & Streaming Guards:** Updated `ModelDownloader.downloadToStaging()` to discard oversized `.part` files (`existingBytes > spec.fileSizeBytes`) and `.part` files (`>= 8` bytes) that fail the `LITERTLM` magic header check before issuing a fresh byte-0 GET request; added a runtime streaming byte ceiling (`downloaded > spec.fileSizeBytes`) that discards corrupt oversized streams; and throws a resumable `IOException` on premature EOF (`downloaded < spec.fileSizeBytes`) so valid partial progress is retained instead of passing an incomplete file to validation.

#### Tests Added
- `Phase3DownloadAndRuntimeRegressionTest.p0_2_corruptedCompletedPartial_isDiscarded_healthyModelPreserved_andRetrySucceeds`

#### Test Results
- **PASSED** (verifies full-size corrupted `.part` with wrong SHA-256 fails validation, is removed/quarantined from staging, leaves an already-installed valid model untouched and readable, and allows a subsequent retry to re-download from byte `0` and install cleanly; also verifies corrupt header `.part` is discarded on retry).

#### Remaining Limitations
- Magic header validation checks the `"LITERTLM"` 8-byte ASCII prefix (`ModelValidator.kt`); actual downloaded Hugging Face `.litertlm` binaries still require on-device verification (flagged in Phase 2 audit).

---

### P1-1 — Model Identity Verification & SAF Filename Spoofing Prevention

#### Original Problem
During SAF import with `targetSpec == null`, `ModelInstaller.importFromStream()` resolved catalog metadata via `targetSpec ?: ModelCatalog.findBySha256(validation.sha256Hex) ?: ModelCatalog.findByFileName(displayFileName)`. Renaming an arbitrary or text-only `.litertlm` file to `gemma-4-E2B-it.litertlm` allowed it to impersonate `ModelCatalog.GEMMA4_E2B_IT`, overwrite the catalog slot, and falsely obtain `supportsVision = true`.

#### Root Cause
Filename-based catalog lookup (`ModelCatalog.findByFileName`) was trusted as an identity match without cryptographic SHA-256 verification.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelCatalog.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelInstaller.kt`

#### Technical Solution
- **Removed Filename Identity Lookup:** Deleted `ModelCatalog.findByFileName(fileName)` completely from the codebase.
- **Strict Cryptographic Catalog Matching:** Tightened `ModelCatalog.findBySha256(sha256Hex)` so it only matches entries with `artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED && !sha256.isNullOrBlank()`.
- **Enforced Unverified Import Isolation:** Updated `ModelInstaller.importFromStream()` so catalog identity is assigned **only** via verified `targetSpec` or exact `ModelCatalog.findBySha256(validation.sha256Hex)`. Explicitly rejects any unpinned `targetSpec` claiming `supportsVision = true` with `UNVERIFIED_VISION_MODEL`, and forces `supportsVision = false`, `isCatalogVerified = false`, and an isolated `custom_<sha256_prefix>` ID for all unverified SAF imports regardless of filename.

#### Tests Added
- `Phase3CryptoAndIdentityRegressionTest.p1_1_spoofedVisionFilenameViaSaf_neverMatchesCatalogOrEnablesVision`
- `Phase3CryptoAndIdentityRegressionTest.p1_1_unpinnedVisionTargetSpec_isRejectedDuringImport`
- `Phase3CryptoAndIdentityRegressionTest.p1_1_verifiedCatalogSha256Import_isRecognizedAsVerified`

#### Test Results
- All 3 regression tests **PASSED** (confirming `gemma-4-E2B-it.litertlm` spoofing cannot impersonate catalog IDs or enable vision, unpinned vision target specs are rejected with `UNVERIFIED_VISION_MODEL`, and exact pinned SHA-256 matches are properly verified).

#### Remaining Limitations
- Users importing custom/unpinned third-party `.litertlm` files via SAF can only use text chat (`supportsVision = false`); enabling vision requires a pinned, SHA-256-verified catalog artifact.

---

### P1-2 — Cryptographic Key Management, Randomized GCM & Fail-Closed Recovery

#### Original Problem
`AndroidKeystoreCryptoProvider` silently fell back to creating and storing a raw 32-byte plaintext AES key file (`hadafmand_local_ai_master_v1.key`) on disk whenever `AndroidKeyStore` threw an exception, and configured `.setRandomizedEncryptionRequired(false)` with manual IV generation. If Keystore failed transiently once and succeeded on a later launch, all encrypted conversations, AI memory, attachments, and model registry files became permanently undecryptable due to split-key mismatch, and unreadable stores risked silent overwrite on subsequent writes.

#### Root Cause
1. Catch-all fallback to a plaintext disk key in `getOrCreateSecretKey()`.
2. Manual GCM IV configuration with `setRandomizedEncryptionRequired(false)`.
3. No key-source versioning in the encrypted file envelope and no fail-closed health state preventing silent overwrites when decryption fails.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/security/LocalAiCryptoProvider.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/storage/ConversationRepository.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/storage/ConversationMemoryStore.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/storage/LocalAiAttachmentVault.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelStorageManager.kt`
- `app/src/main/java/com/hadafmand/app/domain/localai/LocalAIOrchestrator.kt`
- `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsViewModel.kt`
- `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsScreen.kt`
- `app/src/main/java/com/hadafmand/app/di/AppContainer.kt`
- `app/src/main/java/com/hadafmand/app/MainActivity.kt`

#### Technical Solution
- **Eliminated Plaintext Key Fallback:** Completely removed plaintext `.key` generation/writing. Introduced `LocalAiKeystoreBackend` + `AndroidPlatformKeystoreBackend` and typed `LocalAiCryptoException(code: LocalAiCryptoErrorCode)` (`KEYSTORE_UNAVAILABLE`, `AUTHENTICATION_FAILED`, `CORRUPT_ENVELOPE`, `MIGRATION_FAILED`).
- **Strict Randomized AES-256-GCM:** Enabled `.setRandomizedEncryptionRequired(true)` on `KeyGenParameterSpec` and switched encryption to `cipher.init(Cipher.ENCRYPT_MODE, key)` using the provider/Keystore-generated 12-byte IV (`cipher.iv`).
- **Envelope v2 with Header AAD Authentication:** Upgraded writes to Envelope v2 (`"HLAI"` magic + version `2` + `KEY_SOURCE_ANDROID_KEYSTORE = 1` + 12-byte IV + AES-GCM ciphertext/tag), authenticating the full 18-byte header alongside per-file context AAD so header tampering fails GCM authentication.
- **Read-Only Legacy Compatibility & Explicit Migration:** Preserved read-only decryption for pre-Phase-3 v1 files and legacy `.key` fallback files (when a pre-existing legacy `.key` file already exists on disk). Added `migrateLegacyEncryptedFiles(targets)` (and `AppContainer.migrateLegacyLocalAiEncryptionIfPresent()`) which decrypts legacy files, re-encrypts them atomically under Keystore Envelope v2, verifies round-trip decryption, and then zeroes + `fsync`s + deletes the legacy `.key` file (leaving files untouched if any step fails). Also added `LocalAiAtomicFileIo.readEncryptedWithMigration(...)` for transparent in-place upgrade of v1 Keystore files.
- **Fail-Closed Health Reporting (No Silent Overwrite):** Exposed `storeHealthFlow: StateFlow<EncryptedStoreHealth>` in `ConversationRepository`, `ConversationMemoryStore`, and `ModelStorageManager`. When an existing encrypted store fails decryption (Keystore outage or GCM authentication failure), repositories refuse to overwrite the file on disk and surface a clear Persian recovery warning in `LocalAiModelsScreen` (via `LocalAiModelsViewModel.cryptoHealthWarningFa`) and `LocalAIOrchestrator` (ephemeral fallback notice). Explicit user-confirmed reset (`clearAllConversationHistory()` / `clearAllMemory()`) cleanly restores `EncryptedStoreHealth.Healthy`.

#### Tests Added
- `Phase3CryptoAndIdentityRegressionTest.p1_2_encryptionUsesRandomizedIv_neverCreatesPlaintextFallbackKey_andAuthenticatesHeader`
- `Phase3CryptoAndIdentityRegressionTest.p1_2_transientKeystoreFailure_failsClosedWithoutCorruptingData_andRecoversWhenKeystoreReturns`
- `Phase3CryptoAndIdentityRegressionTest.p1_2_legacyFallbackKeyMigration_upgradesToKeystoreV2_andSecurelyRemovesLegacyKey`
- `Phase3CryptoAndIdentityRegressionTest.p1_2_corruptedCiphertext_raisesAuthError_andDoesNotSilentlyOverwriteStore`

#### Test Results
- All 4 regression tests **PASSED** (verifying unique randomized 12-byte IVs, zero plaintext `.key` file creation during Keystore failure, header tamper detection, fail-closed preservation + automatic recovery when Keystore returns, safe legacy-key migration & deletion, and non-destructive fail-closed behavior in `ConversationRepository` and `ConversationMemoryStore`).
- Existing `EncryptedConversationAndSecurityTest` (3/3) **PASSED**.

#### Remaining Limitations
- Host Robolectric tests validate the Keystore protocol via a deterministic in-memory `LocalAiKeystoreBackend` (SunJCE AES-256-GCM); real hardware TEE/StrongBox `AndroidKeyStore` behavior across OS reboots and device lock-screen states still requires physical Android device testing.

---

### P1-3 — Privacy & State Synchronization for History Clear and AI Memory Changes

#### Original Problem
1. `LocalModelRuntime.generateStream()` only recreated the native `Conversation` session when `sessionNeedsRecreation`, `activeConversationId` changed, or `!isSessionAlive`—it ignored changes to `sessionConfig.systemInstruction`. Disabling AI Memory (Setting B) or deleting memory facts left deleted facts baked into the active LiteRT-LM session.
2. `LocalAiModelsViewModel.clearAllConversationHistory()` deleted encrypted disk files directly without clearing `LocalAIOrchestrator`'s active in-memory conversation or resetting the active runtime session.

#### Root Cause
Missing `systemInstruction` change detection in `LocalModelRuntime` and uncoordinated deletion bypassing `LocalAIOrchestrator`.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/runtime/LocalModelRuntime.kt`
- `app/src/main/java/com/hadafmand/app/domain/localai/LocalAIOrchestrator.kt`
- `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsViewModel.kt`
- `app/src/main/java/com/hadafmand/app/MainActivity.kt`

#### Technical Solution
- **System-Instruction Hash Invalidation:** Added `activeSystemInstructionHash` (SHA-256 of `sessionConfig.systemInstruction`) tracking in `LocalModelRuntime`. Any change to `systemInstruction` (toggling AI memory, adding/editing/deleting memory facts, or updating prompt framing) automatically closes and recreates the native session with the updated instruction and history before sending the next turn; hash is cleared on cancel, error, reset, and unload.
- **Orchestrator-Coordinated Privacy Actions:** Added `LocalAIOrchestrator.clearAllConversationHistory()` (cancels active generation, calls `runtime.resetConversationSession()`, clears encrypted disk history, clears RAM conversation state, and opens a fresh empty conversation) and `LocalAIOrchestrator.onMemoryConfigurationChanged()` (immediately resets the live runtime session).
- **ViewModel Wiring:** Wired `LocalAiModelsViewModel` to delegate `clearAllConversationHistory()`, `toggleAiMemory()`, `addMemoryFact()`, `deleteMemoryFact()`, and `clearAllMemory()` through `LocalAIOrchestrator` (`MainActivity.kt` supplies `container.localAiOrchestrator`).

#### Tests Added
- `Phase3DownloadAndRuntimeRegressionTest.p1_3_clearingHistoryAndDeletingAiMemory_removesDeletedDataFromSubsequentRuntimePrompts`

#### Test Results
- **PASSED** (verifies initial turn receives saved AI memory fact in `systemInstruction`, deleting AI memory immediately resets and recreates the runtime session without the deleted fact, and `clearAllConversationHistory()` clears disk, RAM, and runtime session so the subsequent turn starts a clean new conversation with zero prior turns or deleted memory).

#### Remaining Limitations
- Native LiteRT-LM KV-cache memory reclamation upon `Conversation.close()` and recreation must still be observed on real ARM64 hardware.

---

### P1-4 — Accelerator Selection Reload & Honest `AUTO` Policy Alignment

#### Original Problem
1. `LocalModelRuntime.ensureModelLoaded()` only checked `loadedModelId` and `loadedModelFilePath`, ignoring changes to `acceleratorPreference` or `maxNumTokens` while the same model remained loaded.
2. `LiteRtLmRuntimeAdapter.buildBackendCandidates()` for `AcceleratorPreference.AUTO` on text-only models tried CPU before GPU, contradicting `ModelCatalog`'s UI label (`"خودکار (GPU در صورت پشتیبانی، وگرنه CPU)"`).

#### Root Cause
Incomplete engine cache key in `LocalModelRuntime` and mismatch between runtime `AUTO` fallback ordering and UI description.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/runtime/LocalModelRuntime.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/runtime/LiteRtLmRuntimeAdapter.kt`
- `app/src/main/java/com/hadafmand/app/core/localai/model/ModelCatalog.kt`
- `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiChatSection.kt`

#### Technical Solution
- **Complete Engine Configuration Cache Key:** Added `loadedAcceleratorPreference`, `loadedMaxNumTokens`, and `loadedSupportsVision` tracking to `LocalModelRuntime.ensureModelLoaded()`. Changing accelerator preference (`CPU_ONLY`, `GPU_PREFERRED`, `AUTO`) or `maxNumTokens` cleanly closes the active conversation and engine, then reloads with the new configuration.
- **Consistent `AUTO` Policy & Honest UI Copy:** Standardized `AcceleratorPreference.AUTO` as a conservative, stability-first CPU default across both text (`[CPU to null]`) and vision (`[CPU to CPU, CPU to GPU]`) models, while `CPU_ONLY` strictly uses CPU and `GPU_PREFERRED` attempts experimental GPU first with automatic CPU fallback. Updated `AcceleratorPreference` Persian UI labels in `ModelCatalog.kt` (`"خودکار (پیش‌فرض پایدار CPU)"`, `"فقط CPU"`, `"ترجیح GPU (آزمایشی — بازگشت خودکار به CPU)"`) to match runtime behavior verbatim.
- **Verified Active Accelerator Reporting:** Updated `LocalAiChatSection.kt` to display the verified initialized `textAccelerator` (e.g., `CPU` or `GPU`) only when the runtime is actually loaded, never assuming unverified GPU execution.

#### Tests Added
- `Phase3DownloadAndRuntimeRegressionTest.p1_4_acceleratorOrMaxTokensChange_reloadsEngine_andAutoSelectionMatchesUiPolicy`

#### Test Results
- **PASSED** (verifies same-config call reuses loaded engine, switching `CPU_ONLY` -> `GPU_PREFERRED` closes and reloads engine with updated `activeTextAccelerator`, changing `maxNumTokens` closes and reloads engine, and `buildBackendCandidates()` matches `AcceleratorPreference.AUTO` / `CPU_ONLY` / `GPU_PREFERRED` policy and UI copy).
- Existing `LocalModelRuntimeLifecycleTest` (4/4) **PASSED**.

#### Remaining Limitations
- Real `Backend.GPU()` OpenCL/Vulkan shader compilation and fallback behavior on Adreno/Mali/Xclipse GPUs remains unverified until physical ARM64 device testing.

---

### P1-5 — Streaming Message Extraction Safety

#### Original Problem
`LiteRtLmRuntimeAdapter.extractTextChunk()` returned `message.toString()` whenever `textParts` was empty, risking leakage of raw Kotlin/SDK object representations (e.g., `Message(...)`) into user-visible Persian chat output on empty, metadata, or non-text chunks.

#### Root Cause
Unsafe fallback expression `textParts.ifEmpty { message.toString() }` in `LiteRtLmRuntimeAdapter.kt`.

#### Exact Files Modified
- `app/src/main/java/com/hadafmand/app/core/localai/runtime/LiteRtLmRuntimeAdapter.kt`

#### Technical Solution
- Removed `message.toString()` completely from `extractTextChunk(message)`.
- Wrapped `message.contents.contents` access in `runCatching` (logging a safe redacted warning and returning `""` on any unreadable message structure).
- Extracted pure validated text concatenation (`extractValidatedTextParts(parts)`) and chunk filtering (`filterValidatedStreamChunks(chunks)`) that concatenate **only** non-empty validated `Content.Text` entries and discard empty, binary/non-text, and unreadable payloads. `streamResponse()` filters out empty strings via `.takeIf { it.isNotEmpty() }`.

#### Tests Added
- `Phase3DownloadAndRuntimeRegressionTest.p1_5_streamingMessageExtraction_returnsOnlyValidatedTextAndIgnoresEmptyOrNonTextMessages`

#### Test Results
- **PASSED** (verifies valid single and mixed text extraction, ignoring non-text and unreadable parts, returning `""` on empty text/empty lists/non-text structures with zero `Message`/`NonText` representation leaks, and verifying stream chunk filtering order).

#### Remaining Limitations & Observed SDK Bytecode Note
- During host JVM test execution on JDK 21 (class file version 65.0), directly instantiating `com.google.ai.edge.litertlm.Message` threw `UnsupportedClassVersionError` because Google's `litertlm-android:0.20.0` AAR bytecode targets class file version `69.0` (JDK 25). Android APK dexing (`assembleDebug`) succeeds cleanly via D8, and our pure extraction/filtering pipeline is directly unit-tested on JDK 21, while live SDK `Message` emission from native LiteRT-LM `0.20.0` still requires physical ARM64 device validation.

---

## 4. Complete List of Files Modified / Added in Phase 3

### Production Code Modified (17 files)
1. `app/src/main/java/com/hadafmand/app/core/localai/security/LocalAiCryptoProvider.kt`
2. `app/src/main/java/com/hadafmand/app/core/localai/model/ModelCatalog.kt`
3. `app/src/main/java/com/hadafmand/app/core/localai/model/ModelStorageManager.kt`
4. `app/src/main/java/com/hadafmand/app/core/localai/model/ModelDownloader.kt`
5. `app/src/main/java/com/hadafmand/app/core/localai/model/ModelInstaller.kt`
6. `app/src/main/java/com/hadafmand/app/core/localai/model/ModelManager.kt`
7. `app/src/main/java/com/hadafmand/app/core/localai/storage/ConversationRepository.kt`
8. `app/src/main/java/com/hadafmand/app/core/localai/storage/ConversationMemoryStore.kt`
9. `app/src/main/java/com/hadafmand/app/core/localai/storage/LocalAiAttachmentVault.kt`
10. `app/src/main/java/com/hadafmand/app/core/localai/runtime/LocalModelRuntime.kt`
11. `app/src/main/java/com/hadafmand/app/core/localai/runtime/LiteRtLmRuntimeAdapter.kt`
12. `app/src/main/java/com/hadafmand/app/domain/localai/LocalAIOrchestrator.kt`
13. `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsViewModel.kt`
14. `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsScreen.kt`
15. `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiChatSection.kt`
16. `app/src/main/java/com/hadafmand/app/di/AppContainer.kt`
17. `app/src/main/java/com/hadafmand/app/MainActivity.kt`

### Regression Test Files Added (2 files, 13 tests)
1. `app/src/test/java/com/hadafmand/app/localai/Phase3CryptoAndIdentityRegressionTest.kt` (7 tests — P1-1, P1-2)
2. `app/src/test/java/com/hadafmand/app/localai/Phase3DownloadAndRuntimeRegressionTest.kt` (6 tests — P0-1, P0-2, P1-3, P1-4, P1-5)

### Documentation Added (1 file)
1. `docs/local_ai/phase3_remediation_report.md`

---

## 5. Stopping Status & Next Phase Prerequisites

- **Batch 1 (2 P0 + 5 P1):** **COMPLETED & VERIFIED ON HOST (`270/270` tests, `assembleDebug`, `lintDebug` 0 errors).**
- **Batch 2 (P2/P3 defects from `independent_verification.md`):** **NOT STARTED** (per Phase 3 stopping rules).
- **Physical ARM64 Real-Device Validation:** **PENDING** (cannot be executed in this cloud container; required before any production readiness or Gemma 4 E2B vision claim).
