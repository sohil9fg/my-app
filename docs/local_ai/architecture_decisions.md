# Architecture Decision Records — Hadafmand Local AI

**Application:** Hadafmand (`com.hadafmand.app`)  
**Status:** Phases A–J Implemented & Verified  
**Last Updated:** 2026-12-03

---

## Epistemic Legend
Throughout all Hadafmand Local AI engineering documents, claims are strictly separated into:
- **[VERIFIED FACT]**: Directly observed in repository files, Gradle/test/lint outputs, or official documentation.
- **[ENGINEERING ASSUMPTION]**: Technical expectation requiring empirical verification in a designated build/runtime gate.
- **[PROPOSED SOLUTION]**: Approved architectural design pending phased implementation.
- **[IMPLEMENTED]** / **[TESTED]**: Populated only after code is written and test runs pass.

---

## Baseline & Post-Implementation Snapshot

| Verification Item | Verified Value |
|---|---|
| Package & Application ID | `com.hadafmand.app` (`[VERIFIED FACT]`) |
| `minSdk` / `targetSdk` / `compileSdk` | `24` / `36` / `36` (`minorApiLevel = 1`) (`[VERIFIED FACT]`) |
| AGP / Kotlin / KSP | `9.1.1` / `2.4.21` / `2.3.5` (`[VERIFIED FACT]`) |
| Dependency Injection | Manual `AppContainer` in `HadafmandApplication` — Zero Hilt (`[VERIFIED FACT]`) |
| Room Schema Version & Identity Hash | `version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06` — **Untouched** (`[VERIFIED FACT]`) |
| Room Objects | `11` Entities, `10` DAOs, `18` SQLite Triggers, `2` Partial Unique Indexes, `ALL_MIGRATIONS = emptyArray()` (`[VERIFIED FACT]`) |
| Navigation Structure | 5 primary tabs preserved (`home`, `calendar`, `assignments`, `smart`, `profile`) + sub-routes (`subjects`, `weekly_schedule`, `local_ai_models`) (`[IMPLEMENTED]` / `[TESTED]`) |
| Existing Assistant Infrastructure | `PersianIntentParser` + `LocalAssistantUseCase` + `OperationAuditStore` reused via `AuthorizedToolBridge` (`[IMPLEMENTED]` / `[TESTED]`) |
| Final Test Suite Result | `38` suites (`32` existing + `6` Local AI), `257` tests (`231` existing + `26` Local AI), `0` failed, `0` errors, `0` skipped (`[TESTED]`) |
| Final Lint Result | `0` errors, `47` warnings (`[TESTED]`) |
| Git Repository State | Workspace sandbox has no `.git` directory — no git reset/overwrite performed (`[VERIFIED FACT]`) |

---

## ADR-001: Inference Runtime — Google AI Edge LiteRT-LM (`0.20.0`)

- **Status:** `[IMPLEMENTED]` & `[TESTED]` (Compile/APK/JVM verified; live ARM64 device benchmark pending physical hardware)
- **Context:** Hadafmand requires genuine on-device LLM inference supporting Kotlin coroutines/Flow streaming, cancellation, CPU/GPU delegates, and optional multimodal vision on `minSdk = 24` without cloud APIs or Firebase.
- **Verified Facts:**
  - `com.google.ai.edge.litertlm:litertlm-android:0.20.0` resolved cleanly from `google()` and compiled with Kotlin `2.4.21`, AGP `9.1.1`, and `minSdk = 24`.
  - Public APIs verified at compile time inside `LiteRtLmRuntimeAdapter`: `EngineConfig`, `Engine`, `ConversationConfig(automaticToolCalling = false, tools = emptyList())`, `Conversation.isAlive`, `Conversation.sendMessageAsync(Contents)`, `Conversation.cancelProcess()`, `Conversation.close()`, `Backend.CPU()`, `Backend.GPU()`, `Contents.of(...)`, `Content.Text`, `Content.ImageBytes`.
  - **Dependency Conflict Resolved (`[VERIFIED FACT]`):** `litertlm-android:0.20.0` transitively brings `litert-api:2.4.0` -> `androidx.lifecycle:lifecycle-runtime:2.10.0` (runtime-only), which silently upgraded `androidx.compose.foundation:foundation-layout` to `1.9.0` on runtime classpaths while `compileClasspath` remained on `compose-bom:2024.09.00` (`1.7.2`), causing a `NoSuchMethodError` on `FlowRow`. Excluding `group = "androidx.lifecycle"` on `implementation(libs.litertlm.android)` and adding `debugImplementation(platform(libs.androidx.compose.bom))` aligned compile and runtime Compose versions cleanly with zero changes to existing `libs.versions.toml` pins.
- **Consequences:** All native engine interactions sit behind `LocalInferenceBackend` and `LiteRtLmRuntimeAdapter`, isolating native lifecycle from domain/UI and enabling deterministic JVM/Robolectric testing.

---

## ADR-002: Disable Automatic Tool Calling (`automaticToolCalling = false`) & Preserve Authorized Tool Bridge

