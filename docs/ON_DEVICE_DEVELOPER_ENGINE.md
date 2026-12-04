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
2. **Build request policy** — build operations accept only a validated project ID and fixed runner operations. A separate, user-controlled Full Termux Access switch exposes a general Bash tool for users who explicitly want broad automation. The model may provide shell text only while that switch is enabled; executable paths remain fixed, working directories and command size are bounded, and the tool always runs as the Termux app user.
3. **Local toolchain host** — a dedicated Termux runner provides JDK 21, Gradle, Android SDK Build Tools, native ARM64 AAPT2, D8/R8, zipalign, and apksigner. Toolchain versions and downloaded artifacts must be pinned and checksum-verified.
4. **Termux bridge** — MegaAgent communicates with Termux RUN_COMMAND using an explicit component and a one-shot result PendingIntent. Build operations use the fixed audited runner. When Full Termux Access is enabled, a separate suspending Bash tool can execute commands as the Termux user; it does not expose a caller-controlled executable path.
5. **Project transfer** — transfer must avoid Android intent-size limits. Prefer a short-lived authenticated loopback transfer or a user-selected SAF workspace with explicit access. Never put source code or tokens in command-line arguments.
6. **Build approval** — before executing Gradle, show the project name, file list, build configuration, network/dependency behavior, and requested permissions. Gradle build scripts execute code and must be treated as untrusted. No build starts on a model-generated plan alone.
7. **Verification** — require exactly one non-empty APK, verify APK signature, package metadata, ABI metadata where relevant, and SHA-256. A successful Gradle exit code alone is not success.
8. **Delivery** — copy the verified APK into app-owned storage and attach it through the normal conversation attachment path. Do not claim delivery until the attachment exists and can be opened.
9. **Fallback** — if the local toolchain is missing or incompatible, explain the blocker and offer the existing private GitHub Actions builder as an explicit fallback. Never silently upload user source to GitHub.

## Security constraints

Termux RUN_COMMAND is a privileged bridge into the Termux app's user context. Its documented setup requires the Android `com.termux.permission.RUN_COMMAND` permission and `allow-external-apps=true`. The full-shell option deliberately grants the model the ability to execute arbitrary Bash commands as the Termux user, including modifying or deleting Termux files, installing packages, using the network, and controlling processes. Prompt-injection from web pages or project files can therefore cause harmful commands. The option is user-controlled, can be switched off in MegaAgent settings, and must never be enabled silently. The app exposes it through a dedicated critical capability. A bounded local audit log keeps the last 40 command previews, timestamps, working directories, exit codes, and durations; command output is not stored, and common token/password patterns are redacted (but the user should still avoid putting secrets directly in commands). It is not Android root unless the user separately configured root access inside Termux. Executable paths remain fixed; command text and working directory are bounded; output is truncated; commands have a timeout.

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

The existing Developer Engine includes the GitHub Actions snapshot policy/workflow foundation, a closed build-command contract, a RUN_COMMAND transport scaffold, a Full Termux Access setting, an agent-facing cancellable Bash tool, and a bounded local command audit log. The fixed build runner, guided bootstrap/toolchain provisioning, project transfer, build approval UI, APK verification/import, and chat delivery are not implemented yet. The bridge cannot build until the fixed runner is installed and the user has explicitly enabled the required Termux integration. Full shell execution also requires the Android permission and Termux allow-external-apps property.