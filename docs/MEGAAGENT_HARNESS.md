# MegaAgent Harness

Status: integrated on the `megaagent/pro-harness-integration` branch; pending Android CI and review.

## Purpose

The harness is MegaAgent's own runtime control layer around the local Bonsai model. The model proposes a next action; the host harness validates, bounds, dispatches and verifies it. A model response is never itself evidence that an action happened.

## Runtime path

1. **Route** — ordinary chat stays on the low-latency direct response path. Action-oriented requests enter the harness.
2. **Build context** — include the bounded current request, recent conversation context, verified skill snippets and the current handler-backed tool catalog.
3. **Decide** — Bonsai must return one strict JSON object: either a final answer or one tool request.
4. **Validate** — reject malformed JSON, extra keys, unknown tool IDs, undeclared capabilities, non-object inputs, invalid schemas and repeated identical calls.
5. **Authorize** — dispatch through the existing host `AgentToolExecutor`; the executor independently checks the registered handler, schema, capability grant, scoped grant and per-action approval.
6. **Execute** — run one tool at a time with bounded output and a timeout. Cancellation propagates. A timeout is recorded as an uncertain failure; the harness does not blindly replay a possibly completed side effect.
7. **Observe** — return the host status, bounded output and any host-minted postcondition evidence to the next model turn.
8. **Verify and finalize** — a final answer is checked against host observations. Missing tools, failed calls, unverified high-impact operations and exhausted budgets fail closed.

## Security boundaries

- The model cannot grant Android permissions or create capability grants.
- The conversational harness only receives read capabilities and local draft creation. It does not expose file writes, installation, publication, deletion, security changes or device settings.
- Those higher-impact operations remain in the durable task workflow: immutable approved plan, plan hash, Room state/revision, per-step persistence, host-side verification and explicit user approval.
- Tool and page content is untrusted data. It cannot expand the tool allowlist or override host policy.
- Skills are reference material only; a skill does not grant permissions.
- Cancellation is not converted into success or a normal tool failure.

## Resource budgets

Default conversational limits:
- up to 8 model calls;
- up to 5 tool steps;
- up to 768 generated tokens per harness call; ordinary chat uses a 1,024-token generation budget;
- bounded request, context, skill and tool-output text;
- 30-second tool timeout (configurable within 1–120 seconds).

No automatic retry follows a tool timeout because the host may not know whether a side effect completed. Read-only retries can be introduced later only with explicit retry classification and tests. The native JNI model call itself is synchronous and is not forcefully interruptible by coroutine timeout; user cancellation is therefore guaranteed at coroutine boundaries, not inside a running native inference call.

## Evaluation and release gates

The JVM suite includes checks for:
- validated tool execution and observation handoff;
- unknown tool and capability rejection;
- duplicate-call prevention;
- no false success after tool failure;
- missing host tool for a requested action;
- host read-back evidence for high/critical operations;
- cancellation propagation;
- ordinary chat without tools;
- strict protocol rejection of extra fields;
- prompt-injection text returned by a tool cannot expand the allowlist;
- tool timeout without blind replay.

The Android CI workflow must pass both `testDebugUnitTest` and `assembleDebug`, and verify that the Bonsai ARM64 native libraries are packaged. A CI APK is not a physical-device test. Release readiness additionally requires a successful install/update test on the target Android device and real-model evaluation with the pinned GGUF.

## Deliberate non-goals for this integration

- No arbitrary shell, root, accessibility bypass or silent Android permission escalation.
- No self-modifying code loaded into the running app.
- No multi-agent swarm by default. Specialist fan-out adds latency and failure modes; it should be reintroduced only when trajectory evaluations show a measurable gain over the single controller.
- No claim that the model is generally intelligent merely because the harness tests pass. Harness reliability and model capability are evaluated separately.

## Next engineering stages

1. Add durable conversation-run trace storage and redacted trace export.
2. Add a representative on-device Bonsai eval dataset and compare pass rates across model/context versions.
3. Add task-specific reconciliation contracts for any future mutating tool.
4. Keep every high-impact tool behind the existing approval and independent verification path.
