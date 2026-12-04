# Changelog — Hadafmand Local AI

## [Phases A–J Implementation & Verification Complete] — 2026-12-03

### Added — Core Local AI Engine, Storage, Security & UI
- **Dependencies & Manifest (Phase A):**
  - Pinned `com.google.ai.edge.litertlm:litertlm-android:0.20.0` (with transitive `androidx.lifecycle` exclusion to prevent a `debugCompileClasspath` Compose `1.7.2` vs `debugRuntimeClasspath` Compose `1.9.0` binary mismatch discovered during verification) and `com.tom-roush:pdfbox-android:2.0.27.0` in `gradle/libs.versions.toml` and `app/build.gradle.kts`.
  - Declared `INTERNET` (strictly scoped to `ModelDownloader`), `ACCESS_NETWORK_STATE`, and optional OpenCL/VNDK native libraries (`libOpenCL.so`, `libvndksupport.so`, `required="false"`) in `AndroidManifest.xml`; preserved `android:allowBackup="false"`.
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
