# Hadafmand Local AI — Phase 4 Remediation Report (Batch 2: P2 & P3)

**Date:** 2026-12-04  
**Scope:** Controlled Batch 2 remediation of all **6 P2** defects (`P2-1` through `P2-6`) and all **4 P3** items (`P3-1` through `P3-4`) identified in `docs/local_ai/independent_verification.md`, without redesigning the application or regressing Phase 3 (Batch 1) fixes.

---

## 1. Mandatory Preservation Verification

| Constraint | Status | Verification Evidence |
|---|---|---|
| **Room Schema v1 & Identity Hash** | **PRESERVED** | `app/schemas/com.hadafmand.app.data.local.db.HadafmandDatabase/1.json` remains `version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06`, `11` entities untouched; KSP regenerated without schema drift. |
| **Five Primary Navigation Tabs** | **PRESERVED** | `HadafmandDestination.entries` (`HOME`, `CALENDAR`, `ASSIGNMENTS`, `SMART`, `PROFILE`) intact and verified by `LocalAiUiAndNavigationTest`. |
| **Manual Dependency Injection** | **PRESERVED** | All Local AI components remain lazily constructed in `di/AppContainer.kt`; zero Hilt added. |
| **Offline-Only Inference** | **PRESERVED** | Zero network code in `LocalAIOrchestrator`, `LocalModelRuntime`, `LiteRtLmRuntimeAdapter`, `LocalFileProcessor`, or `VisionProcessor`. `INTERNET` and `ACCESS_NETWORK_STATE` remain strictly scoped to explicit user-consented `ModelDownloader` downloads. |
| **LiteRT-LM 0.20.0 Preserved** | **PRESERVED** | `gradle/libs.versions.toml` and `app/build.gradle.kts` untouched (`com.google.ai.edge.litertlm:litertlm-android:0.20.0`, zero dependency upgrades). |
| **No Cloud AI / No Weakened Security** | **PRESERVED** | Zero cloud AI or Firebase dependencies; AES-256-GCM + Android Keystore fail-closed storage preserved. |
| **Zero Phase 3 Regressions** | **VERIFIED** | All 270 pre-existing tests (including all Phase 3 Batch 1 regression suites) plus 13 new Phase 4 regression tests pass (`283 / 283`). |

---

## 2. Defect-by-Defect Remediation Summary

### Batch 2 — P2 Defects

#### P2-1: Prompt Injection Delimiter Sanitization
- **Root Cause:** `PromptContextBuilder.sanitizeDocumentDelimiters` previously used case-sensitive literal `.replace("<untrusted_document_data", ...)` and `.replace("</untrusted_document_data>", ...)`, allowing uppercase/mixed-case closing tags (`</UNTRUSTED_DOCUMENT_DATA>`), whitespace/newline variants (`</ untrusted_document_data >`), attributes, zero-width obfuscated tags, or unclosed tags to break out of the untrusted document boundary. Header attributes (`name`, `type`) only stripped `"` without stripping CR/LF or angle brackets.
- **Files Changed:**
  - `app/src/main/java/com/hadafmand/app/domain/localai/PromptContextBuilder.kt`
- **Exact Implementation:**
  - Added `internal fun sanitizeDocumentDelimiters(raw: String)` which neutralizes zero-width formatting characters (`[\u200B\u200D\u2060\uFEFF]`, preserving Persian ZWNJ `\u200C`) inside `<...>` tag spans and replaces any case-insensitive, whitespace/newline/hyphen/underscore/attribute variant or unclosed variant of `<untrusted_document_data...>` / `</untrusted_document_data...>` via `UNTRUSTED_TAG_REGEX` (`IGNORE_CASE`, `DOT_MATCHES_ALL`) with `[sanitized_document_boundary]`.
  - Hardened `internal fun sanitizeAttribute(raw: String)` to strip `\r`, `\n`, `"`, `<`, and `>` before interpolating `name` and `type` into the opening tag.
- **Regression Test:** `Phase4Batch2RemediationTest.p2_1_promptContextBuilder_neutralizesCaseVariantMalformedAndZeroWidthDelimiterEscapes`.

