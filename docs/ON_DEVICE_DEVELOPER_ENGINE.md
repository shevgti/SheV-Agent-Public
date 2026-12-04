# MegaAgent On-Device Developer Engine

## Product requirement

MegaAgent must create a complete Android project, build it on the phone without a PC or mandatory cloud runner, verify the resulting APK, and present it in the chat with Share and Install actions. GitHub Actions remains an optional fallback, not the default execution path.

## Target device

- Android 11+ / ARM64 (first target: POCO F8 Ultra, Android 17).
- Existing F-Droid Termux installation may be used as the first local toolchain host.
- No root or Android reset. Normal operation requires no user-entered shell commands; first activation still requires a one-time Termux `allow-external-apps=true` property change, which is not automated yet.
- Setup must be initiated and guided from MegaAgent; Android/Termux system permission prompts remain under user control.

## Architecture

1. **Project workspace** — model-generated source is stored in a dedicated per-project workspace. Files are path-validated, bounded, and never written over unrelated user files.
2. **Build request policy** — build operations accept only a validated project ID and fixed runner operations. A separate, user-controlled Full Termux Access switch exposes a general Bash tool for users who explicitly want broad automation. The model may provide shell text only while that switch is enabled; executable paths remain fixed, working directories and command size are bounded, and the tool always runs as the Termux app user.
3. **Local toolchain host** — the bundled Termux runner bootstraps OpenJDK 21, Gradle, Android SDK API 37 / Build Tools 37.0.0, Termux Java wrappers for D8/R8 and apksigner, plus native ARM64 AAPT/AAPT2/AIDL/zipalign. Android command-line tools revision 9123335 and the native build-tools release archive are SHA-256 checked before installation. Existing SDK binaries and Gradle configuration are backed up before replacement.
4. **Termux bridge** — MegaAgent communicates with Termux RUN_COMMAND using an explicit component and a one-shot result PendingIntent. Build operations use the fixed audited runner. When Full Termux Access is enabled, a separate suspending Bash tool can execute commands as the Termux user; it does not expose a caller-controlled executable path.
5. **Project transfer** — project ZIPs and APKs move through one-shot HTTP endpoints bound only to 127.0.0.1. Never put source code or long-lived credentials in command-line arguments. The one-time transfer token is random, short-lived, and scoped to a single local transfer.
6. **Build approval** — Full Termux Access is currently a global user-controlled grant; a separate per-project build review/approval UI is still pending. Gradle build scripts execute code as the Termux user and must be treated as untrusted. The agent should only build a project when the user explicitly requested that build. The existing chat Stop action cancels the active Gradle process through the runner's cancel operation.
7. **Verification** — require exactly one non-empty APK, verify APK signature, package metadata, ABI metadata where relevant, and SHA-256. A successful Gradle exit code alone is not success.
8. **Delivery** — copy the verified APK into app-owned storage and show an artifact card in chat with Share and Install actions. Do not claim delivery until the artifact exists and can be opened.
9. **Fallback** — if the local toolchain is missing or incompatible, explain the blocker and offer the existing private GitHub Actions builder as an explicit fallback. Never silently upload user source to GitHub.

## Security constraints

Termux RUN_COMMAND is a privileged bridge into the Termux app's user context. Its documented setup requires the Android `com.termux.permission.RUN_COMMAND` permission and `allow-external-apps=true`. The full-shell option deliberately grants the model the ability to execute arbitrary Bash commands as the Termux user, including modifying or deleting Termux files, installing packages, using the network, and controlling processes. Prompt-injection from web pages or project files can therefore cause harmful commands. The option is user-controlled, can be switched off in MegaAgent settings, and must never be enabled silently. The app exposes it through a dedicated critical capability. A bounded local audit log keeps the last 40 command previews, timestamps, working directories, exit codes, and durations; command output is not stored, and common token/password patterns are redacted (but the user should still avoid putting secrets directly in commands). It is not Android root unless the user separately configured root access inside Termux. Executable paths remain fixed; command text and working directory are bounded; output is truncated; commands have a timeout.

