# Model Compatibility Matrix — Hadafmand Local AI

**Target Runtime:** `com.google.ai.edge.litertlm:litertlm-android:0.20.0` (compiled & verified in Gradle)  
**Target Android Platform:** `minSdk = 24`, `targetSdk = 36`, `arm64-v8a` required for native LLM inference  
**Status:** Implemented & Verified in `ModelCatalog.kt` (Last Updated: 2026-12-19)

---

## 1. Runtime & Format Verification Summary

| Check | Status | Classification | Notes |
|---|---|---|---|
| Google Maven artifact `com.google.ai.edge.litertlm:litertlm-android:0.20.0` | Resolved & Compiled | `[VERIFIED FACT]` | Compiled cleanly in `LiteRtLmRuntimeAdapter.kt` with `exclude(group = "androidx.lifecycle")` to keep Compose 1.7.2 aligned. |
| `minSdk = 24` compatibility | Compatible | `[VERIFIED FACT]` | Matches Hadafmand `minSdk = 24`. |
| Primary model format | `.litertlm` bundle | `[VERIFIED FACT]` | Single-file bundle containing quantized weights, tokenizer, and metadata. Legacy `.task` files are NOT accepted as `.litertlm`. |
| CPU execution (`Backend.CPU()`) | Supported (ARM64) | `[VERIFIED FACT]` | Baseline execution path on 64-bit ARM devices. |
| GPU execution (`Backend.GPU()`) | Supported on compatible GPUs | `[VERIFIED FACT]` | Requires `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` and `libvndksupport.so` in manifest; automatic safe fallback to CPU if GPU init fails. |
| NPU execution (`Backend.NPU()`) | Excluded in v1 general catalog | `[VERIFIED FACT]` | Requires SoC-specific compiled `.litertlm` binaries (e.g., Qualcomm/MediaTek/Tensor); reported transparently as unavailable in general catalog. |
| Separate Vision Backend (`visionBackend`) | Supported for multimodal `.litertlm` only | `[VERIFIED FACT]` | Configured separately in `EngineConfig`; disabled (`null`) for text-only models. |
| Streaming & Cancellation | `sendMessageAsync` (`Flow`) + `cancelProcess()` | `[VERIFIED FACT]` | `cancelProcess()` invalidates the `Conversation`; runtime enforces Cancel-Then-Recreate. |
| Tool Calling Control | `automaticToolCalling = false` | `[VERIFIED FACT]` | Explicitly disabled in `ConversationConfig` (overrides library default `true`). |

---

## 2. Candidate Model Catalog Matrix

> **Policy:** No model is advertised with unverified capabilities. No remote HTTPS download is enabled without an immutable revision pin, exact byte size, and verified `SHA-256` checksum.
>
> **Default starter:** Qwen3 0.6B INT4 is the lightweight recommendation when the device passes the model's RAM, storage, ABI, and runtime checks.

| Model ID | Display Name | Hugging Face Repo | Artifact File | Immutable Revision Pin | Exact Size (Bytes) | SHA-256 Checksum | License & Gating | Verified Modalities | Min Runtime | Device Tier & Min Requirements | Audit Status |
|---|---|---|---|---|---|---|---|---|---|---|---|
| `qwen3-0.6b-int4` | Qwen3 0.6B (سبک — INT4، مدل آغازین) | `litert-community/Qwen3-0.6B` | `Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm` | `e6687177e00897731e7716267eebd4eba0dde7c2` | `344,671,744` | `03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856` | Apache 2.0 / Ungated | **Text only** (Vision: **Unsupported**) | `0.19.0+` | **Basic** (`arm64-v8a`, ≥ 3,600 MiB total RAM, ≥ 2,560 MiB available RAM, ≥ 1,000 MiB free storage) | **`VERIFIED_PINNED`** (Direct download enabled; runtime recommendation remains subject to device checks) |
| `qwen3-0.6b-int8` | Qwen3 0.6B (متعادل — INT8) | `litert-community/Qwen3-0.6B` | `Qwen3-0.6B.litertlm` | `e6687177e00897731e7716267eebd4eba0dde7c2` | `613,722,264` (~585 MiB) | `c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108` | Apache 2.0 / Ungated | **Text only** (Vision: **Unsupported**) | `0.18.0+` | **Standard** (`arm64-v8a`, ≥ 3,600 MiB total RAM, ≥ 1,600 MiB available RAM, ≥ 1,500 MiB free storage) | **`VERIFIED_PINNED`** (Full 40-char commit SHA, SHA-256 & exact byte size verified; on-device ARM64 verification still required) |
| `smolvlm2-500m` | SmolVLM2 500M (Vision سبک) | `litert-community/SmolVLM2-500M` | `SmolVLM2-500M.litertlm` | `0243cfa30742de1eb0d43e143199439b32e99260` | `363,085,824` | `7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e` | Apache 2.0 / Ungated | **Text + Vision** (`visionBackend` required) | `0.20.0` | **Standard** (`arm64-v8a`, ≥ 3,600 MiB total RAM, ≥ 2,048 MiB available RAM, ≥ 1,200 MiB free storage) | **`VERIFIED_PINNED`** (Exact revision, SHA-256 & byte size; on-device ARM64 verification still required) |
| `qwen2.5-1.5b-q8` | Qwen2.5 1.5B Instruct (پیشرفته متنی) | `litert-community/Qwen2.5-1.5B-Instruct` | `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` | `60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b` | `1,597,922,856` | `c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e` | Apache 2.0 / Ungated | **Text only** (Vision: **Unsupported**) | `0.18.0+` | **Advanced** (`arm64-v8a`, ≥ 5,400 MiB total RAM, ≥ 2,600 MiB available RAM, ≥ 3,500 MiB free storage) | **`VERIFIED_PINNED`** (Exact revision, SHA-256 & byte size; on-device ARM64 verification still required) |
| `gemma4-e2b-it` | Gemma 4 E2B IT (چندوجهی متن + تصویر) | `litert-community/gemma-4-E2B-it-litert-lm` | `gemma-4-E2B-it.litertlm` | `b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1` | `2,588,147,712` (~2.41 GiB) | `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c` | Apache 2.0 / Ungated | **Text + Vision** (`visionBackend` required) | `0.18.0+` | **Advanced** (`arm64-v8a`, ≥ 8 GB total RAM, ≥ 3.5 GB free RAM, ≥ 5.5 GB free storage) | **`VERIFIED_PINNED`** (On-device ARM64 vision benchmark still required post-build) |

---

## 3. Unsupported & Explicitly Disclosed Limitations

1. **32-bit Android Devices (`armeabi-v7a`, `x86`):** Marked **Unsupported** by `DeviceCapabilityProfiler`; app remains fully usable for all existing Hadafmand features, and Local AI clearly explains hardware incompatibility.
2. **Text-Only Models (`Qwen3-0.6B`, `Qwen2.5-1.5B`):** Never advertise image analysis. Attempting to send an image while a text-only model is active is blocked both in UI and in `VisionProcessor`.
3. **Scanned / Image-Only PDFs:** Not supported in v1 (no OCR engine bundled). Rejected with a clear Persian explanation.
4. **Encrypted PDFs / Password-Protected DOCX:** Rejected cleanly with a clear Persian explanation.
5. **Real-Device Benchmark Status:** Speed (tokens/sec), peak native RSS, and thermal throttling values are **NOT YET MEASURED** because the cloud build environment has no physical ARM64 device or ADB emulator (`[VERIFIED FACT]`). The app must never fabricate speed estimates or promise smooth performance before real measurement.
