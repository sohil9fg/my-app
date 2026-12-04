# Hadafmand Local AI — Phase 2: Independent Verification & Real-Device Validation Plan

**Application:** Hadafmand (`com.hadafmand.app`)  
**Audit Type:** Zero-Trust Independent Source Code, Runtime, Model & Security Verification (Read-Only on App Code)  
**Audit Date:** 2026-12-04  
**Room Schema v1 Verification:** `version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06`, `11` entities (UNMODIFIED)  
**Release Readiness Verdict:** **NOT PRODUCTION-READY — BLOCKED BY P0/P1 DEFECTS & MISSING PHYSICAL ARM64 VALIDATION**

---

## 1. Verified Implementation (Source-Code Audited)

Every listed module was inspected directly at the source level (not via prior reports or documentation). Below is what is genuinely implemented and verified in the current repository:

| Component | File Path | Verified Code Reality | Discrepancies vs Initial Report |
|---|---|---|---|
| `LiteRtLmRuntimeAdapter` | `core/localai/runtime/LiteRtLmRuntimeAdapter.kt` | Compiles against `com.google.ai.edge.litertlm:litertlm-android:0.20.0`. Separates `backend` and `visionBackend` (`null` on text-only). Hardcodes `automaticToolCalling = false` and `tools = emptyList()`. Closes `Conversation` before `Engine`. | `extractTextChunk()` falls back to `message.toString()` on non-text chunks (Defect P1-5). `AcceleratorPreference.AUTO` tries CPU before GPU on text-only models, contradicting UI label (Defect P1-4). `maxNumImages` hardcoded to `1` (Defect P2-6). |
| `LocalModelRuntime` | `core/localai/runtime/LocalModelRuntime.kt` | Lazy load guarded by `Mutex` + dedicated single-thread executor. Implements Cancel-Then-Recreate (`cancelProcess()` -> close session -> keep `Engine` alive -> recreate on next turn). Ordered `closeConversationSession()` -> `closeEngine()`. | `ensureModelLoaded()` ignores `acceleratorPreference` / `maxNumTokens` changes when same `modelId` is loaded (Defect P1-4). Does not recreate session when `systemInstruction` changes (Defect P1-3). Uses English `chars/4` token estimate, JVM heap instead of native PSS/RSS, and non-monotonic `System.currentTimeMillis()` (Defect P2-6). |
| `DeviceCapabilityProfiler` | `core/localai/profiler/DeviceCapabilityProfiler.kt` | Reads real `ActivityManager.MemoryInfo`, `Build.SUPPORTED_ABIS`, `availableProcessors()`, `Build.SOC_MODEL` (API 31+), `StatFs`, `PowerManager.currentThermalStatus` (API 29+). Separates hardware facts, tier thresholds, and `MeasuredPerformanceSnapshot` (`null` until real run). | `File("/vendor/lib64/libOpenCL.so").exists()` can be blocked by SELinux on Android 10+ (mitigated by Vulkan feature check). |
| `ModelCatalog` | `core/localai/model/ModelCatalog.kt` | Defines 4 models (`Qwen3-0.6B INT4`, `Qwen3-0.6B INT8`, `Qwen2.5-1.5B Q8`, `Gemma 4 E2B IT`). Explicitly disables direct download for `Qwen2.5-1.5B` (`PENDING_EXACT_ARTIFACT_PIN`). Does not advertise vision on text-only models. | `Qwen3-0.6B` uses abbreviated 7-char revision `e668717` instead of full 40-char commit SHA `e6687177e00897731e7716267eebd4eba0dde7c2` (Defect P2-3). |
| `ModelDownloader` | `core/localai/model/ModelDownloader.kt` | Sole file in Local AI with `HttpURLConnection`/`URL` imports (verified via static `grep`). Enforces `https` scheme, host allowlist, manual redirect validation (`instanceFollowRedirects = false`, max 5 hops), and `Range: bytes=<offset>-` HTTP `206` resume. | Broad subdomain suffix check (`endsWith(".$allowedHost")`), no streaming byte ceiling during download, and no `Content-Range` offset check on HTTP `206` (Defect P2-2). Combined with `ModelManager.initialize()` / `LocalAiModelsViewModel`, downloads pause on Back navigation and `.part` files are wiped on re-entry/restart (Defect P0-1). |
| `ModelValidator` | `core/localai/model/ModelValidator.kt` | Enforces file existence, min/max size bounds (`1 MB`–`8 GB`), exact expected size, binary magic header (`LITERTLM` — rejects HTML/JSON/LFS pointers/PDF), and full streaming `SHA-256`. | Validated only against synthetic `"LITERTLM"` byte headers in JVM tests; not yet verified against real downloaded Hugging Face `.litertlm` headers on device. |
| `ModelInstaller` | `core/localai/model/ModelInstaller.kt` | Stages incoming SAF stream with `8 GB` cap, calls `ModelValidator`, preserves previous active model via `.prev_backup` rename and rolls back on failure. | **Critical:** Failed `installDownloadedArtifact()` leaves corrupted full-size `.part` file on disk, causing infinite retry deadlock (Defect P0-2). **Security:** `importFromStream()` falls back to `ModelCatalog.findByFileName(displayFileName)` without verifying SHA-256, enabling SAF filename spoofing of `gemma4-e2b-it` and `supportsVision = true` (Defect P1-1). |
| `AuthorizedToolBridge` | `domain/localai/AuthorizedToolBridge.kt` | Routes direct user app commands to existing `LocalAssistantUseCase` (`PersianIntentParser` -> Preview -> Confirmation -> `OperationAuditStore` -> Validated Undo). Verified directly in `LocalAssistantUseCase.kt` that `handleUserPrompt()` NEVER executes any DB mutation without `confirmAndExecute()`. Never receives attached document text. | When an attachment is present, `hasAttachedFileOrImage = true` skips `AuthorizedToolBridge` (safe: routes to local LLM with `automaticToolCalling = false`, though forbidden-command audit log is skipped). |
| `ConversationRepository` | `core/localai/storage/ConversationRepository.kt` | Stores encrypted JSON (`conv_<id>_v1.enc` and `conversations_index_v1.enc`) in `filesDir/local_ai/conversations/` using AES-256-GCM + AAD + atomic `.tmp`/`fsync`/rename. Physically verifies deletion (`!file.exists()`) and respects `AttachmentRetentionPolicy`. | `LocalAiModelsViewModel.clearAllConversationHistory()` does not reset `LocalAIOrchestrator`'s in-memory `activeConversation` or active `LocalModelRuntime` session (Defect P1-3). |
| `ConversationMemoryStore` | `core/localai/storage/ConversationMemoryStore.kt` | Stores opt-in `AiMemoryFact` list in encrypted `ai_memory_v1.enc` (max 25 facts, 200 chars each), separated from History and Attachments; never auto-records chat turns. | Toggling Setting B or deleting memory facts does not invalidate the live native `Conversation` session in `LocalModelRuntime` (Defect P1-3). |
| `LocalAiAttachmentVault` | `core/localai/storage/LocalAiAttachmentVault.kt` | Stores encrypted blobs in `filesDir/local_ai/attachments/att_<id>.enc` with canonical path traversal validation (`startsWith(base)`), per-file AAD, and verified physical deletion. | Under `DELETE_AFTER_SEND`, vault blob is skipped as expected, but `AiAttachmentRef.extractedPreview` (220 chars) is still written inside the encrypted conversation JSON (Defect P3-1). |
| `LocalFileProcessor` | `core/localai/files/LocalFileProcessor.kt` | 100% offline. Supports `TXT`, `CSV`, `DOCX` (OLE2 encrypted rejection, ZIP magic check, entry cap 250, `..`/`/`/`\` block, 8 MB XML / 16 MB total uncompressed Zip-Bomb cap), and `PDF` (`pdfbox-android:2.0.27.0`, 40-page cap, 24k-char cap, rejects encrypted & scanned/image-only PDFs `< 15` non-whitespace chars). | Does not explicitly set `XmlPullParser.FEATURE_PROCESS_DOCDECL = false` (Defect P3-1). UTF-16 `.txt` files with NUL bytes are rejected as binary. |
| `VisionProcessor` | `core/localai/vision/VisionProcessor.kt` | Zero storage permissions (Photo Picker / SAF URI only). Hard-blocks when `activeModelSupportsVision == false`. Validates MIME + binary magic bytes (JPEG/PNG/WebP). Caps input at `15 MB`, downsamples via `inJustDecodeBounds` + `inSampleSize` to `1024px` (`768px` under high memory pressure), recycles intermediate bitmaps. | Ignores EXIF orientation tags (portrait camera photos sent sideways to Gemma 4 E2B — Defect P2-6). Reads up to 15 MB into a `ByteArray` before checking bounds. |
| **Manifest & Preferences** | `AndroidManifest.xml`, `LocalAiPreferencesRepository.kt`, `ModelLifecycleManager.kt` | `allowBackup="false"` preserved. Only `POST_NOTIFICATIONS` and `INTERNET` permissions declared; optional `libOpenCL.so` & `libvndksupport.so` (`required="false"`). DataStore stores only lightweight settings. | **Doc discrepancy:** `docs/local_ai/changelog.md` falsely claimed `ACCESS_NETWORK_STATE` was declared in `AndroidManifest.xml` (it is NOT present). `LocalAiPreferences.wifiOnlyDownloads` (`true`) is never enforced or exposed in UI (Defect P2-5). `ModelLifecycleManager.onAppBackgrounded()` has zero callers in the app (Defect P2-4). |

### Build, Test & Schema Baseline Verified Independently
- **Unit & Robolectric Suites:** `38` suites (`32` pre-existing + `6` Local AI), `257` tests, `0` failures, `0` errors, `0` skipped (`BUILD SUCCESSFUL`).
- **APK Assembly & Lint:** `assembleDebug` + `lintDebug` succeeded with `0` Lint errors (`47` warnings).
- **Room Schema v1:** Verified directly via `app/schemas/com.hadafmand.app.data.local.db.HadafmandDatabase/1.json` — `version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06`, `11` entities.
- **Navigation:** Verified 5 primary tabs preserved; Local AI chat embedded in `SmartScreen` (`SmartHubSection.LOCAL_AI`) and standalone `LocalAiModelsScreen` at route `local_ai_models`.

---

## 2. Unverified Implementation (Cannot Be Verified Without Physical ARM64 Android Device)

The cloud execution environment has **no physical ARM64 Android hardware and no ADB/emulator**. Therefore, ALL of the following remain **UNVERIFIED** and MUST be treated as unvalidated until real-device execution passes:

1. **Native LiteRT-LM `0.20.0` Execution on ARM64:**
   - Real `Engine(engineConfig).initialize()` loading of `.litertlm` files (`Qwen3-0.6B INT4`, `Qwen3-0.6B INT8`, `Gemma 4 E2B IT`) via JNI (`liblitertlm*.so`).
   - Compatibility of excluding transitive `androidx.lifecycle` (`2.10.0`) from `litertlm-android:0.20.0` at actual Android runtime (must verify `litert-api:2.4.0` does not invoke any `lifecycle:2.10.0`-only method at runtime).
   - Real token streaming via `Conversation.sendMessageAsync(Contents)` and exact `Message.contents` structure emitted by `0.20.0` (including whether non-text/metadata chunks trigger the `message.toString()` bug).
   - Real native `Conversation.cancelProcess()` behavior mid-prefill and mid-decode, followed by session close and recreation from `initialMessages`.
   - Real `Backend.GPU()` OpenCL/Vulkan delegate initialization, GPU shader compilation cache (`cacheDir/litertlm_cache`), and graceful fallback to `Backend.CPU()` on Adreno/Mali/Xclipse GPUs.
   - Real native memory (RSS / Native Heap / GPU memory) footprint and reclamation after `unloadModel()` and `onTrimMemory()`.
2. **Real Model Binary Header & Live HTTPS Download Verification:**
   - Live download from `huggingface.co` through LFS/XetHub redirects (`302` -> `cas-bridge.xethub.hf.co` / `cdn-lfs*.hf.co`) with real TLS certificate chain and HTTP `206` Range resume.
   - Empirical confirmation that actual downloaded `.litertlm` files start with exact ASCII `"LITERTLM"` magic bytes (as required by `ModelValidator.kt:104`). If any real `.litertlm` binary uses a different magic prefix or offset, `ModelValidator` would reject valid official models!
3. **Gemma 4 E2B Multimodal Vision Inference (UNVERIFIED):**
   - **Image understanding is NOT verified.** Even though `litert-community/gemma-4-E2B-it-litert-lm` documents vision support, zero actual image inference calls have executed on `Content.ImageBytes(jpegBytes)` with `visionBackend` in LiteRT-LM `0.20.0`.
   - Whether `Content.ImageBytes(jpegBytes)` accepts JPEG directly vs PNG/decoded RGB, and how `maxNumImages = 1` behaves on turn 2+ of a conversation, must be verified on real hardware.
4. **Real AndroidKeyStore Hardware-Backed Encryption:**
   - All JVM/Robolectric tests used a mock `LocalAiCryptoProvider` or software fallback. Real TEE/StrongBox `AndroidKeyStore` AES-256-GCM key generation, encryption, decryption across app restarts, and lock-screen behavior have NOT been verified on a real phone.
5. **Persian Language Quality, Performance, Thermals & 20-Minute Endurance:**
   - Actual Persian response coherence of `Qwen3-0.6B` (INT4/INT8) and `Gemma 4 E2B IT`, first load time, TTFT, tokens/sec, peak PSS/RSS, CPU %, battery drain, thermal throttling, and 20-minute sustained session stability are **100% unmeasured**.

---

## 3. Confirmed Defects (Ranked by Severity)

### P0 — Release Blockers (Must Fix Before Real-Device Validation)

- **DEFECT P0-1 — Paused Downloads Are Wiped on Screen Re-Entry / App Restart (`ModelManager.kt:74`, `ModelStorageManager.kt:190-200`, `LocalAiModelsViewModel.kt:73,93`)**
  - **Root Cause:** `LocalAiModelsViewModel.startDownload()` runs inside `viewModelScope`. Navigating back from `LocalAiModelsScreen` cancels `viewModelScope`, which pauses the download cleanly and leaves `<modelId>.litertlm.part`. However, re-opening `LocalAiModelsScreen` (or restarting the app) invokes `LocalAiModelsViewModel.init` -> `modelManager.initialize()` -> `storageManager.sweepOrphanStagingFiles(activeDownloadModelIds = emptySet())`, which **deletes every `.part` file** because `activeDownloadModelIds` is empty!
  - **Impact:** Resumable downloads for large models (e.g., 2.59 GB Gemma 4 E2B) are effectively broken across navigation or app restarts.

- **DEFECT P0-2 — Infinite Retry Deadlock on Corrupted Full-Size `.part` File (`ModelInstaller.kt:41-49`, `ModelDownloader.kt:183-194`)**
  - **Root Cause:** When `ModelInstaller.installDownloadedArtifact()` rejects a staged file (`CHECKSUM_MISMATCH` or `INVALID_FORMAT_HEADER`), it returns `Failure` **without deleting `stagedPartFile`**. On the next download attempt, `ModelDownloader.downloadToStaging()` checks `if (existingBytes == spec.fileSizeBytes && existingBytes > 0L)` and immediately returns the same corrupted `partFile` without re-downloading.
  - **Impact:** User cannot recover from a corrupted full-length download by tapping retry; only explicit cancel clears the corrupt file.

### P1 — High-Severity Security, Privacy & Runtime Defects

- **DEFECT P1-1 (Security) — SAF Filename Spoofing Grants Unverified `supportsVision = true` & Catalog Impersonation (`ModelInstaller.kt:109-111`)**
  - **Root Cause:** During SAF import with `targetSpec == null`, `importFromStream()` resolves catalog metadata as:
    `targetSpec ?: ModelCatalog.findBySha256(validation.sha256Hex) ?: ModelCatalog.findByFileName(displayFileName)`.
    If an unverified/text-only `.litertlm` file is renamed to `gemma-4-E2B-it.litertlm`, `findBySha256` misses, and `findByFileName` matches `ModelCatalog.GEMMA4_E2B_IT` **without checking its SHA-256**, overwriting the catalog slot and falsely setting `supportsVision = true`.
  - **Impact:** Breaks the strict vision-capability and catalog-integrity security boundary.

- **DEFECT P1-2 (Security & Data Loss) — Silent Unencrypted Disk Key Fallback & Split-Key Lockout (`LocalAiCryptoProvider.kt:101-162`)**
  - **Root Cause:** Any transient `AndroidKeyStore` exception silently falls back to storing a raw 32-byte plaintext AES key in `noBackupFilesDir/local_ai_keys/hadafmand_local_ai_master_v1.key`. If Keystore fails once (fallback key encrypts files) and succeeds on a later launch (Keystore key loaded first), all previously encrypted conversations, memory, attachments, and installed-model registry become permanently undecryptable (`AEADBadTagException`). Also sets `.setRandomizedEncryptionRequired(false)` instead of using Keystore-generated GCM IVs.

- **DEFECT P1-3 (Privacy & State Consistency) — Clearing History or Changing AI Memory Does Not Invalidate Live Runtime Session / In-Memory Chat (`LocalModelRuntime.kt:200-202`, `LocalAiModelsViewModel.kt:184-225`)**
  - **Root Cause:** (a) `LocalModelRuntime.generateStream()` recreates the native `Conversation` only on `sessionNeedsRecreation`, `activeConversationId` change, or `!isSessionAlive` — it never checks if `sessionConfig.systemInstruction` changed. Disabling AI Memory (Setting B) or deleting memory facts leaves the deleted facts active inside the running LiteRT-LM session. (b) `LocalAiModelsViewModel.clearAllConversationHistory()` deletes disk files directly without clearing `LocalAIOrchestrator._sessionState.activeConversation` or calling `runtime.resetConversationSession()`.

- **DEFECT P1-4 (Runtime) — Accelerator Switch Ignored While Loaded & `AUTO` Mode Contradicts UI (`LocalModelRuntime.kt:100-103`, `LiteRtLmRuntimeAdapter.kt:243-246`)**
  - **Root Cause:** `ensureModelLoaded()` checks only `loadedModelId` and `loadedModelFilePath`, ignoring changes to `acceleratorPreference` (CPU vs GPU) or `maxNumTokens`. Additionally, `buildBackendCandidates()` for `AcceleratorPreference.AUTO` on text-only models tries `CPU` before `GPU`, directly contradicting `ModelCatalog.kt:23` (`"خودکار (GPU در صورت پشتیبانی، وگرنه CPU)"`).

- **DEFECT P1-5 (Runtime) — Potential Internal Object String Leak During Streaming (`LiteRtLmRuntimeAdapter.kt:218-223`)**
  - **Root Cause:** `extractTextChunk()` returns `message.toString()` when `textParts` is empty. Any non-text chunk (empty turn separator, metadata, or control frame) from LiteRT-LM `0.20.0` would append raw Kotlin `Message(...)` text into the Persian chat stream.

### P2 — Medium-Severity Defects

- **DEFECT P2-1 (Security) — Case-Sensitive Prompt-Boundary Tag Sanitization (`PromptContextBuilder.kt:104-108`)**
  - `sanitizeDocumentDelimiters()` uses exact case-sensitive `.replace("</untrusted_document_data>", ...)`. Uppercase `</UNTRUSTED_DOCUMENT_DATA>` or whitespace variants (`</untrusted_document_data >`) pass through unmodified. (Cannot trigger DB writes because `automaticToolCalling = false` and `AuthorizedToolBridge` never sees file text, but weakens prompt framing.)
- **DEFECT P2-2 (Security / Robustness) — Downloader Subdomain Broadness, Missing Streaming Size Cap & Unchecked `Content-Range` (`ModelDownloader.kt:126,210,264`)**
  - `host.endsWith(".$allowedHost")` allows arbitrary subdomains of `huggingface.co`; download loop does not abort if streamed bytes exceed `spec.fileSizeBytes` (or `8 GB` cap); HTTP `206` appends without checking `Content-Range` starts at `existingBytes`.
- **DEFECT P2-3 (Model Integrity) — Abbreviated 7-Char Commit Pin for Qwen3-0.6B (`ModelCatalog.kt:78,80,112,114`)**
  - Uses short hash `e668717` instead of full 40-char commit SHA `e6687177e00897731e7716267eebd4eba0dde7c2`.
- **DEFECT P2-4 (Lifecycle & Concurrency) — Unused `onAppBackgrounded()` & Unsafe Cancellation Persistence (`ModelLifecycleManager.kt:51`, `LocalAIOrchestrator.kt:379-392`)**
  - `ModelLifecycleManager.onAppBackgrounded()` is never wired to Activity/Process lifecycle. `LocalAIOrchestrator.sendMessage()` calls suspending `appendAssistantMessageTo()` inside `catch (ce: CancellationException)` without `withContext(NonCancellable)` and does not distinguish user stop from outer coroutine cancellation.
- **DEFECT P2-5 (Doc/Feature Discrepancy) — Unenforced `wifiOnlyDownloads` & False Manifest Claim (`AndroidManifest.xml`, `LocalAiPreferencesRepository.kt:48`, `docs/local_ai/changelog.md`)**
  - `changelog.md` claims `ACCESS_NETWORK_STATE` was added to `AndroidManifest.xml`, which is false. `wifiOnlyDownloads = true` exists in DataStore but is never checked before downloading 343 MB–2.59 GB models over metered cellular data.
- **DEFECT P2-6 (Real-Device Vision & Telemetry Accuracy) — Missing EXIF Rotation, `maxNumImages = 1` Multi-Turn Cap, Inaccurate Metrics (`VisionProcessor.kt`, `LiteRtLmRuntimeAdapter.kt:74`, `LocalModelRuntime.kt:236-239`)**
  - `VisionProcessor` does not rotate bitmaps per EXIF orientation (portrait homework photos sent sideways). `maxNumImages = 1` will fail if a user sends a 2nd image in the same Gemma 4 E2B session. Token speed divides characters by `4.0` (wrong for Persian) and `peakHeapDeltaBytes` measures JVM heap instead of native PSS/RSS.

### P3 — Low-Severity Defense-in-Depth & UX Gaps

- **DEFECT P3-1:**
  - `LocalFileProcessor.kt:324`: Explicitly disable `XmlPullParser.FEATURE_PROCESS_DOCDECL` on `XmlPullParserFactory` for strict DTD/XXE defense-in-depth.
  - `LocalAIOrchestrator.kt:284`: Under `AttachmentRetentionPolicy.DELETE_AFTER_SEND`, clear `extractedPreview` as well (currently 220 chars of document text remain in conversation JSON).
  - `LocalAIOrchestrator.kt:412-428`: `retryLastUserMessage()` drops any attached file/image from the retried turn.
  - `LocalAiChatSection.kt:548`: Tapping the image icon with a text-only model navigates directly to Model Manager without first displaying a clear explanation banner.

---

## 4. Security Verification Summary

| Security Domain | Verdict | Audit Evidence & Identified Weaknesses |
|---|---|---|
| **Network Isolation** | **PASS (Verified Static)** | Static `grep` across `core/localai`, `domain/localai`, `ui/localai` confirms **only** `ModelDownloader.kt` uses `HttpURLConnection`/`URL`. Zero Firebase, zero Retrofit/OkHttp, zero cloud AI endpoints, zero API keys. |
| **HTTPS Allowlisting** | **PASS WITH MINOR HARDENING NEEDED** | Rejects `http://` and non-allowlisted hosts (`huggingface.co`, `cdn-lfs*.hf.co`, `cas-bridge.xethub.hf.co`, `transfer.xethub.hf.co`). Tighten `endsWith(".$allowedHost")` to exact host match or explicit `*.hf.co` CDN pattern (P2-2). |
| **Redirect Validation** | **PASS** | `instanceFollowRedirects = false`; manually resolves relative/absolute `Location` and re-runs `validateUrlAllowed()` on every hop (max 5 hops). Verified by unit test blocking redirect to `evil.example.com`. |
| **Keystore Encryption** | **NEEDS FIX (P1-2)** | AES-256-GCM with 12-byte IV, per-file AAD, and atomic `.tmp`/`fsync`/rename is structurally sound, **but** silent unencrypted disk-key fallback and `setRandomizedEncryptionRequired(false)` introduce security and key-mismatch risks (P1-2). Untested on real AndroidKeyStore TEE/StrongBox. |
| **File Validation** | **NEEDS FIX (P1-1, P3-1)** | `LocalFileProcessor` strongly defends against Zip-Slip, Zip-Bombs, encrypted DOCX/PDF, scanned PDFs, and oversized files (`10 MB`); add `FEATURE_PROCESS_DOCDECL = false`. `ModelInstaller` SAF import has a critical filename-spoofing bypass via `findByFileName()` (P1-1). |
| **Prompt Injection Isolation** | **PASS WITH MEDIUM HARDENING (P2-1)** | Untrusted document text is never passed to `AuthorizedToolBridge`, and LiteRT-LM has `automaticToolCalling = false` + `tools = emptyList()`. However, XML boundary sanitizer in `PromptContextBuilder` must be case-insensitive regex (P2-1). |
| **Tool Authorization & Confirmation** | **PASS** | Verified directly in `AuthorizedToolBridge.kt` and `LocalAssistantUseCase.kt`: zero direct DAO writes; every mutating intent (`AddAssignment`, `AddExam`, `AddSchoolClosure`, `AddPersonalFreeDay`, `LightenTodayPlan`, `LogQuickStudySession`) strictly returns `ConfirmationRequired` before execution; forbidden commands are blocked and audited. |
| **Audit Logging & Log Redaction** | **PASS** | `OperationAuditStore` logs rejected guardrails and committed mutations with conflict-checked Undo. `LocalAiSafeLogger` redacts sensitive keys (`prompt`, `message`, `content`, `text`, `reply`, `token`, `secret`, `password`, `filename`) and caps value length to 96 chars. |
| **Privacy Deletion & Session Isolation** | **NEEDS FIX (P1-3)** | Physical file deletion checks `!file.exists()`. However, clearing history or disabling AI Memory does not flush live `LocalAIOrchestrator` RAM state or active `LocalModelRuntime` `Conversation` `systemInstruction` (P1-3). |

---

## 5. Model Compatibility Findings (Independently Verified)

| Model ID | Repository & Artifact | Revision Pin Status | Byte Size & SHA-256 Verification | License (Verified) | Runtime & Modality Status |
|---|---|---|---|---|---|
| `qwen3-0.6b-int4` | `litert-community/Qwen3-0.6B` / `Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm` | **NEEDS FULL 40-CHAR PIN** (`e668717` -> `e6687177e00897731e7716267eebd4eba0dde7c2`) | Listed: `343,490,560` B, SHA-256 `bf1aba9c...ce83e0` — **must verify exact LFS pointer & header on live download** | **Apache 2.0** (Verified) | `.litertlm`, requires LiteRT-LM `>= 0.19.0` for GPU (`0.20.0` bundled). **Text-only** (Vision blocked). **Unverified on physical ARM64.** |
| `qwen3-0.6b-int8` | `litert-community/Qwen3-0.6B` / `Qwen3-0.6B.litertlm` | **NEEDS FULL 40-CHAR PIN** (`e668717` -> `e6687177e00897731e7716267eebd4eba0dde7c2`) | Listed: `614,236,160` B, SHA-256 `c5f39b41...f2108` — **must verify exact LFS pointer & header on live download** | **Apache 2.0** (Verified) | `.litertlm`, requires LiteRT-LM `>= 0.18.0` (`0.20.0` bundled). **Text-only** (Vision blocked). **Unverified on physical ARM64.** |
| `qwen2.5-1.5b-q8` | `litert-community/Qwen2.5-1.5B-Instruct` / `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` | `null` (`PENDING_EXACT_ARTIFACT_PIN`, direct download safely disabled) | Catalog size `1,650 MB` is estimate. Independent HF check found LFS OID `2ac49902133f729199bbd23ad6714df32b20585c786f2546d2293cc371f35278` & size `1,598,603,264` B (still needs 40-char commit pin before enabling download). | **Apache 2.0** (Verified) | `.litertlm`, `ekv4096`, multi-prefill-seq, `>= 0.18.0`. **Text-only**. **Unverified on physical ARM64.** |
| `gemma4-e2b-it` | `litert-community/gemma-4-E2B-it-litert-lm` / `gemma-4-E2B-it.litertlm` | **Full 40-char pin present:** `b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1` | Independently corroborated on Hugging Face: **`2,588,147,712` B**, SHA-256 **`181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`** | **Apache 2.0** (`apache-2.0` confirmed on HF repo) | `.litertlm`, native Text + Vision + Audio towers bundled in container (`visionBackend` + `maxNumImages` required in `EngineConfig`). **VISION INFERENCE UNVERIFIED ON REAL DEVICE — DO NOT CLAIM IMAGE UNDERSTANDING UNTIL TEST C PASSES.** |

### Independent Gemma 4 E2B Vision Assessment
- **Repository Confirmation (`[VERIFIED FACT]`):** `litert-community/gemma-4-E2B-it-litert-lm` (`gemma-4-E2B-it.litertlm`) contains on-demand vision encoder subgraphs and works with LiteRT-LM `0.20.0` `EngineConfig(visionBackend = Backend.GPU()/CPU(), maxNumImages = ...)`.
- **Code Gaps Affecting Vision:**
  1. `LiteRtLmRuntimeAdapter.kt:74` sets `maxNumImages = 1`; sending a second image in the same conversation without rotating the session can fail natively.
  2. `VisionProcessor.kt` strips/ignores EXIF rotation metadata, causing vertical phone photos to arrive rotated 90°/270°.
  3. **Actual end-to-end image understanding has NOT been tested on hardware** and MUST NOT be advertised as proven until Real-Device Acceptance Test C succeeds.

---

## 6. Required Fixes (Prioritized Action Plan Before Release)

> **Note:** Per Phase 2 mission rules, zero production code changes were made during this audit. The fixes below are required before declaring the build ready for physical-device QA sign-off and release:

### Batch 1 — Required Before Physical-Device QA (P0 & P1)
1. **Fix Download Resume & Scope (P0-1):** Move model downloads from `LocalAiModelsViewModel.viewModelScope` to an app-scoped/foreground-service or `AppContainer.applicationScope` download controller (or WorkManager), and stop `sweepOrphanStagingFiles()` from deleting `.litertlm.part` files on startup/init (sweep only `.tmp`/`.incoming` or stale `.part` older than e.g. 7 days with user notice).
2. **Fix Corrupted `.part` Deadlock (P0-2):** In `ModelInstaller.installDownloadedArtifact()`, delete `stagedPartFile` immediately upon `CHECKSUM_MISMATCH`, `SIZE_MISMATCH`, or `INVALID_FORMAT_HEADER` so retry starts cleanly from byte 0.
3. **Eliminate SAF Filename Spoofing (P1-1):** In `ModelInstaller.importFromStream()`, remove `?: ModelCatalog.findByFileName(displayFileName)`. Match a catalog `ModelSpec` **only** by explicit `targetSpec` (with verified SHA-256) or exact `ModelCatalog.findBySha256(validation.sha256Hex)`. Never grant `supportsVision = true` unless SHA-256 matches a verified vision model.
4. **Harden Keystore Provider (P1-2):** Use `setRandomizedEncryptionRequired(true)` with Keystore-generated GCM IVs (`cipher.iv`). Record the key source in the encrypted envelope header (or fail closed / prompt recovery on transient Keystore errors instead of silently switching keys and corrupting existing user data).
5. **Propagate History Clear & AI Memory Changes to Runtime (P1-3):** Track a `systemInstructionHash` in `LocalModelRuntime` so any change to Setting B triggers session recreation on the next turn; wire `LocalAiModelsViewModel.clearAllConversationHistory()` through `LocalAIOrchestrator` to clear active in-memory conversation and reset the runtime session.
6. **Fix Accelerator Switching & `AUTO` Ordering (P1-4):** Include `acceleratorPreference` and `maxNumTokens` in `LocalModelRuntime.ensureModelLoaded()`'s cache key (reload engine when changed). Align `AcceleratorPreference.AUTO` candidate order with UI copy (or update UI copy explicitly to CPU-first if stability is preferred over GPU-first).
7. **Fix `extractTextChunk` Fallback (P1-5):** Return `""` instead of `message.toString()` when `textParts` is empty in `LiteRtLmRuntimeAdapter.kt:222`.

### Batch 2 — Required Before Release Candidate (P2 & P3)
8. **Regex Prompt-Delimiter Sanitization (P2-1):** Replace literal `.replace(...)` with case-insensitive regex `Regex("</?\\s*untrusted_document_data[^>]*>", RegexOption.IGNORE_CASE)`.
9. **Harden `ModelDownloader` (P2-2):** Use exact host allowlist matching (no arbitrary subdomain wildcard), enforce streaming max byte cap (`spec.fileSizeBytes`), and validate `Content-Range` start byte on HTTP `206`.
10. **Lock Full 40-Char Commit SHA for `Qwen3-0.6B` (P2-3):** Update `e668717` -> `e6687177e00897731e7716267eebd4eba0dde7c2` (and verify real downloaded file magic header against `ModelValidator`).
11. **Wire Background Unload & Safe Cancellation (P2-4):** Hook `ProcessLifecycleOwner` / `Activity` backgrounding into `ModelLifecycleManager.onAppBackgrounded()` (with short grace period, e.g., 60s, so quick app switching doesn't reload the model unnecessarily), and use `withContext(NonCancellable)` inside `LocalAIOrchestrator`'s user-stop persistence path while rethrowing external coroutine cancellation.
12. **Enforce or Remove `wifiOnlyDownloads` & Fix `changelog.md` (P2-5):** Either declare `ACCESS_NETWORK_STATE`, check unmetered Wi-Fi in `ModelDownloader`, and expose the toggle in `LocalAiModelsScreen`, or remove the unused preference and fix `changelog.md`.
13. **Vision EXIF, `maxNumImages` & Real Native Metrics (P2-6):** Apply EXIF rotation before JPEG compression in `VisionProcessor`; allow configurable `maxNumImages` (e.g., `4`) or recreate session when image budget is reached; measure native memory (`Debug.getNativeHeapAllocatedSize()` / `ActivityManager.getProcessMemoryInfo`) and monotonic `SystemClock.elapsedRealtime()`.
14. **Defense-in-Depth & UX Polish (P3-1):** Set `FEATURE_PROCESS_DOCDECL = false` in `LocalFileProcessor`; clear `extractedPreview` under `DELETE_AFTER_SEND`; show inline vision-unsupported message before opening Model Manager.

---

## 7. Real-Device Validation Procedure (Repeatable Protocol)

> **Warning:** Run Batch 1 fixes (P0/P1) first, OR explicitly expect Tests 2/G/I to expose P0-1, P1-3, and P1-4 on the current unpatched APK. **Never invent or estimate any table value below — record ONLY observed physical-device measurements.**

### 7.1 Prerequisites & Test Hardware Matrix
- **Target Device A (Standard Tier):** ARM64 Android phone (Android 11–15, 6 GB RAM, ≥ 6 GB free storage) — test `Qwen3-0.6B INT8` & `INT4`.
- **Target Device B (Advanced Tier — Required for Vision):** ARM64 Android phone (Android 12–15, ≥ 8 GB RAM, ≥ 8 GB free storage, Adreno/Mali GPU) — test `Qwen3-0.6B INT8` + `Gemma 4 E2B IT` (CPU & GPU).
- **Optional Negative Test Device:** Low free storage (< 1 GB) or 32-bit device to confirm graceful `Unsupported` blocking.
- **Host Tools:** `adb` connected over USB (keep cable unplugged during battery-drain step using `adb tcpip 5555` or `dumpsys batterystats` reset/read).
- **Test Artifacts Prepared on Device Storage (for SAF / Picker tests):**
  1. `persian_notes.txt` (UTF-8 Persian study notes, ~5 KB)
  2. `lesson_summary.docx` (valid Word document with Persian paragraphs + tables, ~50 KB)
  3. `malformed_test.docx` (corrupted ZIP / non-DOCX renamed `.docx`)
  4. `text_layer_book.pdf` (multi-page Persian/English PDF with selectable text, 5–10 pages)
  5. `scanned_only.pdf` (image-only PDF with zero text layer)
  6. `homework_photo_portrait.jpg` (camera portrait photo of a clear printed math problem or diagram with EXIF rotation)

### 7.2 Build, Install & Instrumentation Commands

```bash
# 1. Build and install Debug APK on connected physical phone
gradle :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 2. Verify ABI, RAM, and Android version on device
adb shell getprop ro.product.cpu.abilist
adb shell getprop ro.build.version.release
adb shell cat /proc/meminfo | head -n 3

# 3. Start filtered Logcat capture (verify ZERO user prompt/reply leaks!)
adb logcat -c
adb logcat -v time HadafmandLocalAI:V AndroidRuntime:E *:S | tee local_ai_device_log.txt
```

### 7.3 Repeatable Telemetry Measurement Commands (Run During Each Benchmark)

```bash
# Peak / Live Memory (Total PSS, Native Heap, Graphics/EGL/GL for GPU backend)
adb shell dumpsys meminfo com.hadafmand.app | grep -E "Native Heap|Dalvik Heap|Graphics|GL mtrack|TOTAL PSS|TOTAL RSS"

# Live CPU % of app process
adb shell top -b -n 1 -p $(adb shell pidof com.hadafmand.app)

# Device Thermal Status & Battery Temperature (tenths of °C, e.g., 345 = 34.5°C)
adb shell dumpsys battery | grep -E "level|temperature"
adb shell dumpsys thermalservice | grep -E "Current status|Temperature" | head -n 10

# Reset & Read Battery Consumption (unplug USB or use wireless adb during 20-min test)
adb shell dumpsys batterystats --reset
# ... run 20-minute workload ...
adb shell dumpsys batterystats com.hadafmand.app | grep -E "Uid|Estimated power|Cpu|Wake lock" | head -n 20
```

### 7.4 Benchmark Recording Sheet (Leave Blank Until Physically Measured)

Run **both `CPU_ONLY` and `GPU_PREFERRED`** for each supported model. Record exact observed values:

| Metric | Qwen3-0.6B INT8 (CPU) | Qwen3-0.6B INT8 (GPU) | Qwen3-0.6B INT4 (CPU) | Qwen3-0.6B INT4 (GPU) | Gemma 4 E2B IT (CPU) | Gemma 4 E2B IT (GPU) |
|---|---|---|---|---|---|---|
| Device Model / SoC / RAM / Android | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Download Size Observed (bytes) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Download + SHA-256 + Atomic Install Time (s) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| First Model Load Time (`engine_initialized loadMs`) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Time to First Token — TTFT (ms, 100-char Persian prompt) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Generation Speed (tokens/sec — count real words/tokens, not `chars/4`) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Peak Memory — `TOTAL PSS` / `Native Heap` / `Graphics` (MB) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Sustained CPU Usage (`top` %) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Battery Temp Start -> End (°C) & Thermal Status | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Battery Drain Over 20-Min Session (% & mAh) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| 20-Minute Continuous Conversation Stability (crashes / OOM / ANR) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |
| Logcat Leak Audit (0 prompt/reply/filename strings?) | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* | *PENDING* |

### 7.5 20-Minute Endurance Protocol
1. Unplug USB (use `adb tcpip 5555` + `adb connect <phone-ip>:5555`) and run `dumpsys batterystats --reset`.
2. Record initial battery level, battery temperature, and `dumpsys meminfo`.
3. Every 60–90 seconds for 20 minutes (~15–20 turns), send a substantive Persian study prompt (mix of explanations, summaries, follow-up questions, and 2 deliberate Stop/Cancel interruptions).
4. Sample `meminfo`, `top`, `battery`, and `thermalservice` at minutes `0`, `5`, `10`, `15`, and `20`.
5. **Pass Criteria:** Zero native crashes (`SIGSEGV`/`SIGABRT`), zero ANRs, zero unbounded memory growth (PSS stabilizes after turn 3), no `THERMAL_STATUS_CRITICAL`, and responsive UI throughout.

### 7.6 Functional Acceptance Checklist (Scenarios A–J)

| ID | Scenario | Exact Execution Steps on Physical Phone | Strict Pass Criteria | Status |
|---|---|---|---|---|
| **A** | **Persian Text Conversation** | Install & activate `Qwen3-0.6B INT8`. Ask 3 Persian study questions (e.g., math derivative, physics law, study tip). | Streaming starts cleanly, coherent Persian RTL text renders without Kotlin `Message(...)` leaks, message persists across app force-stop & reopen (verifying real AndroidKeyStore decrypt). | *PENDING DEVICE* |
| **B** | **Long Conversation & Context Retention** | Run 12+ consecutive turns referencing facts from turn 1 (e.g., student's exam topic and weak chapter). Close & reopen app, continue turn 13. | Model recalls earlier context within bounded seed history; no context overflow crash; conversation restores cleanly from encrypted storage. | *PENDING DEVICE* |
| **C** | **Image Attachment (Vision-Capable Model)** | On Advanced (≥ 8 GB RAM) phone, install & activate `Gemma 4 E2B IT`. Attach `homework_photo_portrait.jpg` via Android Photo Picker; ask in Persian what is written/shown in the image. Also try attaching a 2nd image in a later turn AND verify image button blocks on `Qwen3-0.6B`. | Image downsamples without OOM; **Gemma 4 E2B accurately describes the actual content of the photo** (not generic hallucination). Record whether portrait orientation or 2nd image causes failure (P2-6). Text-only model blocks image cleanly. | *PENDING DEVICE* |
| **D** | **PDF Extraction** | Attach `text_layer_book.pdf` -> ask model to summarize key points in Persian. Then attach `scanned_only.pdf` and an encrypted PDF. | Text-layer PDF extracts accurately offline and model summarizes real content. Scanned PDF rejected with honest "no OCR" message; encrypted PDF rejected cleanly. | *PENDING DEVICE* |
| **E** | **DOCX Extraction** | Attach `lesson_summary.docx` -> ask model 2 factual questions about its contents. Then attach `malformed_test.docx`. | Valid DOCX extracts Persian text cleanly offline; malformed DOCX rejected without crash. | *PENDING DEVICE* |
| **F** | **100% Offline Operation (Airplane Mode)** | After model installation, enable **Airplane Mode** (Wi-Fi + Cellular OFF). Run Scenarios A, B, D, E, and J, plus restart the app and reload history. | Every operation works identically with zero network errors or hangs. Zero network traffic observed (`adb shell dumpsys netstats`). | *PENDING DEVICE* |
| **G** | **Manual Model Selection** | Install 2 models (`Qwen3-0.6B INT4` and `INT8`). Switch to Manual mode, activate `INT4`, run a turn; switch to `INT8`, verify old engine unloads (`model_unloaded`) and new model loads (`engine_initialized`). | Correct model ID logged in `HadafmandLocalAI`, memory reclaimed on switch, UI status card matches active model. | *PENDING DEVICE* |
| **H** | **Automatic Model Selection** | Switch mode to `AUTOMATIC`. Inspect `LocalAiModelsScreen` profiler card and recommended badge. | Profiler reports real device RAM/ABI/storage matching `adb shell`, assigns realistic tier, and selects compatible model automatically. | *PENDING DEVICE* |
| **I** | **Interrupted Generation & Recovery** | Ask for a long Persian explanation. Tap **Stop (`توقف تولید پاسخ`)** mid-stream. Immediately send a follow-up question in the same conversation. | Stream stops within ~1s, partial text saved with `[تولید پاسخ متوقف شد]`, `Engine` stays loaded (no full model reload), fresh `Conversation` recreated from history, and follow-up succeeds cleanly. | *PENDING DEVICE* |
| **J** | **User-Approved Educational Actions** | Send `"تکلیف جدید ریاضی حل تمرین صفحه ۲۰ برای فردا ثبت کن"`. Verify preview card appears; test **Cancel** first (verify 0 DB writes in Assignments tab). Re-send, tap **Confirm**, verify assignment appears in Assignments tab, then tap **Undo (`بازگردانی`)** and verify rollback. Also test forbidden `"حذف همه تکالیف"` (must be rejected & audited). | Zero writes before confirmation; Cancel leaves DB untouched; Confirm persists and passes post-write verification; Undo rolls back cleanly; forbidden command blocked. | *PENDING DEVICE* |

---

## 8. Release Readiness Assessment

| Gate | Status | Justification |
|---|---|---|
| Architecture & Non-Negotiable Constraints (5 tabs, Manual DI, Zero Cloud/Firebase, Room Schema v1 untouched) | **PASS** | Directly verified in source and `1.json` (`identityHash = 5de301454db6bbdd96ecc5259902ba06`). |
| Automated JVM / Robolectric Suite & Lint | **PASS** | `38` suites, `257` tests, `0` failures/errors/skipped; `0` Lint errors. |
| Critical Code Defect Gate (P0 / P1) | **FAIL** | **2 P0 blockers** (paused `.part` deletion on re-entry/restart; corrupted full-size `.part` retry deadlock) and **5 P1 defects** (SAF filename vision spoofing, Keystore fallback key mismatch, stale runtime session on memory/history clear, ignored accelerator switch, `message.toString()` fallback). |
| Security Hardening Gate | **CONDITIONAL FAIL** | Network isolation, HTTPS allowlist, redirect validation, and tool confirmation are solid, **but** P1-1 (SAF spoofing), P1-2 (Keystore fallback), P1-3 (stale memory in live session), and P2-1 (case-sensitive prompt tag sanitization) must be fixed first. |
| Physical ARM64 Runtime & Model Verification | **NOT EXECUTED (BLOCKING)** | Zero physical-device execution of LiteRT-LM `0.20.0`, real `.litertlm` downloads/headers, CPU/GPU benchmarks, 20-minute endurance, or Gemma 4 E2B vision inference. |

### Final Verdict: **NO-GO FOR PRODUCTION RELEASE**
The implementation is a strong, well-structured engineering foundation with verified offline architecture, Room Schema v1 preservation, and comprehensive JVM/Robolectric coverage. However, it **MUST NOT** be declared production-ready until:
1. All **P0 (2)** and **P1 (5)** defects listed in Section 3 & Section 6 are remediated and covered by regression tests, and
2. The full **Section 7 Real-Device Validation & Acceptance Suite (A–J + CPU/GPU + 20-minute endurance + Gemma 4 E2B vision inference)** passes on physical ARM64 Android hardware with recorded real telemetry.
