# Signing a release

Do not distribute the development packages as signed production releases. Keep keys, passwords, certificate files and timestamping credentials outside Git and build logs. Use the release host's credential store or short-lived CI secrets.

## Android

The Android release certificate for TossLane 0.0.1 has the following SHA-256 fingerprint. Compare the signer certificate digest reported by `apksigner verify --print-certs` after removing separators and ignoring case.

```text
60:77:2B:64:EC:0C:2A:87:81:65:DE:E0:76:43:4D:45:45:DE:C0:D7:46:03:62:49:AE:9C:B6:B8:90:BB:2E:8D
```

Build an unsigned release with `./gradlew :android:assembleRelease`. Use the Android SDK build-tools zipalign and apksigner from the same toolchain. Substitute an external keystore path and alias. Let apksigner prompt or use protected secret inputs on CI.

```sh
mkdir -p dist build
zipalign -f -P 16 4 android/build/outputs/apk/release/android-release-unsigned.apk build/aligned.apk
apksigner sign --ks "$TOSSLANE_KEYSTORE" --ks-key-alias "$TOSSLANE_ALIAS" --out dist/TossLane-0.0.1.apk build/aligned.apk
apksigner verify --verbose --print-certs dist/TossLane-0.0.1.apk
```

Keep the signing identity for upgrades. Users switching from the debug key normally need to uninstall first. Preserve received files before doing so.

## Windows

On a Windows signing host use a trusted code-signing certificate and the Windows SDK SignTool. Sign the helper and launcher before assembling the installer. Sign the final EXE and uninstaller using the installer compiler's signing configuration. Apply an approved RFC 3161 timestamp. Verify every signed executable with `signtool verify /pa /v FILE.exe`. The included CI workflow is an unsigned build.

## Linux

Use a release-only GPG identity. On the packaging host, configure rpmsign with the release key and run `rpmsign --addsign FILE.rpm`, then `rpmkeys --checksig FILE.rpm`. For APT distribution generate the package index and sign the repository Release metadata, including InRelease, with the release key. Publish the trusted key fingerprint independently. Generate SHA-256 checksums after all signing operations and sign the checksum file separately.
