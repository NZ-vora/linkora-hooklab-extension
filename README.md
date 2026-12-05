# Linkora Extension Starter

A minimal Android starter for an independently installed Linkora extension. Extensions may add substantial features such as Minecraft management, clustering, monitoring, control panels, integrations, or custom services. They are not limited to a fixed category list.

This sample demonstrates:

- discovery through `top.linkora.extension.v2.BIND` without a package allowlist;
- extension execution in its own APK and Android UID;
- opaque provided and required capabilities;
- requesting a compatible runtime through the Linkora host broker without naming or bundling that runtime;
- caller package and signing-certificate checks.

> [!WARNING]
> Contract v2 is a preview. Linkora can discover this provider today, and runtime interaction has passed the isolated QA POC, but the production extension SDK is not frozen. Expect changes before publishing sensitive or long-lived features.

## Marketplace listing

This repository is a development starter, not the Marketplace catalog. Keep
your source and releases here, then submit the module manifest to the public
[Linkora Module Registry](https://github.com/x1n-Q/linkora-module-registry).
After the registry pull request is approved and merged, Linkora Marketplace
will list the module as Community without requiring a Linkora Mobile code
change. The Community warning remains visible to users.
Add the optional `iconUrl` from `catalog-entry.example.json` to show your own
square PNG, JPEG, or WebP logo in Marketplace and on the installed-module shelf.
Host it at a stable HTTPS URL in your source repository.

## Quick start

Requirements: JDK 17 and Android SDK 37.

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell monkey -p dev.example.linkora.extension.sample \
  -c android.intent.category.LAUNCHER 1
```

Open Linkora Marketplace, then check **Installed**. This sample provides `sample.runtime-client` and requires `sample.http.execute`, which the host can resolve to the runtime starter without either package knowing the other's package name.

Before distributing a fork, read [DEVELOPMENT.md](DEVELOPMENT.md) and change every `dev.example` or `community.sample` identity.

## Repository layout

- `app/`: independently installed sample extension APK.
- `contract/`: small preview Android transport contract vendored for reproducible builds.
- `catalog-entry.example.json`: unpublished Marketplace listing template.

Third-party UI remains inside the extension APK. Do not ask Linkora Core to load extension DEX, Compose, native libraries, or arbitrary web content into its process.

Licensed under the [MIT License](LICENSE).

