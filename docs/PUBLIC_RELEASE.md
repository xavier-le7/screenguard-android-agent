# Public source release checklist

This repository is a clean-history, public snapshot. It deliberately excludes the former development commit history, historical GitHub Actions logs, signing key material and personal test data. No private backend configuration is included.

## Published status

The [v0.10.38 stable release](https://github.com/xavier-le7/screenguard-android-agent/releases/tag/v0.10.38) is public, signed with the stable maintainer certificate (Android build 32; minSdk 31; targetSdk 35), byte-identical to the signed RC5. It is also packaged in GHCR. CI and Android 12/15 emulator launch checks passed; the maintainer confirms operation on three physical devices. See [release notes](releases/v0.10.38.md) for functionality and remaining limitations.

Passing the CI/security preflight is **not** a formal third-party audit. The DNS filter has known encrypted-DNS/IPv6 and competing-VPN limitations. Read [DNS](ANDROID_DNS.md), [Security](SECURITY.md) and [Privacy](PRIVACY.md) before deploying widely.

## Checks for each contribution

- [x] Project licensed under GNU AGPL-3.0-or-later; [LICENSE](../LICENSE).
- [x] Privacy preflight automatically checks committed text files.
- [x] Build and unit tests run on pull requests without signing credentials.
- [ ] Manually review contributed code for personal addresses, tokens, account IDs, screenshots, children, local paths, binary payloads and third-party licensing.
- [ ] Check the exact resolved dependency license notices; see [Dependencies](DEPENDENCIES.md).
- [ ] Maintain parity with the existing ScreenGuard WebSocket protocol unless upstream coordinates a change.
- [ ] Check restrictions, offline accounting and Android permission behavior on real devices.

## Signing and release boundaries

The GitHub repository may be public while maintainer signing credentials are private. Only verified version tags whose commits belong to main can invoke the stable signing job; a trusted dev-only candidate workflow can sign a reviewed candidate. Main-only exact-candidate promotion validates and copies the signed APK without signing secrets. Third-party pull requests do not have access to secrets. Protect the main branch and v* tags with GitHub rulesets before enabling public contributions; do not grant unknown contributors write access.

The Android application ID, package path and existing maintainer certificate are intentionally retained for compatibility with already installed versions. A fork that wants an independently upgradable package should use its own application ID and signing certificate.

See [Releasing](RELEASING.md) for version tags and signing secrets. If a source file or historical artifact accidentally exposes a credential, rotate the credential; deleting the file does not invalidate a copied secret.
