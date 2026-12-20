# HyperEars for Xiaomi HyperOS

[Download the APK](https://github.com/pixelbrook-lab/HyperEars/releases/latest) · [中文说明](README.md) · [Compatibility](docs/compatibility.md) · [Release signing](docs/release-signing.md)

HyperEars adds third-party Bluetooth headsets to the HyperOS connection popup, Super Island and MiLink device center.
The popup shows separate left, right and case levels when the headset reports them. Compatible headsets also offer noise cancellation,
off and transparency controls. Android handles pairing, calls and audio routing.

This fork is maintained and signed by pixelbrook-lab. It builds on
[silverpoetry/HyperEars 4.1.0](https://github.com/silverpoetry/HyperEars/tree/4b5ab1ae338885933827b7eae2a53928bb3df02e).

## Install

Requires Xiaomi HyperOS on Android 15 or newer, root, and an LSPosed-compatible framework providing API 101 or later.
Pair your headset through Android before enabling the module.

1. Download the APK and matching `.sha256` from this fork. Check the [certificate fingerprint](docs/release-signing.md).
2. Enable the module for `com.android.bluetooth` and `com.milink.service`. Add `com.xiaomi.bluetooth` for native popups, Super Island and headset battery notifications.
3. Reload the affected processes. Bluetooth connections will drop briefly. A full reboot can remove temporary root.
4. Check the Bluetooth and MiLink responses in HyperEars. Choose **仅弹窗** to see the popup inside other apps. Smart mode uses Super Island there.

The package name is `dev.hyperears`. Upstream builds and earlier locally signed builds use different keys.
They cannot be installed alongside this fork or updated in place. Record your settings and scopes before deciding to migrate.
Uninstalling an app deletes its local data. The optional [Windows installer](tools/install-release.ps1) never uninstalls an existing package.

## Changes in this fork

- Adds a compatibility path for older Fast Connect interfaces on early HyperOS 3 builds, including selected Android 16 hosts.
- Checks for recognized lid advertisements from paired devices while the screen is awake and unlocked. Scanning costs power and can be disabled.
  When device identity is uncertain, the popup waits for a connection. Holding the lid open does not repeatedly reopen a dismissed popup.
- Handles a closed-to-open case report from OPPO Enco Free4 while it is still connected.
- Accepts a noise mode selection during the initial handshake on supported devices. The latest choice is kept for up to 25 seconds.
  A selection does not confirm a hardware change.
- Offers an optional [controller bridge](docs/controller-bridge.md), off by default. Controllers must hold Bluetooth Connect permission and share their Android sender identity.

## Verification and limitations

The release was checked with unit tests, Android Lint, APK signature verification and an Android 15 emulator.
The emulator covers the companion app, installation and settings. It cannot exercise HyperOS private interfaces or real earbud radio events.
This release has no new physical-device measurement for lid-to-screen latency, noise control or battery drain.
ROM and Bluetooth extension updates may change compatibility. The [device table](docs/compatibility.md) retains the upstream verification history.

## Build

Use JDK 17 and Android SDK Platform 37.2.

```sh
./gradlew --no-daemon testDebugUnitTest :protocol-test:assembleDebug :system-module:lintRelease :system-module:assembleRelease
```

Without a configured signing key, the release APK is unsigned. See [contributing](CONTRIBUTING.md),
[privacy](PRIVACY.md) and [troubleshooting](docs/troubleshooting.md). Remove device addresses and sensitive identifiers before sharing logs.

## License

[GNU GPL-3.0-only](LICENSE). Credits and third-party licenses are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
All product names and trademarks belong to their respective owners.
