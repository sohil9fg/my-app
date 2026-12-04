# Changelog — Hadafmand Local AI

## [Phase 4 — Batch 2: P2 & P3 Remediation] — 2026-12-04

### Security, Integrity, Lifecycle, Vision & UX Hardening
- **P2-1 (Prompt Injection Delimiter Sanitization):** Hardened `PromptContextBuilder` with case-insensitive, whitespace/newline/attribute-aware, zero-width-resistant regex sanitization of `<untrusted_document_data>` boundary tags and header attribute escaping.
- **P2-2 (Downloader Hardening):** Replaced subdomain suffix matching in `ModelDownloader` with exact lowercase host allowlist validation, rejected embedded URI credentials and non-443 ports, enforced strict HTTP `206` `Content-Range` start/total validation before resuming, and added a hard streaming byte ceiling (`8 GiB`) enforced prior to writing bytes.
- **P2-3 (Model Artifact Integrity):** Enforced full 40-character commit SHA pinning in `ModelSpec.canDirectDownload`, pinned `Qwen3-0.6B INT8` (`Qwen3-0.6B.litertlm`) to verified commit `e6687177e00897731e7716267eebd4eba0dde7c2` with exact byte size `613,722,264` and SHA-256 `c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108`, and disabled unverified direct download on `Qwen3-0.6B INT4` (`PENDING_EXACT_ARTIFACT_PIN`, SAF import preserved) rather than assuming an unverified checksum.
- **P2-4 (Lifecycle & Cancellation):** Wired foreground/background `ActivityLifecycleCallbacks` in `HadafmandApplication` -> `AppContainer` -> `ModelLifecycleManager` with a cancellable background unload grace period (`60s` default); fixed `LocalAIOrchestrator` to persist cancelled turns under `NonCancellable` and rethrow non-user-initiated `CancellationException` to preserve structured concurrency.
- **P2-5 (Wi-Fi-Only Policy & Manifest Accuracy):** Declared `ACCESS_NETWORK_STATE` in `AndroidManifest.xml`, enforced `wifiOnlyDownloads` via `AndroidDownloadNetworkPolicy` + `ModelDownloader` + `ModelManager`, exposed a UI toggle in `LocalAiModelsScreen`, and corrected the inaccurate Phase A changelog claim below.
- **P2-6 (Vision EXIF, Multi-Image, Native Memory & Monotonic Timing):** Added EXIF orientation correction in `VisionProcessor`, configurable `maxNumImages` + automatic session recreation on multi-image limit in `LocalModelRuntime`/`LiteRtLmRuntimeAdapter`, monotonic elapsed-time measurement (`SystemClock.elapsedRealtime` / `System.nanoTime`), native heap & PSS memory sampling, and explicit separation of measured vs estimated throughput in `MeasuredPerformanceSnapshot` and `LocalAiModelsScreen`.
- **P3-1 (DOCX XXE / DTD Defense-in-Depth):** Explicitly disabled `XmlPullParser.FEATURE_PROCESS_DOCDECL` and rejected `<!DOCTYPE`/`<!ENTITY` declarations in `word/document.xml` before parsing.
- **P3-2 (DELETE_AFTER_SEND Strict Privacy):** Cleared `extractedPreview` alongside `vaultRelativePath` in `LocalAIOrchestrator` when `AttachmentRetentionPolicy.DELETE_AFTER_SEND` is active.
- **P3-3 (Attachment-Preserving Retry):** Updated `LocalAIOrchestrator.retryLastUserMessage()` to preserve document and vision attachments across retries from either the in-memory failed-turn buffer or the encrypted attachment vault, while cleaning up replaced vault blobs.
- **P3-4 (Clear Vision Unavailability UX):** Added an explicit explanation dialog (`local_ai_vision_unavailable_dialog`) in `LocalAiChatSection` when tapping image attach with a text-only or missing model before navigating to Model Manager.

---

## [Phase 3 — Batch 1: P0 & P1 Critical Remediation] — 2026-12-03
- **P0-1 & P0-2:** Moved model download ownership to app-scoped `ModelManager.startDownloadInBackground`, protected resumable partial downloads from orphan sweep, recovered valid partials across process restart, and quarantined/discarded corrupted completed partial staging files before retry while preserving previously installed healthy models.
- **P1-1 through P1-5:** Removed filename-based identity trust for SAF imports (requiring verified SHA-256 match for catalog/vision specs), removed plaintext `.key` fallback from `AndroidKeystoreCryptoProvider` (fail-closed + non-destructive legacy migration helper), synchronized history clear & AI memory changes with live runtime session invalidation, fixed engine reload on accelerator/`maxNumTokens` changes and conservative CPU-first `AUTO` default, and replaced unsafe `Message.toString()` fallback with strict `Content.Text` extraction.

---

## [Phases A–J Implementation & Verification Complete] — 2026-12-03

