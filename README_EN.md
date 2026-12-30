# HyperEars for Xiaomi HyperOS

[Download the APK](https://github.com/pixelbrook-lab/HyperEars/releases/latest) · [中文说明](README.md) · [Compatibility](docs/compatibility.md) · [Release signing](docs/release-signing.md)

HyperEars adds third-party Bluetooth headsets to the HyperOS connection popup, Super Island and MiLink device center.
The popup shows separate left, right and case levels when the headset reports them. Compatible headsets also offer noise cancellation,
off and transparency controls. Android handles pairing, calls and audio routing.

This fork is maintained and signed by pixelbrook-lab. It builds on
[silverpoetry/HyperEars 5.200.0](https://github.com/silverpoetry/HyperEars/tree/v5.200.0).

## What changed in 5.200.0-custom.7

Choose a finish for each headset from the dashboard. Compatible popups, Super Island and MiLink use [shared artwork](docs/headset-artwork.md).
The [model directory](docs/models.md) lists capabilities, evidence and contributor credits. GitHub avatars are off by default.
Connection prompts now check the selected headset. A reconnect invalidates old data, vendor handoff cancels pending writes and local edits survive failed framework synchronization.

This fork checks its own stable releases. Download preview builds from [Releases](https://github.com/pixelbrook-lab/HyperEars/releases).
You can update custom.5 and custom.6 in place. Check Bluetooth permission, autostart and module scopes after updating.

## Install

Requires Xiaomi HyperOS on Android 15 or newer, root, and an LSPosed-compatible framework providing API 101 or later.
Pair your headset through Android before enabling the module.

1. Download the APK and matching `.sha256` from this fork. Check the [certificate fingerprint](docs/release-signing.md).
2. Enable the module for `com.android.bluetooth` and `com.milink.service`. Add `com.xiaomi.bluetooth` for native popups, Super Island and headset battery notifications.
3. Reload the affected processes. Bluetooth connections will drop briefly. A full reboot can remove temporary root.
4. Check the Bluetooth and MiLink responses in HyperEars. Choose **Popup only** to see the popup inside other apps. Smart mode uses Super Island there.

The package name is `dev.hyperears`. Upstream builds and earlier locally signed builds use different keys.
They cannot be installed alongside this fork or updated in place. Record your settings and scopes before deciding to migrate.
Uninstalling an app deletes its local data. The optional [Windows installer](tools/install-release.ps1) never uninstalls an existing package.

## Changes in this fork

- Adds a compatibility path for older Fast Connect interfaces on early HyperOS 3 builds, including selected Android 16 hosts.
- Checks for recognized lid advertisements from paired devices while the screen is awake and unlocked. Scanning costs power and can be disabled.
  When device identity is uncertain, the popup waits for a connection. Holding the lid open does not repeatedly reopen a dismissed popup.
- Detects a case reopening while one Enco Free4 earbud is worn and the other remains in the case. A burst of nearby advertisements can also trigger a provisional window when the exact paired address matches after a quiet interval.
- Accepts a noise mode selection during the initial handshake on supported devices. The latest choice is kept for up to 25 seconds.
  Free4 waits for a wear report before sending the command. An ellipsis means the choice is pending confirmation.
- Offers an optional [controller bridge](docs/controller-bridge.md), off by default. Controllers must hold Bluetooth Connect permission and share their Android sender identity.

## Verification and limitations

[On-device checks for custom.7](docs/free4-custom7-verification.md) used a Xiaomi 17 Pro running early HyperOS 3 and OPPO Enco Free4.
The case popup reopened with either earbud worn. An ANC selection made in the case took effect after insertion.
The headset also confirmed transparency. We checked the legacy popup animation, separate battery levels and a manual Super Island preview.
The observed reconnects used classic Bluetooth callbacks. Earlier BLE prompts and long-term power consumption still need separate testing.
ROM and Bluetooth extension updates may change compatibility. The [device table](docs/compatibility.md) retains the upstream verification history.

## Build

Use JDK 21 and Android SDK Platform 37.2.

```sh
./gradlew --no-daemon testDebugUnitTest :protocol-test:assembleDebug :system-module:lintRelease :system-module:assembleRelease
```

Without a configured signing key, the release APK is unsigned. See [contributing](CONTRIBUTING.md),
[privacy](PRIVACY.md) and [troubleshooting](docs/troubleshooting.md). Remove device addresses and sensitive identifiers before sharing logs.

## License

[GNU GPL-3.0-only](LICENSE). Credits and third-party licenses are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
All product names and trademarks belong to their respective owners.