The RUN_COMMAND result callback is delivered through a PendingIntent. Use a unique one-shot request code per invocation, enforce bounded output, and handle missing/late callbacks and Termux-not-installed/version-too-old states.

The local builder must not receive ChatGPT credentials, GitHub tokens, signing secrets, or access to unrelated app data. Debug signing keys are generated and retained only in the build environment. Release signing requires a separate explicit user-controlled flow.

## Bootstrap implementation

The APK now bundles `android/app/src/main/assets/megaagent-build`. The runner supports `doctor`, `bootstrap`, `build <project-id>`, and `cancel <project-id>`. `agent.termux_setup` installs the runner, checks the environment, or performs bootstrap; bootstrap uses Termux packages plus the official Google command-line tools archive and the pinned ARM64 build-tools archive from `amirghm/android-sdk-tools-arm64` release `v0.1.0` (SHA-256 `9b4c329c425ee88d50c20631e4f8ff57e6d6512dc09fa6bd61076a003f1ef53b`). The archive's third-party notices are copied locally; its source bundle and build recipe remain available from the upstream repository. This ARM64 archive is a first release tested on one ARM64 phone/PRoot setup, not yet validated on the POCO F8 Ultra. The bootstrap has not yet been executed on the user's device.

The runner expects projects at `~/megaagent-projects/<project-id>` and writes verified APKs to `~/megaagent-builds/<project-id>/app-debug.apk`. Android-side transfer is now implemented: MegaAgent validates the private `filesDir/megaagent-sandbox/projects/<project-id>` tree, enforces file/count/size/path/symlink/secret checks, zips only approved UTF-8 text files, and serves the archive over a one-shot token-authenticated 127.0.0.1 HTTP endpoint. After Gradle and `apksigner` verification, Termux POSTs the APK back over a separate one-shot loopback endpoint; MegaAgent checks the returned SHA-256 against the builder output and parses Android package metadata. The APK is saved under app-private `filesDir/megaagent-artifacts/<project-id>/app-debug.apk` and the chat shows Share APK / Install buttons through FileProvider.

## Implementation gates

- [x] Define and unit-test the fixed build request contract.
- [x] Implement Termux presence/permission diagnostics and runner toolchain doctor checks (device validation pending).
- [x] Implement the narrow RUN_COMMAND bridge and one-shot result receiver.
- [x] Add a fixed Termux runner with pinned SDK/tool downloads, SHA-256 verification, native ARM64 build-tools installation, backups, diagnostics, and Gradle build/signature checks (device execution still pending).
- [x] Implement bounded project export/transfer over authenticated loopback and APK return with SHA-256 comparison.
- [ ] Implement per-project build review/approval UI. Chat Stop already sends a cancellation request to the active Gradle runner.
- [x] Implement APK signature verification in Termux, SHA-256 comparison on import, package metadata parsing, and chat Share/Install actions (device validation pending).
- [ ] Add end-to-end tests for success, failure, timeout, cancellation, missing Termux, and malformed APK.
- [ ] Validate on the POCO F8 Ultra. CI alone is not device validation.

## Current status

The existing Developer Engine includes the GitHub Actions snapshot policy/workflow foundation, a closed build-command contract, a RUN_COMMAND transport, a Full Termux Access setting, an agent-facing bounded Bash tool with timeout, a bounded local command audit log, a bundled runner, pinned toolchain bootstrap, validated project transfer, APK return, SHA-256 comparison, package metadata parsing, and chat Share/Install actions. None of the Termux bootstrap/build/transfer path has yet been executed on the user's phone. The current Full Termux Access preference defaults to enabled in this branch because the user explicitly requested broad Termux access; the user can turn it off at any time in MegaAgent settings. Full execution requires the Android permission and the Termux allow-external-apps property.