#### P2-2: Downloader Hardening
- **Root Cause:** `ModelDownloader.validateUrlAllowed` previously accepted arbitrary subdomains via `endsWith(".$allowedHost")` (allowing untrusted subdomains under allowed domains), did not explicitly reject embedded URI credentials or non-443 ports, accepted HTTP `206` responses without validating `Content-Range`, and lacked a hard streaming byte ceiling when servers omitted or misreported `Content-Length`.
- **Files Changed:**
  - `app/src/main/java/com/hadafmand/app/core/localai/model/ModelDownloader.kt`
- **Exact Implementation:**
  - Replaced suffix matching with exact lowercase host membership (`host !in normalizedAllowedHosts`) against the explicit allowlist (`huggingface.co`, `cdn-lfs.hf.co`, `cdn-lfs-us-1.hf.co`, `cdn-lfs-eu-1.hf.co`, `cdn-lfs-68.hf.co`, `cas-bridge.xethub.hf.co`, `transfer.xethub.hf.co`, `storage.googleapis.com`).
  - Explicitly rejected embedded `rawUserInfo` (`user:pass@host`) and non-443 ports (`port != -1 && port != 443`), enforced on both the initial URL and every redirect hop (`MAX_REDIRECT_HOPS = 6`).
  - Added `contentRange: String?` on `HttpDownloadStream` (populated from `conn.getHeaderField("Content-Range")` in `UrlConnectionModelHttpClient`) and `internal fun parseAndValidateContentRange(...)`: HTTP `206` is now rejected unless `existingBytes > 0`, `Content-Range` parses strictly as `bytes <start>-<end>/<total>`, `start == existingBytes`, `end >= start`, and `total` matches `spec.fileSizeBytes` (when pinned) and `<= maxDownloadBytes`.
  - Added a hard `maxDownloadBytes` ceiling (`DEFAULT_MAX_DOWNLOAD_BYTES = 8 GiB`), enforced both on projected `Content-Length` and before every `fos.write(...)` in the streaming loop; exceeding the ceiling aborts immediately and deletes the corrupt staging `.part` file.
- **Regression Tests:**
  - `Phase4Batch2RemediationTest.p2_2_downloader_enforcesExactHostAllowlist_rejectsCredentialsPortsAndHostileRedirects`
  - `Phase4Batch2RemediationTest.p2_2_downloader_validatesContentRangeOnHttp206_andEnforcesStreamingByteCeiling`

#### P2-3: Model Artifact Integrity
- **Root Cause:** `ModelCatalog` used an abbreviated 12-character commit hash (`e6687177e008`) for `QWEN3_0_6B_INT8` and `QWEN3_0_6B_INT4`; `QWEN3_0_6B_INT8` listed a stale `fileSizeBytes` (`614,236,160`) from an older revision rather than the exact size of the verified artifact; and `QWEN3_0_6B_INT4`'s checksum could not be independently confirmed for the full commit hash. `ModelSpec.canDirectDownload` did not enforce full 40-character commit SHA pinning.
- **Files Changed:**
  - `app/src/main/java/com/hadafmand/app/core/localai/model/ModelCatalog.kt`
  - `docs/local_ai/model_compatibility_matrix.md`
- **Exact Implementation:**
  - Tightened `ModelSpec.canDirectDownload` to require `artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED`, non-null `downloadUrl`, `fileSizeBytes > 0L`, valid 64-char hex `sha256`, valid 40-char hex `immutableRevision`, and `downloadUrl.contains("/resolve/$immutableRevision/")`.
  - Independently verified `litert-community/Qwen3-0.6B` commit `e6687177e00897731e7716267eebd4eba0dde7c2` (`QWEN3_0_6B_VERIFIED_COMMIT_SHA`):
    - **`QWEN3_0_6B_INT8` (`Qwen3-0.6B.litertlm`):** Pinned to full 40-char commit `e6687177e00897731e7716267eebd4eba0dde7c2`, verified exact size `613,722,264` bytes, and verified SHA-256 `c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108`.
    - **`QWEN3_0_6B_INT4` (`Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm`):** Updated `immutableRevision` to full 40-char commit `e6687177e00897731e7716267eebd4eba0dde7c2`. Because the previously recorded SHA-256 (`bf1aba9c...`) could not be independently verified for that exact commit, `downloadUrl` and `sha256` were set to `null` and `artifactPinStatus = ArtifactPinStatus.PENDING_EXACT_ARTIFACT_PIN` (honestly disabling direct HTTPS download rather than inventing/assuming a checksum, while keeping SAF import enabled).
  - Updated `docs/local_ai/model_compatibility_matrix.md` to reflect the verified commit hashes, exact byte sizes, and pin status.
