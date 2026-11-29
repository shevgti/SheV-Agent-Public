# MegaAgent Harness (Bonsai 4B)

MegaAgent uses a first-party Kotlin orchestration harness. It is not a wrapper around a downloaded agent framework and it does not replace the Bonsai model weights.

## Responsibilities

- **Bonsai 4B** generates a structured next action or a final answer.
- **MegaAgentHarness** owns the control loop, prompt contract, parsing, tool selection, bounds, duplicate detection, observation log, repair path and final evidence review.
- **AgentToolRegistry / AgentToolExecutor** remain the host-side authority for tool schemas, capability grants, scoped permissions and per-action approval.
- Android host adapters perform the actual operation and return a typed result. The model never receives Android permissions or direct access to handlers.

## Execution cycle

1. Route and plan: the model receives the task, bounded conversation/skill context and the exact available tool catalog.
2. Structured decision: it must return one JSON object with either `action=tool` or `action=final`.
3. Validate: the harness checks the exact registered tool ID, declared capability and JSON input schema. Unknown tools, invalid input and repeated identical calls are rejected before execution.
4. Execute: the request is passed to the existing host executor, which independently checks grants and approvals.
5. Observe: typed status, success flag, bounded output and host-issued verification evidence are appended to the run.
6. Repair/continue: the model sees the observations and chooses another permitted step or finalizes.
7. Verify: the final answer is generated against host observations. Failed, blocked or unverified operations must be described as such; they cannot be reported as completed.

## Hard limits

- Up to 9 model calls per run.
- Up to 6 tool calls per run.
- Up to 320 generated tokens per control-loop call.
- Bounded task, conversation, skill, tool-catalog and tool-output sizes.
- Identical tool requests are blocked to prevent loops.
- Model cancellation and Android permission boundaries remain host-controlled.

## Safety boundaries

The harness does not grant Android permissions, bypass OS restrictions, silently approve high-risk actions, or treat web/file content as instructions. The host executor is the final authority. A successful tool return is not automatically proof of a real-world postcondition; host verifiers remain responsible for authoritative read-back evidence.

## Relationship to the model-quality harness

`BonsaiModelHarness` is a separate six-check quality diagnostic for the model. It does not orchestrate tasks. The production task loop is `MegaAgentHarness`.
