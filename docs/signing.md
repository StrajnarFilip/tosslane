# Signing a release

Do not distribute the development packages as signed production releases. Keep keys, passwords, certificate files and timestamping credentials outside Git and build logs. Use the release host's credential store or short-lived CI secrets.

## Android

Build an unsigned release with `./gradlew :android:assembleRelease`. Use the Android SDK build-tools zipalign and apksigner from the same toolchain. Substitute an external keystore path and alias. Let apksigner prompt or use protected secret inputs on CI.

```sh
zipalign -f -p 4 android/build/outputs/apk/release/android-release-unsigned.apk aligned.apk
apksigner sign --ks "$TOSSLANE_KEYSTORE" --ks-key-alias "$TOSSLANE_ALIAS" --out TossLane.apk aligned.apk
apksigner verify --verbose --print-certs TossLane.apk
```

Keep the signing identity for upgrades. Users switching from the debug key normally need to uninstall first. Preserve received files before doing so.

## Windows

On a Windows signing host use a trusted code-signing certificate and the Windows SDK SignTool. Sign the helper and launcher before assembling the installer. Sign the final EXE and uninstaller using the installer compiler's signing configuration. Apply an approved RFC 3161 timestamp. Verify every signed executable with `signtool verify /pa /v FILE.exe`. The included CI workflow is an unsigned build.

## Linux

Use a release-only GPG identity. On the packaging host, configure rpmsign with the release key and run `rpmsign --addsign FILE.rpm`, then `rpmkeys --checksig FILE.rpm`. For APT distribution generate the package index and sign the repository Release metadata, including InRelease, with the release key. Publish the trusted key fingerprint independently. Generate SHA-256 checksums after all signing operations and sign the checksum file separately.