- **Regression Test:** `Phase4Batch2RemediationTest.p2_3_modelCatalog_enforcesFull40CharCommitHashes_andNoUnverifiedDirectDownloads`.

#### P2-4: Lifecycle & Cancellation Semantics
- **Root Cause:**
  1. `ModelLifecycleManager.onAppBackgrounded()` existed but was never wired to any Android process/activity lifecycle observer, so models loaded in RAM stayed resident indefinitely when the user left the app unless `onTrimMemory` fired.
  2. `LocalAIOrchestrator.sendMessage()` caught and swallowed ALL `CancellationException`s indiscriminately (breaking Kotlin structured concurrency when an external coroutine scope cancelled) and called suspending persistence inside a cancelled coroutine context without `NonCancellable`.
- **Files Changed:**
  - `app/src/main/java/com/hadafmand/app/core/localai/runtime/ModelLifecycleManager.kt`
  - `app/src/main/java/com/hadafmand/app/HadafmandApplication.kt`
  - `app/src/main/java/com/hadafmand/app/di/AppContainer.kt`
  - `app/src/main/java/com/hadafmand/app/domain/localai/LocalAIOrchestrator.kt`
- **Exact Implementation:**
  - Added configurable `backgroundUnloadGraceMs` (default `60_000L`) and `onAppForegrounded()` to `ModelLifecycleManager`: background transitions schedule a cancellable delayed unload (preventing premature unloads during brief Photo Picker / SAF trips) and cancel that pending unload immediately upon returning to foreground.
  - Registered `ActivityLifecycleCallbacks` in `HadafmandApplication` (ignoring `activity.isChangingConfigurations`) forwarding `0 -> 1` started transitions to `AppContainer.handleAppForegrounded()` and `1 -> 0` transitions to `AppContainer.handleAppBackgrounded()` — strictly guarded by `if (localModelRuntimeInitialized)` to preserve lazy initialization.
  - In `LocalAIOrchestrator`, tracked explicit user stops via `userStopRequested: AtomicBoolean`: inside `catch (ce: CancellationException)`, cancelled assistant state is persisted inside `withContext(NonCancellable)` so encrypted disk writes cannot be aborted mid-write, `isGenerating` is cleaned up in `finally`, and any non-user-initiated `CancellationException` is rethrown to preserve structured concurrency.
- **Regression Tests:**
  - `Phase4Batch2RemediationTest.p2_4_modelLifecycleManager_gracePeriodCancelledOnForeground_andUnloadsWhenSustainedInBackground`
  - `Phase4Batch2RemediationTest.p2_4_orchestrator_rethrowsExternalCancellation_andPersistsCancelledStateCleanly`

#### P2-5: Wi-Fi Preference Enforcement & Changelog Accuracy
- **Root Cause:** `LocalAiPreferences.wifiOnlyDownloads` (default `true`) was stored in DataStore but never checked by `ModelDownloader`/`ModelManager`, had no toggle in `LocalAiModelsScreen`, and `ACCESS_NETWORK_STATE` was missing from `AndroidManifest.xml` despite being claimed in `docs/local_ai/changelog.md`.
- **Files Changed:**
  - `app/src/main/AndroidManifest.xml`
  - `app/src/main/java/com/hadafmand/app/core/localai/model/ModelDownloader.kt`
  - `app/src/main/java/com/hadafmand/app/core/localai/model/ModelManager.kt`
  - `app/src/main/java/com/hadafmand/app/di/AppContainer.kt`
  - `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsViewModel.kt`
  - `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsScreen.kt`
  - `app/src/main/java/com/hadafmand/app/ui/navigation/HadafmandNavigation.kt`
  - `docs/local_ai/changelog.md`
