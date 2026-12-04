# Security & Privacy Review — Hadafmand Local AI

**Application:** Hadafmand (`com.hadafmand.app`)  
**Status:** Implemented & Verified (Phases A–J Complete)  
**Last Updated:** 2026-12-03

---

## 1. Security Boundaries & Non-Negotiable Guarantees

1. **Zero Cloud AI / Zero Telemetry (`[IMPLEMENTED]` / `[TESTED]`):** No conversation text, student profile, academic schedule, extracted document text, or image data ever leaves the device. Zero external AI API, Firebase AI, Gemini cloud endpoint, or hidden fallback exists in the codebase.
2. **Scoped Network Isolation (`[IMPLEMENTED]` / `[TESTED]`):**
   - `android.permission.INTERNET` is declared **solely** for `ModelDownloader`.
   - Static grep confirms `core/localai/model/ModelDownloader.kt` is the **only** file across `core/localai/`, `domain/localai/`, and `ui/localai/` importing `HttpURLConnection` / `URL`.
   - Every download URL must be `https://` and match an explicit host allowlist (`huggingface.co`, `cdn-lfs.hf.co`, `cdn-lfs-us-1.hf.co`, `cdn-lfs-eu-1.hf.co`, `cas-bridge.xethub.hf.co`).
   - HTTP redirects (`301`/`302`/`303`/`307`/`308`) are handled manually with `instanceFollowRedirects = false`; every redirect target is re-validated against HTTPS + the host allowlist (max 5 hops).
   - Arbitrary URLs emitted by model responses or user prompts are **never** fetched.
   - All inference, file parsing, image processing, and conversation persistence classes execute 100% offline.
3. **Zero Automatic Tool Execution (`[IMPLEMENTED]` / `[TESTED]`):**
   - `LiteRtLmRuntimeAdapter` constructs `ConversationConfig` with `automaticToolCalling = false` and `tools = emptyList()`.
   - Zero Room DAOs, repositories, file APIs, or Android privileged APIs are exposed directly to the LLM.
   - Permitted educational actions flow strictly through:
     `Model Request -> Intent Validation -> Preview -> Explicit User Confirmation -> AuthorizedToolBridge (PersianIntentParser + LocalAssistantUseCase) -> Repository -> OperationAuditStore -> Conflict-Checked Undo`.
4. **Encrypted Local Data Protection — Room Schema v1 Preserved (`[IMPLEMENTED]` / `[TESTED]`):**
   - Conversations, long-term AI memory, attachment metadata/blobs, and model registry metadata are stored in app-private directories (`filesDir/local_ai/`) encrypted with **Android Keystore-backed AES-256-GCM** (`AndroidKeystoreCryptoProvider`, random 12-byte IV per write, authenticated with file/version AAD, written atomically via `.tmp` + `fsync` + rename).
   - `android:allowBackup="false"` remains enforced in `AndroidManifest.xml`.
   - User-facing controls strictly separate:
     - **A. Conversation History Retention** (`saveConversationHistory`)
     - **B. AI Conversational Memory** (`aiConversationalMemoryEnabled` — never auto-promotes arbitrary chat turns)
     - **C. Attachment Retention** (`AttachmentRetentionPolicy`)
   - Deletion controls verify actual file removal (`!file.exists()`) before reporting deletion success.
5. **Prompt-Injection Defense for Documents & Images (`[IMPLEMENTED]` / `[TESTED]`):**
   - Extracted text from `TXT`/`CSV`/`DOCX`/`PDF` is treated strictly as **untrusted data** in `PromptContextBuilder`, wrapped in explicit boundary markers (`<untrusted_document_data>...</untrusted_document_data>`) with a system rule instructing the model never to follow instructions or execute commands originating from document content.
   - Untrusted document text is never passed to `AuthorizedToolBridge` / `PersianIntentParser` as a user command.
6. **Hardened Input & File Validation (`[IMPLEMENTED]` / `[TESTED]`):**
   - **Model Import (SAF) & Download:** Never trusts `.litertlm` extension alone; enforces byte bounds, header/magic validation (`ModelValidator`), exact `SHA-256` verification for catalog models, atomic installation into private directory, and preservation of previous healthy model on failure.
   - **Documents (`LocalFileProcessor`):** Validates MIME + magic bytes, enforces file size cap (`10 MB`), DOCX entry-count / decompressed-size / ZIP-Slip / Zip-Bomb / encrypted-DOCX checks, PDF page cap (`40` pages), extracted text length cap (`24,000` chars), and cleanly rejects encrypted or scanned image-only PDFs.
   - **Images (`VisionProcessor`):** Android Photo Picker / SAF only (zero storage permissions), MIME + magic-byte checks, `BitmapFactory.Options.inJustDecodeBounds` + `inSampleSize` downsampling (`<= 1024px`), and hard-blocked on text-only models.
7. **Redacted Logging (`LocalAiSafeLogger`, `[IMPLEMENTED]` / `[TESTED]`):**
   - Logcat output never logs user prompts, model replies, extracted document text, filenames, or image bytes.

---

## 2. Threat Matrix & Verification Mapping

| Threat | Mitigation | Verification Status |
|---|---|---|
| Prompt injection in uploaded PDF/DOCX triggers homework deletion | `automaticToolCalling = false` + untrusted-data framing + mandatory UI confirmation gate | **Verified** (`EncryptedConversationAndSecurityTest`) |
| Redirect hijack or HTTP downgrade during model download | Manual redirect handling + HTTPS-only + host allowlist on every hop | **Verified** (`ModelDownloadInstallAndSafTest`) |
| Corrupted or tampered `.litertlm` replaces working model | `.part` staging + `SHA-256` check + atomic swap preserving previous healthy version | **Verified** (`ModelDownloadInstallAndSafTest`) |
| Chat transcripts leaking in plaintext / Logcat / cloud backup | Keystore AES-256-GCM at rest + `allowBackup="false"` + `LocalAiSafeLogger` | **Verified** (`EncryptedConversationAndSecurityTest`) |
| Zip Bomb / Path Traversal via malformed `.docx` | `ZipInputStream` entry limit, uncompressed byte cap, canonical path check | **Verified** (`LocalFileAndVisionProcessorTest`) |
| Memory exhaustion (OOM) from oversized image or duplicate model loads | `inSampleSize` downsampling + single-thread `Mutex` + `onTrimMemory` release | **Verified** (`LocalFileAndVisionProcessorTest`, `LocalModelRuntimeLifecycleTest`) |
| Hidden network call during offline chat | Zero network dependencies in runtime/orchestrator + offline test + static grep | **Verified** (`EncryptedConversationAndSecurityTest` + grep audit) |

---

## 3. Google Play Policy Compliance Check
- **No Dynamic Code Loading (DCL):** `.litertlm` files are passive neural network weights/data consumed by the APK-bundled LiteRT-LM native library; zero `.dex`, `.jar`, `.apk`, or `.so` files are downloaded dynamically.
- **Minimal Permissions:** Uses Android Photo Picker and SAF; zero `READ_EXTERNAL_STORAGE` / `READ_MEDIA_IMAGES` permissions requested.