- **Status:** `[IMPLEMENTED]` & `[TESTED]`
- **Context:** In LiteRT-LM's `ConversationConfig`, `automaticToolCalling` defaults to `true` (`[VERIFIED FACT]`). If any executable tool were registered, model output—including prompt-injected document text—could execute actions automatically.
- **Decision:**
  1. Always construct `ConversationConfig` with `automaticToolCalling = false` and `tools = emptyList()` (no direct Room/DAO/file callbacks registered inside LiteRT-LM's `ToolManager`).
  2. All educational mutations flow strictly through:
     `Model Request -> Intent Validation -> Preview -> User Confirmation -> Authorized Tool Bridge (PersianIntentParser + LocalAssistantUseCase) -> Execution -> OperationAuditStore -> Validated Undo`.
- **Consequences:** Zero risk of silent DB writes or prompt-injected tool execution; reuses Hadafmand's already-audited confirmation and conflict-checked Undo infrastructure.

---

## ADR-003: Safe Conversation Cancellation via Cancel-Then-Recreate Pattern

- **Status:** Approved
- **Context:** Official LiteRT-LM issue trackers and Android integration docs confirm that invoking `conversation.cancelProcess()` invalidates/poisons the native `Conversation` handle so subsequent `sendMessageAsync()` calls fail (`[VERIFIED FACT]`).
- **Decision:**
  1. Run all native `Engine` / `Conversation` calls (`initialize`, `sendMessageAsync`, `cancelProcess`, `close`) on a single dedicated background thread executor guarded by a `Mutex`.
  2. Never reuse a `Conversation` after `cancelProcess()`. Wait for the active stream to terminate, close the invalidated `Conversation`, mark the session `NEEDS_RECREATION`, and lazily recreate a fresh `Conversation` seeded from persisted conversation history on the next turn (keeping the `Engine` loaded unless releasing due to memory pressure or model switch).
  3. Never close native resources from `viewModelScope` in `onCleared()`; own the lifecycle in an application/container-scoped `ModelLifecycleManager` with its own shutdown scope and `ComponentCallbacks2` (`onTrimMemory`) hooks.

---

## ADR-004: Zero Changes to Room Schema v1 — Encrypted App-Private Storage + Preferences DataStore

- **Status:** Approved
- **Context:** Hadafmand's Room Schema v1 (`identityHash = 5de301454db6bbdd96ecc5259902ba06`) has 18 SQLite triggers, 2 partial unique indexes, and 58 database/migration tests. Modifying Room to v2 is unnecessary for Local AI in v1 and adds migration risk.
- **Decision:**
  1. Preserve Room Schema v1 100% unchanged.
  2. Use **DataStore (`hadafmand_local_ai_preferences`)** ONLY for small scalar settings (selection mode, active model ID, preferred accelerator, and the 3 separated retention preferences). Never store chat text or model binaries in DataStore.
  3. Store **Conversations**, **Long-Term AI Memory**, **Attachment Metadata**, and **Installed Model Registry** as versioned atomic files (`.tmp` + `fsync` + atomic rename) in `filesDir/local_ai/` encrypted at rest with **Android Keystore-backed AES-256-GCM** (via an injectable `LocalAiCryptoProvider` for deterministic JVM/Robolectric testing).
  4. Keep **Conversation History**, **AI Conversational Memory**, and **Attachment Retention** as three independent stores and user-controllable settings, with verified deletion checks.

---

## ADR-005: Realistic Three-Tier Device Profiling (Basic / Standard / Advanced)

- **Status:** Approved
- **Context:** Selecting on-device LLMs solely by total RAM causes OOM crashes on Android devices with heavy background pressure, 32-bit ABIs, or low storage.
- **Decision:** `DeviceCapabilityProfiler` strictly separates:
  1. **Hardware Facts** (total RAM, live available RAM, `lowMemory` / memory pressure, `SUPPORTED_ABIS`, `StatFs` free internal storage, `SDK_INT`, thermal status on API 29+).
  2. **Estimated Model Requirements** (file size, working RAM estimate, storage headroom, ABI/runtime requirements).
  3. **Measured Runtime Performance** (actual model load time, TTFT, tokens/sec recorded ONLY after real execution; `null` until measured).
  Devices are classified into **`BASIC`**, **`STANDARD`**, or **`ADVANCED`** without running automatic prolonged benchmarks.

---

## ADR-006: Document & Vision Processing Boundaries

- **Status:** Approved
- **Context:** Android's built-in `PdfRenderer` renders bitmaps only and does not extract text. Scanned PDFs require OCR, which is out of scope for v1.
- **Decision:**
  1. Use `com.tom-roush:pdfbox-android:2.0.27.0` (`minSdk >= 19`) strictly for extractable text-layer PDFs, with explicit page limits, character limits, encrypted-PDF rejection, and scanned/image-only PDF rejection (zero fake OCR).
  2. Implement `TXT`, `CSV`, and `DOCX` natively in Kotlin using streaming readers and ZIP-Slip/Zip-Bomb-hardened `ZipInputStream` + `XmlPullParser`.
  3. Treat all extracted document text as untrusted data wrapped in strict delimiters that cannot override system instructions or trigger tools.
  4. Gate `VisionProcessor` strictly behind verified `ModelSpec.supportsVision && runtime.isVisionReady`; decode locally with `inSampleSize` downsampling, resolution limits, and MIME + magic-byte checks.
