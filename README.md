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
- **Inspector & Secret Masking:** Pretty-prints JSON bodies (64 KiB preview cap, 200-entry ring buffer), masks sensitive headers (`Authorization`, `Cookie`, `Stripe-Signature`, etc.) by default, and exports `cURL` commands.
- **API Replay Workbench:** Edit method, path, headers JSON, and request body, then replay straight to `127.0.0.1:<localPort>`.
- **Security Boundaries:**
  - Caller UID, package, and host signing certificate checks via `LinkoraHostVerifier` on every AIDL transaction.
  - Network security config blocks cleartext traffic to external hosts while permitting `127.0.0.1`/`localhost` loopback inspection.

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
