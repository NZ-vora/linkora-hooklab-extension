# HookLab for Linkora

A community Linkora Contract v2 extension by **NZ-vora** that provides a **localhost HTTP capture proxy**, **standalone webhook sink (`/_hook/*`)**, **headers/JSON inspector**, and **API request replayer** in its own isolated Android APK.

## Features

- **Linkora Contract v2 Discovery (`top.linkora.extension.v2.BIND`):**
  - Provider ID: `community.nzvora.hooklab`
  - Android Package: `dev.nzvora.linkora.extension.hooklab`
  - Provides: `http.inspect.capture.v1`, `webhook.replay.v1`
  - Requires: `runtime.http.execute.v1`
  - Explicit UI entry point: `dev.nzvora.linkora.extension.hooklab.OPEN`
- **Local Capture Proxy (`ProxyCaptureService`):** User-started foreground service binding `127.0.0.1:8890` (configurable `8890`/`8891`/`8892`) forwarding traffic to the Linkora project's `localPort`, or capturing directly in **Webhook Sink** mode (`/_hook/*` -> `202 Accepted`).
- **On-Disk Secret Redaction:** By default (`Redact Secrets Before Storage = ON`), sensitive headers (`Authorization`, `Cookie`, `Set-Cookie`, `X-API-Key`, webhook signatures), sensitive JSON/form fields, and query tokens are scrubbed **before** writing `hooklab_captures.json`.
- **Inspector & Export:** Pretty-prints JSON bodies (64 KiB preview cap, 200-entry ring buffer) and exports shell-escaped `cURL` commands.
- **API Replay Workbench:** Edit method, path, headers JSON, and request body, then replay straight to `127.0.0.1:<localPort>`.

## Security & Trust Boundaries

- **AIDL Host Verification:** [`LinkoraHostVerifier`](app/src/main/java/dev/nzvora/linkora/extension/hooklab/LinkoraHostVerifier.kt) checks caller UID, package, and host signing certificate (`linkora_host_signer_sha256` in release builds) on every `ILinkoraExtension` Binder call.
- **Localhost Proxy Trust Boundary & Per-Install Token:** Android's loopback interface (`127.0.0.1`) is shared across apps on the device and is not covered by Binder UID/signer checks. To prevent arbitrary local apps from injecting captures or triggering requests against the active Linkora project, HookLab generates a per-install random token (`X-HookLab-Token` header or `?token=` query parameter) and **enforces it by default (`Require Proxy Auth Token = ON`)**, rejecting unauthenticated requests with `401 Unauthorized`. You can copy, rotate, or explicitly disable this token inside HookLab if a local client cannot attach it.
- **Bounded Body Handling:** Requests exceeding `256 KiB` (`Content-Length` or `Transfer-Encoding: chunked`) are rejected immediately with `413 Payload Too Large` before reading the payload, preventing worker pool starvation.
- **Cleartext Policy:** Network security config blocks cleartext traffic to external hosts while permitting `127.0.0.1`/`localhost` loopback inspection.

## Build & Test

Requirements: JDK 17 and Android SDK 37 (`targetSdk = 36`, `minSdk = 26`).

```bash
./gradlew :contract:testDebugUnitTest :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Install and launch on a connected device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell monkey -p dev.nzvora.linkora.extension.hooklab -c android.intent.category.LAUNCHER 1
```

## Release Signing

Keep your keystore outside Git and provide signing variables at build time:

```bash
export HOOKLAB_RELEASE_KEYSTORE="/path/to/nzvora-hooklab-release.jks"
export HOOKLAB_RELEASE_KEYSTORE_PASSWORD="..."
export HOOKLAB_RELEASE_KEY_ALIAS="nzvora-hooklab"
export HOOKLAB_RELEASE_KEY_PASSWORD="..."
./gradlew :contract:testDebugUnitTest :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```

Licensed under the [MIT License](LICENSE).
