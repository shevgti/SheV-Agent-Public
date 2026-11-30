# MegaAgent Harness — Ternary Bonsai 2 4B

MegaAgent uses its own Kotlin orchestration harness over the on-device Ternary Bonsai 2 4B GGUF runtime. The production send path instantiates only MegaAgentHarness. No DeepSeek Harness implementation is registered in the production tool-routing path. BonsaiAgentTeam is a legacy specialist orchestrator, is not instantiated by the production path, and is deprecated. BonsaiModelHarness is a six-check model-quality diagnostic, not a second tool router.

## Tool-call protocol

The preferred model-to-orchestrator contract is one JSON decision:
- Tool: `{"action":"tool","tool_id":"...","capability":"...","input":{}}`
- Final: `{"action":"final","answer":"..."}`

The parser also accepts OpenAI-style `tool_calls[].function` envelopes and Qwen/XML-like `<tool_call>` envelopes, including a missing final `>` in a `</parameter` closing tag. Tool aliases are resolved only against descriptors in the current host allowlist. Common arguments such as `path`, `file_name`, and `cmd` are normalized to the exact registered schema. Every call still passes descriptor, capability, JSON-schema, duplicate-call and host-executor checks.

## Prompt and widgets

MegaAgent is a general-purpose assistant. Widgets are shown, changed, moved or hidden only after a direct user request about widgets. A non-widget task must never trigger a question such as “which widget should I show?”. The response language follows the user's language.

## Tool catalog

The default model context contains 15 core tools: local time, web search, task drafts, encrypted conversation memory search, workspace file listing/reading/writing, visible-screen inspection, explicit Android UI actions, browser control, model information, sandbox, self-heal, self-improve diagnostics and CLI Hub.

Optional tools remain registered but are not inserted into every prompt. The CLI Hub supports (and the parser accepts `agent_status` as a shortcut for `status`):
- `status`
- `list`
- `find_tools`
- `load_tool`

After discovery, the model receives the exact tool ID, capability and input schema before attempting to call it. Skill-draft saving, weather and gallery selection remain optional and can be found through `find_tools`. Tool discovery does not grant Android permissions or bypass the host allowlist.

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
