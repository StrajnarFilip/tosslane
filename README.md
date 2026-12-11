# TossLane

TossLane shares files and clipboard items between two nearby devices. [Download TossLane 0.0.1](https://github.com/StrajnarFilip/tosslane/releases/tag/v0.0.1) for Android, Windows, Debian or Fedora, or [open the offline web app](https://strajnarfilip.github.io/). This first release is intended for early testing. The JVM transfer path works between separate processes, across an isolated Debian/Fedora network and with Android over forwarded TCP. A physical Android 17 phone and Fedora 45 exchanged files over Bluetooth LE with phone Wi-Fi off. Reconnecting from Fedora was unreliable. Read [verification and limitations](docs/verification.md) before relying on a specific pairing.

## Exchange something

1. Open TossLane on the receiving device and leave it unlocked. Check the six-digit number and visibility. The ten-minute setting temporarily enables nearby offers.
2. On Android, share a file to TossLane. On desktop, drop files or folders into the window or use **Send**. Select **Preview clipboard** to read it deliberately.
3. Tap supported Android devices together or choose the device number. To pair visually, display **Show QR** on the receiver and scan it on the sender. A desktop can read a QR image. Treat a code as a secret. It expires in two minutes and a new code supersedes it.
4. With no usable common network, try the nearby list. On compatible devices the app can use Bluetooth or Android Wi-Fi Aware. Another option is **Create a temporary network** on the receiver and scan its new QR code on the sender. Joining may interrupt Wi-Fi and requires OS consent. For an Android Wi-Fi Direct group, prefer DIRECT in Advanced before creating the network.
5. The receiver can change the destination and turn off **Remember device** before accepting. Previously approved file senders can be set to ask every time. Clipboard items always require an explicit Copy or Save. Received files are never opened by the app.

Desktop shortcuts are Ctrl+O for files, Ctrl+H for history and Ctrl+V for a clipboard preview from Home. Use the three-dot menu to manage trust, clear history and change advanced settings. Login startup is off initially. When a tray is available, closing the window keeps the app running. Use Quit in the tray to stop it.

On interruptions keep the original files. Reopen both apps, release any receiver-side pause, then resume the outgoing entry. A changed source needs **Start over**. This version restarts the entire selection. Cancel on both sides if the other device is offline and cannot receive cancellation.

## Web app

Open [TossLane](https://strajnarfilip.github.io/) once while online. Wait for **Available offline**. Install it from the browser menu or add it to the home screen where supported. **Refresh offline app** checks for a new release and downloads the application files again. An incomplete download leaves the previous offline copy available. Browser storage eviction or clearing site data requires another online visit.

- **Installed app and browser** — Select content on the sender. Press **Pair browser** in the installed app, then **Scan code** in the browser. Allow local network access if prompted. Use the same private network or a hotspot. A QR image also works. Keep the pairing code private. Only share a sender's QR with the intended recipient. Scanning it authorizes access to the selection.
- **Two browsers** — Choose **Show code** on one, scan it on the second and scan the second device's reply on the first. Private pairing messages can be pasted instead. This uses local WebRTC without a signaling server, STUN or TURN.
- **Android and Web Bluetooth** — With Nearby devices permission and BLE enabled in the installed Android app, the browser can offer Bluetooth after scanning the code. Choose the advertised device in a compatible browser. This experimental link is limited to 32 KiB and requires a working Android GATT peripheral. It is separate from the native BLE transfer path.
- **Receiving** — Review the offer and accept. The web app verifies the content before presenting Save or Copy. Multi-file selections and folders download as a ZIP. The browser's download settings control the destination. Do this before closing the page. Clipboard API support varies. Use Text to paste manually if access is denied.

An ordinary website cannot broadcast the app's mDNS or BLE advertisement. The six digits identify a screen and do not authenticate it. Devices running older word-based native builds need an update. Browser connections to installed apps are one-time sessions. They use a private QR code, encrypted messages and explicit approval, with no saved trust, passwords, plaintext mode or cross-restart resume. Keep both screens open. The web selection limit is 256 MiB and 4,096 entries. Directory pickers can omit empty directories. Browser clipboard access may omit local file references. Select those files explicitly. Sending an offer or choosing Copy is always a user action.

### Run and verify the web app

The static source in `pwa/` is the root of [the Pages site](https://github.com/StrajnarFilip/StrajnarFilip.github.io). The original homepage is recoverable in that repository's Git history. The application repository and the deployment repository are separate. Publish only the contents of `pwa/`, including `.nojekyll`, to the site's `master` branch after rebuilding the asset list. The native browser listener permits the published origin and HTTP development origins on localhost or 127.0.0.1 with an explicit port.

```sh
tools/web-build.py
python3 -m http.server 8712 --bind 127.0.0.1 --directory pwa
# In another terminal, with JDK 25 and Node.js 24
./gradlew -PdesktopOnly :desktop:installDist
npm install --prefix build/browser-tests playwright@1.62.1
build/browser-tests/node_modules/.bin/playwright install chromium
NODE_PATH="$PWD/build/browser-tests/node_modules" WEB_URL=http://127.0.0.1:8712/ node tools/web-test.cjs
```

Set `CHROME` to an existing compatible executable to skip the browser download. The test runner uses temporary browser profiles and a generated file. It grants local-network permission only in those test profiles. Pinned local browser libraries are jsQR 1.4.0, qrcode-generator 1.4.4, js-sha256 0.11.1, fflate 0.8.2 and DOMPurify 3.3.1. Licenses are in `pwa/vendor/`. There are no CDN or analytics dependencies.

## Requirements and build

- JDK 25 x64 with jlink. The tested toolchain was Temurin 25.0.3+9, Gradle 9.9.0, Kotlin 2.4.21, Compose Multiplatform 1.13.0 and AGP 9.4.1. The wrapper verifies its distribution checksum. Use an installed JDK for JAVA_HOME.
- Android SDK platform 37.0 and build tools 37.0.0. Target 37, minimum 26. Set ANDROID_HOME. Android 17 requires [local network access](https://developer.android.com/privacy-and-security/local-network-permission). Older versions can require location for nearby radio discovery. Android 10+ is needed for the implemented Wi-Fi Aware, automatic network joining and LE L2CAP paths. NFC reader/HCE, Wi-Fi P2P, Aware, Bluetooth and cameras are optional.
- Windows 10+ x64. The optional WinRT helper targets SDK 19041 with 17763 as its minimum. Test older Windows builds before deploying. Linux x86-64 packages target Debian 12+ and Fedora 44+. See the [Compose compatibility table](https://kotlinlang.org/docs/multiplatform/compose-compatibility-and-versioning.html). A graphical Linux session needs X11 or XWayland and fonts. The CLI can run headless.
- First builds download dependencies. The installed applications need no account, service or update endpoint. For a desktop-only Gradle invocation add `-PdesktopOnly` to omit the Android app module.

```sh
./gradlew :core:jvmTest :desktop:test :desktop:installDist :android:assembleDebug
./gradlew -PdesktopOnly :desktop:run
tools/tosslane
tools/smoke
# Linux Bluetooth framing tests without a radio
tools/test-linux-radio.py
# Optional local coturn integration with an ephemeral test credential
tools/test-turn
```

The APK is under `android/build/outputs/apk/debug/`. Android Studio can run the android application module. The desktop distribution under `desktop/build/install/tosslane/lib` is launched by `tools/tosslane` for development.

## Packages

The [GitHub release](https://github.com/StrajnarFilip/tosslane/releases/tag/v0.0.1) includes a release-signed Android APK, a Windows x64 installer, Linux x86-64 packages and SHA-256 checksums. See [signing and certificate details](docs/signing.md). The Android debug and release signing identities differ. Back up any app-private files before switching builds. The desktop installers are unsigned.

The scripts assemble installable packages in `dist/`. Build products, local SDKs, signing material and user data are excluded from Git. Rebuilding from pinned inputs is supported. Archive timestamps, generated installers and debug signatures can differ.

| Platform | Build on host | Install and run | Uninstall |
| --- | --- | --- | --- |
| Android | `./gradlew :android:assembleRelease` and [sign the APK](docs/signing.md) | `adb install -r dist/TossLane-0.0.1.apk`, then `adb shell am start -n app.tosslane/lane.MainActivity` | `adb uninstall app.tosslane` |
| Debian | On x64 Linux run `tools/linux-packages` | `sudo apt install ./dist/tosslane_0.0.1_amd64.deb`, then `tosslane` | `sudo apt remove tosslane` |
| Fedora | Same Linux command | `sudo dnf install ./dist/tosslane-0.0.1-1.x86_64.rpm`, then `tosslane` | `sudo dnf remove tosslane` |
| Windows | On Windows run `./tools/windows-package.ps1` with PowerShell, Inno Setup 6, JDK 25 and .NET SDK 10.0.405 | Run `TossLane-0.0.1-x64.exe`, then launch TossLane from Start | Use Installed apps → TossLane → Uninstall |

The Linux script needs Bash, Python 3, curl, tar, sha256sum and jlink. It verifies a pinned nFPM download. Both packages include a Java runtime, the desktop libraries, a launcher, a desktop entry and Thunar Send To integration. For Bluetooth install BlueZ, Python 3 D-Bus and the GLib bindings, including recommended packages. BLE file transfer on Linux also needs an adapter with LE credit-based channels and system Python 3.14+ for [LE socket addressing](https://docs.python.org/3.15/library/socket.html#socket-families). On older Python versions the helper can still discover BLE advertisements and use RFCOMM where available. NetworkManager with nmcli is used for temporary Wi-Fi. The installer does not change firewall policy. Permit the application on the intended private network, including multicast DNS and the application listener, if discovery or transfers are blocked.

The alternate Linux cross-build is `tools/windows-cross`. It needs the same JDK, .NET SDK 10.0.405, curl, unzip, Python 3 and makensis with its Unicode stubs and includes. It verifies the Windows Temurin JRE and WebRTC JNI jar checksums, publishes a self-contained win-x64 helper and embeds them using NSIS. The installer bootstrap is a 32-bit Windows executable that checks for x64 and launches a 64-bit JVM. The Windows-host workflow uses jpackage and Inno Setup instead. The builds share code and have separate packaging paths.

Uninstalling desktop packages leaves user files, settings and pending state in place. Android removes app-private files on uninstall, including app-specific Downloads on API 26–28. Use a shared destination before uninstalling Android. The default on API 29+ is Downloads/TossLane through MediaStore. A Storage Access Framework directory can be selected instead.

## Headless CLI

```sh
tosslane discover
tosslane receive
tosslane receive --once --qr /path/to/new-private-code.png
tosslane web /path/to/private/fresh.png
tosslane web /path/to/private/another.png ./report.pdf
tosslane send 042761 ./report.pdf ./photos
tosslane send 042761 --password ./archive.zip
tosslane list
tosslane resume TRANSFER_ID
tosslane cancel TRANSFER_ID
```

Use the six-digit number from discovery, including any leading zeros. At the incoming prompt choose y to remember, o for once or n to decline. The optional QR file is for short-lived, physically controlled display. It can contain credentials. Do not upload or log it. The CLI refuses clipboard offers. The GUI and CLI share the same profile and only one engine can use a profile at once. Close the GUI first for CLI commands. An additional desktop shell invocation can forward a file selection to an open window.

The default profile is `~/.tosslane`. For isolated processes use separate `TOSSLANE_HOME` directories and optionally `TOSSLANE_DOWNLOADS`. `TOSSLANE_PORT` pins a TCP listener for lab use. `TOSSLANE_LOOPBACK=1` disables network discovery and restricts the listener to loopback for the smoke tests.

## Security and development

Ordinary selection uses trust on first use. **A first-contact attacker can impersonate a nearby alias or interpose on an unauthenticated exchange.** Use a private QR code, a tap or a separately shared password when the recipient must be authenticated. The optional clear-file setting exposes the file bytes to observers. It requires explicit consent at both ends, keeps TLS control and manifest checks, and cannot be used with passwords or internet assistance. The app does not remove link-layer protection.

Local only is the default. Enable internet assistance on both devices to allow SDP exchange over an existing session. Supply your own STUN endpoint if needed. TURN needs a separate opt-in, address, username and credential on each side. Explicit relay mode uses relay-only ICE. A failed upgrade can fall back to the original local link. No service credentials are distributed with the app.

The Kotlin Multiplatform module has portable protocol models, validation, chunk state, route costs, trust and retry policy in `core/src/commonMain`. Android and desktop consume the same Java 17-compatible JVM artifact, including coroutine orchestration, TLS, discovery and filesystem journaling. The shared Compose source is in `ui`. Native lifecycle, file pickers, clipboard, network adapters and integrations live in each application module. The JVM orchestrator and file implementation would still need porting or refactoring for Kotlin/Native.

See [the protocol](docs/protocol.md), [portable vectors](docs/vectors.json), [test matrix and evidence](docs/verification.md) and [release signing](docs/signing.md).
