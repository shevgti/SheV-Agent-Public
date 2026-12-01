# MegaAgent Harness — Ternary Bonsai 2 4B

MegaAgent uses its own Kotlin orchestration harness over the on-device Ternary Bonsai 2 4B GGUF runtime. The production send path instantiates only MegaAgentHarness. No DeepSeek Harness implementation is registered in the production tool-routing path. BonsaiAgentTeam is a legacy specialist orchestrator, is not instantiated by the production path, and is deprecated. BonsaiModelHarness is a six-check model-quality diagnostic, not a second tool router.

## Tool-call protocol

The preferred model-to-orchestrator contract is one JSON decision:
- Tool: `{"action":"tool","tool_id":"...","capability":"...","input":{}}`
- Final: `{"action":"final","answer":"..."}`

The parser also accepts OpenAI-style `tool_calls[].function` envelopes and Qwen/XML-like `<tool_call>` envelopes, including a missing final `>` in a `</parameter` closing tag. Tool aliases are resolved only against descriptors in the current host allowlist. Common arguments such as `path`, `file_name`, and `cmd` are normalized to the exact registered schema. Every call still passes descriptor, capability, JSON-schema, duplicate-call and host-executor checks.

## Prompt and widgets

MegaAgent is a general-purpose assistant. Widgets are shown, changed, moved or hidden only after a direct user request about widgets. A non-widget task must never trigger a question such as “which widget should I show?”. The response language follows the user's language.

## Core tool surface

The default prompt exposes eight core tools, not the full registry. CLI Hub is included as the discovery entry point; optional specialist tools are loaded only when needed:
- `device.inspect_visible_screen` — reads the visible Accessibility hierarchy and text. This is not a pixel screenshot or OCR image feed.
- `agent.plan_task` — validates and records a bounded 1–8 step plan before multi-step work.
- `device.perform_android_action` — one unified Android action endpoint: tap, swipe, type into the focused field, click visible text, back, home or recents.
- `device.list_workspace_files` — list entries in the user-selected workspace.
- `device.read_workspace_file` — read a file in that selected workspace.
- `device.create_workspace_text_file` — create a new UTF-8 file in that selected workspace and read it back.
- `agent.memory_search` — decrypts and searches all completed user/assistant messages in the local conversation archive, ranks matches by normalized Russian/English word-prefix overlap, and returns a context-sized set of matches. Broad recall requests (for example, “проверь свою память”) return the most recent saved context instead of requiring an exact phrase. It also retrieves up to five relevant verified skills. Conversation turns are persisted automatically; undecryptable rows are skipped.
- `agent.cli_hub` — discover and load optional tools on demand; the full optional registry is not injected into every prompt.

The system prompt prescribes the loop: inspect screen → plan_task → perform one action → inspect screen again and verify. The model must not claim success based only on the action return.

Other tools stay registered behind the CLI Hub and are not injected into every prompt. The previous separate phone action names are consolidated into one action endpoint; browser control is not a second screenshot tool.

## Device and computer boundaries

The Android interaction endpoint uses the user-enabled Accessibility service, not ADB. It supports UI gestures and focused-field text entry subject to Android restrictions and the service being enabled. The current screen inspection returns an Accessibility text/tree snapshot, not an actual bitmap screenshot; image-based visual reasoning needs a separately implemented MediaProjection/screenshot pipeline and model image input.

The selected SAF workspace is the real user-authorized file area and is separate from `MegaAgentSandbox`. The sandbox only confines scratch/test files and does not intercept SAF file reads/writes. Arbitrary host shell, Windows process control, and ADB server commands are not currently implemented in this Android-only app branch. They require a paired desktop companion/ADB bridge with explicit connection and scoped authorization; MegaAgent must report them unavailable rather than pretend to execute them.

## Sandbox

`MegaAgentSandbox` is an app-private scratch area under the application's internal files directory. It supports only `pwd`, `list`, `read_file` and `write_file`. It does not execute arbitrary shell commands or user-supplied code. Paths are canonicalized and confined to the sandbox root. Writes create new files only and read the contents back to verify exact equality. Unit tests cover expected path, write/read-back, traversal rejection and overwrite rejection.

This is filesystem confinement for scratch files, not a process/container security boundary. The parser accepts `shell` as a compatibility alias only for these four sandbox operations; it never starts /bin/sh or executes arbitrary commands. The separate SAF workspace is the user's selected folder and is not described as an execution sandbox.

## Model runtime

The active on-device model is PrismML Ternary Bonsai 2 4B, GGUF Q2_0. Runtime context is configured to 4096 tokens. Per-call generation is bounded by the context and the JNI sampler; the harness requests up to 1536 tokens per control-loop call. A 16,384-token response is not supported by this configured context and must not be claimed.

Sampler values:
- temperature: 1.0
- top_p: 0.95
- top_k: 20
- min_p: 0.05
- repetition_penalty: 1.0

`model_info` returns the active model revision, local file size, configured context, sampler values, CPU threads and runtime acceleration status from the host.

## Diagnostic tools

- `self_heal` performs a small runtime smoke test. If inference throws, it closes and attempts to reload the verified local model. It does not rewrite user files.
- `self_improve` runs the six existing local model-quality checks and reports failures/recommendations. It does not fine-tune weights or rewrite application source.
- `cli_hub` routes only the explicit commands listed above; it is not an unrestricted shell.

## Execution and safety

- MegaAgentHarness owns parsing, routing, bounded execution, observations, repair and final evidence review.
- AgentToolRegistry and AgentToolExecutor remain the host-side authority for schemas, capability grants, Android permissions and approvals.
- High-risk mutations require host read-back evidence.
- Model output and external file/web content are untrusted data.
- The harness never treats a model-written “done” message as proof that an action succeeded.
- Cancellation and host permission boundaries remain enforced.