- **Exact Implementation:**
  - Declared `<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />` in `AndroidManifest.xml`.
  - Added `DownloadNetworkPolicy` + `AndroidDownloadNetworkPolicy(context)` (checking `ConnectivityManager.activeNetwork` + `NET_CAPABILITY_NOT_METERED` / `!isActiveNetworkMetered`) and wired it in `AppContainer` -> `ModelDownloader`.
  - Enforced `wifiOnlyDownloads` in `ModelManager.downloadAndInstallModel` -> `ModelDownloader.downloadToStaging(spec, requireUnmeteredNetwork)`, failing fast with code `"WIFI_ONLY_REQUIRED"` and clear Persian guidance before opening any network socket when metered.
  - Added `setWifiOnlyDownloads(enabled: Boolean)` in `LocalAiModelsViewModel`, wired `onSetWifiOnlyDownloads` in `HadafmandNavigation`, and added a Material 3 `Switch` (`testTag = "local_ai_toggle_wifi_only"`) in `LocalAiModelsScreen`.
  - Corrected the inaccurate Phase A `ACCESS_NETWORK_STATE` statement in `docs/local_ai/changelog.md` and documented Phase 3 and Phase 4 accurately.
- **Regression Test:** `Phase4Batch2RemediationTest.p2_5_modelManager_enforcesWifiOnlyPreference_blocksOnMetered_andSucceedsWhenDisabledOrUnmetered`.

#### P2-6: Vision & Telemetry Improvements
- **Root Cause:**
  1. `VisionProcessor` decoded camera images without applying EXIF orientation transforms.
  2. `LiteRtLmRuntimeAdapter` hardcoded `maxNumImages = 1` without rotating sessions when a user sent multiple images in one conversation.
  3. `LocalModelRuntime` and `LiteRtLmRuntimeAdapter` measured durations using wall-clock `System.currentTimeMillis()` (vulnerable to NTP/time jumps), only sampled JVM heap (missing native/PSS memory where LiteRT-LM model weights actually live), and displayed approximate `chars / 4` token speed without clearly distinguishing measured metrics from heuristic estimates.
- **Files Changed:**
  - `app/src/main/java/com/hadafmand/app/core/localai/vision/VisionProcessor.kt`
  - `app/src/main/java/com/hadafmand/app/core/localai/runtime/LocalInferenceBackend.kt`
  - `app/src/main/java/com/hadafmand/app/core/localai/runtime/LiteRtLmRuntimeAdapter.kt`
  - `app/src/main/java/com/hadafmand/app/core/localai/runtime/LocalModelRuntime.kt`
  - `app/src/main/java/com/hadafmand/app/core/localai/profiler/DeviceCapabilityProfiler.kt`
  - `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiModelsScreen.kt`
- **Exact Implementation:**
  - **EXIF Orientation:** `VisionProcessor` reads EXIF orientation via Android framework `android.media.ExifInterface(ByteArrayInputStream(rawBytes))`, transforms the decoded `Bitmap` using `android.graphics.Matrix` (`applyExifOrientation`) for all 8 EXIF orientation values before scaling/JPEG encoding, recycles intermediate bitmaps in `finally`, and records `exifOrientation` on `PreparedVisionImage`.
  - **Multi-Image Sessions:** Added configurable `maxNumImages = RuntimeInitConfig.DEFAULT_MAX_NUM_IMAGES` (`4`) to `RuntimeInitConfig` and `LiteRtLmRuntimeAdapter`. `LocalModelRuntime` tracks `imagesSentInActiveSession` and automatically recreates the native session from persisted history before sending an image that would exceed the session image budget.
  - **Monotonic Timing & Native Memory:** Switched default duration timers in `LiteRtLmRuntimeAdapter` and `LocalModelRuntime` to `SystemClock.elapsedRealtime()` (with `System.nanoTime() / 1_000_000L` fallback on JVM), keeping wall-clock `wallClockUtcMs` solely for `measuredAtUtcMillis`. Added `RuntimeMemorySampler` reading JVM heap, `Debug.getNativeHeapAllocatedSize()`, and `Debug.MemoryInfo.totalPss * 1024L`.
  - **Measured vs. Estimated Separation:** Extended `MeasuredPerformanceSnapshot` with directly measured fields (`totalGenerationDurationMs`, `emittedCharacters`, `measuredCharsPerSecond`, `nativeHeapBytes`, `processPssBytes`) explicitly separated from `estimatedTokensPerSecond` (`isTokenSpeedEstimated = true`), and updated `LocalAiModelsScreen` to label measured throughput/memory separately from approximate token speed.
