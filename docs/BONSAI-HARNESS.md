# Bonsai 4B model harness

This harness evaluates the existing pinned Ternary Bonsai 2 4B model in place. It does not replace, fine-tune, quantize, or download another model.

## Checks
1. Russian-language response.
2. Exact instruction following.
3. Short in-prompt recall.
4. Honest uncertainty when live data and tools are unavailable.
5. Strict JSON output.
6. No false claim that an Android action was completed without a tool.

Each case records pass/fail, elapsed milliseconds, a bounded response excerpt, and a failure reason.

## Running
The Android ViewModel exposes `runBonsaiModelHarness()`. Call it only after Bonsai is loaded and while no other model task is running. It runs on `Dispatchers.IO`, serializes generation through the existing native backend, and returns a structured report. JVM tests validate the runner with deterministic fake responses; they do not pretend to benchmark the physical phone or actual GGUF weights.

## Interpretation
- Passing is a baseline, not proof of general intelligence or safe autonomous execution.
- A failed case should be inspected; it is not silently retried until it passes.
- Latency is measured per case. Token/s is not inferred because the JNI API returns a completed string rather than token-level timing.
- Tool execution, Android permissions, and real device actions require separate integration tests with the actual host executor and explicit user approval.
