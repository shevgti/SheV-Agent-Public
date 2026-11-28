# MegaAgent — Ternary Bonsai 2 9B on Android

## Scope

- Phone build only; target ABI is `arm64-v8a`.
- Model: **Ternary Bonsai 2 9B**, repository `prism-ml/Ternary-Bonsai-2-9B-gguf`.
- Initial model artifact: `Ternary-Bonsai-2-9B-Q2_0.gguf` (about 2.56 GB).
- Initial scope is text inference. The separate vision projector (`mmproj`, about 0.62 GB) is intentionally not downloaded until image input is implemented.
- Bonsai is the only primary language model. The legacy Gemma/LiteRT model is not used or required by the chat.
- Five specialist roles (researcher, planner, engineer, executor, reviewer) share one loaded model/runtime; never load five model copies. Bonsai chat now routes handler-backed tool calls through the same schema validation, host executor, capability grants and policy as the ADK runtime. Each role has a restricted capability allowlist. Verified skills are retrieved from the local library and injected as task context; the starter catalog contains 11 curated playbooks. High-risk actions remain blocked unless a separate explicit-approval flow is provided.

## Why the runtime is a separate component

The current app model store and runtime are LiteRT-LM-specific: its pinned artifact is a `.litertlm` file and `SheVAgentRuntime` constructs `LiteRtLmModel`. Bonsai is GGUF and requires llama.cpp. Renaming a GGUF file or passing it to LiteRT-LM will not work.

The supported installation has two independently verifiable pieces:

1. **Native runtime and app bridge** — ARM64 Android shared libraries built from the pinned PrismML fork and bundled into the APK. The JNI/Kotlin backend loads the GGUF, applies a conservative 2048-token context initially, serializes generation calls across agents, and releases native memory on unload. Token streaming is not yet implemented in the Bonsai JNI bridge.
2. **Model data** — the pinned Hugging Face GGUF model artifact, downloaded into app-private storage with resumable transfer, a verified content digest, and atomic promotion.

The native engine is built in CI, checksum-verified, and bundled in the APK. The user downloads only the multi-gigabyte GGUF model; the app marks it installed only after its size and SHA-256 checks pass. Installation state is recorded before attempting to load the model into RAM, so a memory shortage cannot make a verified download appear missing.

## Native runtime build

Workflow: `.github/workflows/bonsai-android-runtime.yml`.

It builds the PrismML llama.cpp source at immutable commit
`43f31f400c66dd44ce52a044119db77c271fed06` with Android NDK 27.2.12479018,
`arm64-v8a`, Android API 28, shared libraries, KleidiAI enabled, and OpenMP disabled.
The workflow emits a runtime ZIP and SHA-256 file as an Actions artifact and publishes the same files to the durable prerelease tag `bonsai-android-arm64-latest` for in-app installation.

The Android Gradle build downloads the runtime release asset, verifies it against SHA-256 `7319130a139a079e957c2640e244c8ed53bf64d970efd33ddc4133fc75e5f720`, and packages its shared libraries under `lib/arm64-v8a` in the APK. The in-app installer checks that the packaged libraries are present, then downloads the model from an immutable Hugging Face revision and verifies its SHA-256.

## Required app installation UX

- Explicit user action before downloading the GGUF; show size and storage requirements first. The native engine is already in the APK.
- Show model download progress; support cancel/retry and HTTP range resume. Verify the bundled native engine locally.
- Keep partial downloads separate from installed files.
- Verify pinned source revision, expected file length, and SHA-256 before atomic install.
- Store the GGUF in app-private storage; never execute downloaded shell scripts or binaries.
- Verify ABI and required shared libraries before loading the native engine.
- On failure, keep the verified GGUF and report whether download, memory check, native load, or inference failed. Do not require a second language model.
- Check available memory before loading. A 16 GB device specification does not guarantee that a 9B model will fit alongside Android and the app; begin with a small context and expose a clear memory warning.

## Integration and acceptance checklist

- [ ] Runtime ZIP builds reproducibly in CI and has a recorded SHA-256.
- [ ] APK build fetches the pinned runtime ZIP, verifies it, and packages all required ARM64 shared libraries.
- [ ] GGUF model download is pinned to an immutable Hugging Face revision and verified against the repository's LFS SHA-256.
- [ ] JNI bridge loads the model and returns a one-token / short-prompt smoke-test response.
- [ ] Streaming generation, cancellation, unload, and reload are tested.
- [ ] Verify that the main chat has no route or UI gate that requires the legacy LiteRT/Gemma model.
- [x] All five specialist roles share the same backend/model instance sequentially.
- [x] Bonsai chat can request handler-backed tools through the shared registry/executor and CapabilityPolicy; each role has a restricted capability allowlist.
- [x] Verified local skill context is retrieved for the task; 11 curated built-in playbooks are seeded into the local library.
- [ ] Add independent tests for Bonsai JSON tool-call parsing and role-level allowlists.
- [ ] Implement token streaming and an explicit approval UI for high-risk tool actions.
- [ ] Device test on the target POCO confirms load success, memory headroom, thermal behavior, sustained generation speed, tool invocation and subagent synthesis.

## Upstream references

- Model: https://huggingface.co/prism-ml/Ternary-Bonsai-2-9B-gguf
- Runtime fork: https://github.com/PrismML-Eng/llama.cpp
- Runtime commit: https://github.com/PrismML-Eng/llama.cpp/commit/43f31f400c66dd44ce52a044119db77c271fed06
- Android build guidance: https://github.com/ggml-org/llama.cpp/blob/master/docs/android.md