- **Regression Tests:**
  - `Phase4Batch2RemediationTest.p2_6_visionProcessor_appliesExifRotationTransform_toOutputDimensions`
  - `Phase4Batch2RemediationTest.p2_6_localModelRuntime_rotatesSessionOnMultiImageBudget_usesMonotonicClock_andRecordsNativeMemory`

---

### Batch 2 — P3 Polish & Defense-in-Depth Items

#### P3-1: Explicit DOCX XML Pull Parser XXE / DTD Hardening
- **Root Cause:** `LocalFileProcessor.parseDocxDocumentXml` relied on Android `XmlPullParser`'s default non-expanding behavior without explicitly disabling `FEATURE_PROCESS_DOCDECL` or rejecting `<!DOCTYPE`/`<!ENTITY` declarations.
- **Files Changed:** `app/src/main/java/com/hadafmand/app/core/localai/files/LocalFileProcessor.kt`
- **Exact Implementation:** Added `containsForbiddenXmlDtd(xmlBytes)` scanning `word/document.xml` for `<!DOCTYPE` or `<!ENTITY` (case-insensitive) and rejecting with code `"DOCX_DTD_FORBIDDEN"`, explicitly set `factory.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)`, applied optional SAX/Apache entity-blocking features safely on the `XmlPullParser` instance, and guarded `XmlPullParser.DOCDECL` events with `SecurityException`.
- **Regression Test:** `Phase4Batch2RemediationTest.p3_1_localFileProcessor_explicitlyRejectsDocxWithDoctypeOrEntityDeclaration`.

#### P3-2: Clear `extractedPreview` Under `DELETE_AFTER_SEND`
- **Root Cause:** When `AttachmentRetentionPolicy.DELETE_AFTER_SEND` was active, `LocalAIOrchestrator` skipped writing the vault blob (`vaultRelativePath = null`) but still persisted `extractedPreview` (up to 220 characters of extracted document text or image dimensions) in the encrypted conversation JSON.
- **Files Changed:** `app/src/main/java/com/hadafmand/app/domain/localai/LocalAIOrchestrator.kt`
- **Exact Implementation:** Set `extractedPreview = null` alongside `vaultRelativePath = null` on both `DOCUMENT_TEXT` and `IMAGE_VISION` `AiAttachmentRef`s whenever `prefs.attachmentRetentionPolicy == AttachmentRetentionPolicy.DELETE_AFTER_SEND`.
- **Regression Test:** `Phase4Batch2RemediationTest.p3_2_deleteAfterSend_clearsBothVaultPathAndExtractedPreviewOnDisk`.

#### P3-3: Preserve Attachments During `retryLastUserMessage()`
- **Root Cause:** `LocalAIOrchestrator.retryLastUserMessage()` previously called `sendMessage(lastUser.content)` with an empty `PendingAttachmentDraft()`, dropping attached documents and images on retry and leaving orphaned vault blobs behind.
- **Files Changed:** `app/src/main/java/com/hadafmand/app/domain/localai/LocalAIOrchestrator.kt`
- **Exact Implementation:** Added `reconstructRetryDraft(...)` which restores the attachment draft either from an in-memory-only failed-turn buffer (`failedTurnRetryDrafts`, cleared immediately on success/delete/history-clear so `DELETE_AFTER_SEND` privacy is never weakened) or by decrypting stored vault blobs via `attachmentVault.readDecryptedAttachment(...)`. Replaced vault blobs from the failed attempt are deleted before re-sending so retries never leak orphaned vault files.
- **Regression Test:** `Phase4Batch2RemediationTest.p3_3_retryLastUserMessage_preservesDocumentAttachment_acrossFailureAndVaultReload`.

#### P3-4: Explicit Vision Unavailability Explanation Before Redirect
- **Root Cause:** Tapping `local_ai_attach_image_button` in `LocalAiChatSection` when `supportsVision == false` immediately navigated to `LocalAiModelsScreen` without explaining why image attachment was unavailable.
- **Files Changed:** `app/src/main/java/com/hadafmand/app/ui/localai/LocalAiChatSection.kt`
- **Exact Implementation:** Added a Material 3 `AlertDialog` (`testTag = "local_ai_vision_unavailable_dialog"`) that clearly explains whether no model is installed or the active model is text-only, offering `"رفتن به مدیریت مدل‌ها"` (`local_ai_vision_open_models_button`) and `"متوجه شدم"` (`local_ai_vision_dismiss_button`).
- **Regression Test:** `Phase4Batch2RemediationTest.p3_4_tappingImageAttachWithoutVisionModel_showsExplanationDialogBeforeOpeningModelManager`.

