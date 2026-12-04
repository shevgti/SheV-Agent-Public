# MegaAgent On-Device Developer Engine

## Product requirement

MegaAgent must create a complete Android project, build it on the phone without a PC or mandatory cloud runner, verify the resulting APK, and attach the APK to the conversation. GitHub Actions remains an optional fallback, not the default execution path.

## Target device

- Android 11+ / ARM64 (first target: POCO F8 Ultra, Android 17).
- Existing F-Droid Termux installation may be used as the first local toolchain host.
- No root, no Android reset, no user-entered shell commands.
- Setup must be initiated and guided from MegaAgent; Android/Termux system permission prompts remain under user control.

## Architecture

1. **Project workspace** — model-generated source is stored in a dedicated per-project workspace. Files are path-validated, bounded, and never written over unrelated user files.
2. **Build request policy** — only a validated project ID and a fixed set of operations are accepted. Model-provided shell commands, executable paths, Gradle task strings, and environment variables are never forwarded to the host.
3. **Local toolchain host** — a dedicated Termux runner provides JDK 21, Gradle, Android SDK Build Tools, native ARM64 AAPT2, D8/R8, zipalign, and apksigner. Toolchain versions and downloaded artifacts must be pinned and checksum-verified.
4. **Narrow bridge** — MegaAgent communicates with Termux RUN_COMMAND using an explicit component, a fixed runner path, bounded arguments, and a one-shot result PendingIntent. The bridge exposes only `doctor`, `build <project-id>`, and `cancel <build-id>`; it is not a general shell tool.
5. **Project transfer** — transfer must avoid Android intent-size limits and must not require broad filesystem access. Prefer a short-lived authenticated loopback transfer or a user-selected SAF workspace with explicit access. Never put source code or tokens in command-line arguments.
6. **Build approval** — before executing Gradle, show the project name, file list, build configuration, network/dependency behavior, and requested permissions. Gradle build scripts execute code and must be treated as untrusted. No build starts on a model-generated plan alone.
7. **Verification** — require exactly one non-empty APK, verify APK signature, package metadata, ABI metadata where relevant, and SHA-256. A successful Gradle exit code alone is not success.
8. **Delivery** — copy the verified APK into app-owned storage and attach it through the normal conversation attachment path. Do not claim delivery until the attachment exists and can be opened.
9. **Fallback** — if the local toolchain is missing or incompatible, explain the blocker and offer the existing private GitHub Actions builder as an explicit fallback. Never silently upload user source to GitHub.

## Security constraints

Termux RUN_COMMAND is a privileged bridge into the Termux app's user context. Its documented setup requires the Android `com.termux.permission.RUN_COMMAND` permission and `allow-external-apps=true`. That setting must be explained and enabled only with the user's explicit consent. The app must never accept arbitrary executable paths or shell text from the model. The bridge must use a fixed, audited runner and must not return unrelated Termux session output.

The RUN_COMMAND result callback is delivered through a PendingIntent. Use a unique one-shot request code per invocation, enforce bounded output, and handle missing/late callbacks and Termux-not-installed/version-too-old states.

The local builder must not receive ChatGPT credentials, GitHub tokens, signing secrets, or access to unrelated app data. Debug signing keys are generated and retained only in the build environment. Release signing requires a separate explicit user-controlled flow.

## Implementation gates

- [ ] Define and unit-test the fixed build request contract.
- [ ] Implement Termux package/version/permission diagnostics.
- [ ] Implement the narrow RUN_COMMAND bridge and one-shot result receiver.
- [ ] Implement guided Termux bootstrap and pinned toolchain verification.
- [ ] Implement bounded project export/transfer and workspace cleanup.
- [ ] Implement build approval UI and cancellation.
- [ ] Implement APK verification, import, and chat attachment.
- [ ] Add end-to-end tests for success, failure, timeout, cancellation, missing Termux, and malformed APK.
- [ ] Validate on the POCO F8 Ultra. CI alone is not device validation.

## Current status

The existing Developer Engine includes the GitHub Actions snapshot policy/workflow foundation plus an initial closed Termux command contract and RUN_COMMAND transport scaffold. The Termux runner, guided bootstrap/toolchain provisioning, project transfer, build approval UI, APK verification/import, and chat delivery are not implemented yet. The bridge cannot build until the fixed runner is installed and the user has explicitly enabled the required Termux integration.