### Added — Core Local AI Engine, Storage, Security & UI
- **Dependencies & Manifest (Phase A):**
  - Pinned `com.google.ai.edge.litertlm:litertlm-android:0.20.0` (with transitive `androidx.lifecycle` exclusion to prevent a `debugCompileClasspath` Compose `1.7.2` vs `debugRuntimeClasspath` Compose `1.9.0` binary mismatch discovered during verification) and `com.tom-roush:pdfbox-android:2.0.27.0` in `gradle/libs.versions.toml` and `app/build.gradle.kts`.
  - Declared `INTERNET` (strictly scoped to `ModelDownloader`) and optional OpenCL/VNDK native libraries (`libOpenCL.so`, `libvndksupport.so`, `required="false"`) in `AndroidManifest.xml`; preserved `android:allowBackup="false"`. *(Correction audited in Phase 2 / remediated in Phase 4: `ACCESS_NETWORK_STATE` was omitted in Phase A and was formally added in Phase 4 alongside real `wifiOnlyDownloads` enforcement.)*
- **Hardware Profiler & Model Selection (Phases B–C):**
  - Implemented `DeviceCapabilityProfiler` separating hardware facts, estimated thresholds, and real runtime measurements (`Basic` / `Standard` / `Advanced` / `Unsupported`).
  - Implemented `ModelCatalog` (`Qwen3-0.6B INT4`, `Qwen3-0.6B INT8`, `Qwen2.5-1.5B-Instruct` marked `PENDING_EXACT_ARTIFACT_PIN`, `Gemma 4 E2B IT` Vision), `ModelSelector`, and `LocalAiPreferencesRepository` (lightweight DataStore settings).
- **Secure Download, SAF Import & Atomic Model Lifecycle (Phase D):**
  - Implemented `ModelDownloader` (HTTPS-only, host allowlist, manual redirect validation on every hop, HTTP 206 resume), `ModelValidator` (size bounds, header/magic validation, exact SHA-256), `ModelStorageManager` (encrypted registry + physical deletion verification), `ModelInstaller` (atomic swap preserving previous healthy model), and `ModelManager`.
- **Hardened LiteRT-LM Runtime Wrapper (Phase E):**
  - Implemented `LocalInferenceBackend`, `LiteRtLmRuntimeAdapter` (`automaticToolCalling = false`, `tools = emptyList()`, separated `visionBackend`, `Backend.CPU()`/`Backend.GPU()` safe fallback), `LocalModelRuntime` (single-thread executor + `Mutex`, Cancel-Then-Recreate session recovery, ordered `Conversation.close()` before `Engine.close()`, real performance metrics callback), and `ModelLifecycleManager` wired into `HadafmandApplication.onTrimMemory` / `onLowMemory`.
- **Encrypted App-Private Storage & Separated Privacy Controls (Phase F):**
  - Implemented `AndroidKeystoreCryptoProvider` (AES-256-GCM + AAD + atomic `.tmp`/`fsync`/rename), `ConversationRepository`, `ConversationMemoryStore`, `LocalAiAttachmentVault`, and `LocalAiSafeLogger` (redacting prompts, responses, filenames, and attachments).
  - Enforced 3 independent retention settings: **A. Conversation History**, **B. AI Conversational Memory**, and **C. Attachment Retention**.
- **Offline Orchestrator & Authorized Tool Bridge (Phase G):**
  - Implemented `PromptContextBuilder` (explicit `<untrusted_document_data>` prompt-injection boundary), `AuthorizedToolBridge` (wrapping existing `PersianIntentParser` + `LocalAssistantUseCase` with Preview -> Confirmation -> Audit -> Undo), and `LocalAIOrchestrator`.
- **Hardened File & Vision Processors (Phases H–I):**
  - Implemented `LocalFileProcessor` (`TXT`, `CSV`, hardened `DOCX` with ZIP-Slip/Zip-Bomb/encryption rejection, text-layer `PDF` via `pdfbox-android` with explicit rejection of encrypted and scanned image-only PDFs).
  - Implemented `VisionProcessor` (Photo Picker/SAF only, magic-byte validation, `inSampleSize` downsampling, hard-blocked on text-only models).
- **UI & Navigation Integration (Phase J):**
  - Added `SmartHubSection.LOCAL_AI` (`LocalAiChatSection` + `LocalAiChatViewModel`) inside existing `SmartScreen` while preserving all 5 primary navigation tabs (`home`, `calendar`, `assignments`, `smart`, `profile`) and all existing Smart Hub tabs.
  - Added standalone `LocalAiModelsScreen` (`ROUTE_LOCAL_AI_MODELS = "local_ai_models"`) + `LocalAiModelsViewModel`, accessible from Local AI Chat and `ProfileScreen`.
  - Wired all Local AI dependencies lazily in manual DI (`AppContainer` + `MainActivity`); zero Hilt, zero Firebase, zero cloud AI.

### Verified Quality Gates
- `gradle :app:testDebugUnitTest --rerun --configuration-cache`: **38 suites, 257 tests, 0 failures, 0 errors, 0 skipped**.
- `gradle :app:assembleDebug :app:lintDebug --configuration-cache`: **BUILD SUCCESSFUL, 0 Lint errors**.
- Room Schema v1 untouched (`version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06`).

---

## [Pre-Phase-A Audit & Plan Hardening] — 2026-12-03
- Audited existing Hadafmand baseline (`32` suites / `231` tests / `0` lint errors / Room Schema v1), hardened `implementation_plan.md`, and created initial `docs/local_ai/` documentation.