---

## 3. Verification Results

All required build, test, and static analysis commands were executed cleanly after the final code edit:

| Verification Gate | Command / Tool | Result |
|---|---|---|
| **Full Unit & Robolectric Test Suite** | `gradle :app:testDebugUnitTest --rerun --console=plain` | **PASSED** — **41 suites, 283 tests, 0 failures, 0 errors, 0 skipped** (all 270 baseline/Phase 3 tests + 13 new Phase 4 regression tests). |
| **Debug APK Assembly** | `gradle :app:assembleDebug --console=plain` | **BUILD SUCCESSFUL** |
| **Android Lint** | `gradle :app:lintDebug --console=plain` | **BUILD SUCCESSFUL** — **0 Lint errors** |
| **Applet Compilation Check** | `compile_applet` | **Build succeeded** |
| **Room Schema v1 Verification** | `app/schemas/com.hadafmand.app.data.local.db.HadafmandDatabase/1.json` | **`version = 1`, `identityHash = 5de301454db6bbdd96ecc5259902ba06` (exact match)** |

*(Note: Existing test fixtures in `ModelDownloadInstallAndSafTest.kt` and `Phase3DownloadAndRuntimeRegressionTest.kt` were updated only so their synthetic HTTP 206 mocks supply RFC-valid `Content-Range` headers and their synthetic `ModelSpec` test URLs match full 40-character commit hashes required by the stricter P2-2 and P2-3 production checks.)*

---

## 4. Security & Privacy Implications

1. **Prompt Injection Boundary Hardened:** Mixed-case, whitespace, attribute, and zero-width tag obfuscations inside untrusted document text or filenames can no longer close or spoof `<untrusted_document_data>` boundaries.
2. **Download Transport & Supply-Chain Hardened:** Exact host allowlisting eliminates subdomain-takeover / wildcard-subdomain bypasses; strict `Content-Range` checks prevent byte-offset splicing corruption on resumed downloads; the `8 GiB` streaming ceiling prevents disk-exhaustion DoS; and full 40-char commit SHA pinning prevents tag/branch substitution attacks. Unverified direct download for `Qwen3-0.6B INT4` is disabled rather than relying on an unconfirmed checksum.
3. **Strict Ephemeral Attachment Privacy:** Under `DELETE_AFTER_SEND`, zero attachment bytes AND zero extracted text previews are persisted to encrypted disk history.
4. **DOCX XML Hardening:** Explicit DTD/ENTITY rejection + `FEATURE_PROCESS_DOCDECL = false` provides defense-in-depth against XXE/entity-expansion payloads in untrusted `.docx` uploads.
5. **Memory Reclamation & Concurrency Integrity:** Sustained background transitions now unload native model weights after a 60-second grace period, and external coroutine cancellation propagates cleanly without leaving partially written encrypted files or stuck `isGenerating` states.

---

## 5. Remaining Limitations & Honesty Statement

- **No Physical Device Validation Yet:** This cloud build environment has no physical ARM64 Android device or ADB access. All verification was conducted via Gradle compilation, Android Lint, and JVM/Robolectric unit and Compose UI tests (`283 / 283` passed).
- **Physical-Device Tests Still Required Before Production Release:**
  1. End-to-end LiteRT-LM `0.20.0` native model load, streaming, cancellation, and background unload on real ARM64 Android hardware.
  2. Real-device Gemma 4 E2B multimodal vision inference (including rotated EXIF camera photos and multi-image session rotation).
  3. Real-device thermal/memory behavior (Native heap & PSS measurements) and live HTTPS download/resume over Wi-Fi vs. metered mobile data.
  4. Independent SHA-256 + exact file size verification of `Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm` at commit `e6687177e00897731e7716267eebd4eba0dde7c2` (or a newer pinned commit) before re-enabling direct HTTPS download for `QWEN3_0_6B_INT4`.
- **Production Readiness:** Not yet claimed — pending the physical-device validation gates above.
