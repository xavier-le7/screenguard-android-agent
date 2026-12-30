# Version numbers and server capability reporting

**Current official Android release: v0.10.35 (versionCode 26).** Target upstream ScreenGuard **server v0.10.35 and later**. The application ID and original maintainer signing certificate are unchanged.

## Version check

Upstream ScreenGuard compares numeric semantic version components sent in `agent_hello.agent_version` with the latest version it knows. The historical `android-0.5.3` string caused an inaccurate "update available" indication. Android now reports its numeric `BuildConfig.VERSION_NAME` (currently `0.10.35`).

The **Android `versionCode`** is a separate, monotonically increasing integer required for APK upgrades. It was 18 in the official v0.5.3 release and is **26 in v0.10.35**, accommodating the earlier TEST builds. Rebuilding the same `versionCode` is not a valid upgrade path from a differently signed APK.

Align the numeric release with the supported upstream server protocol only when the implementation has been reviewed and tested. **Equal version numbers do not imply identical OS enforcement features.** Check the server image actually running, not only its configured `latest` tag or WebUI image.

## Capabilities vs. live state

- `app_usage` is advertised when the Android app usage reporting integration is configured. Usage Access still needs to be granted, and the UI/server must be checked for actual data.
- `web_filter` is advertised **only when** the parent opted in and the DNS VPN reports itself running. Android sends an updated hello after reconnecting on VPN start/stop.
- Server **`web_filter_available` is a capability/availability badge**, not a distinct, timestamped DNS-active status. Offline indicators can be stale.
- An active DNS VPN provides only partial DNS filtering; DoH, DoT, IPv6 DNS and other bypasses remain documented limitations.

For a new release, update `versionName` and increment `versionCode`, document the capabilities actually present, run Android CI and device tests, then create the corresponding `vX.Y.Z` tag **on `main`**. See [Releasing](RELEASING.md).

## Android 0.10.24 stability scope

The 0.10.24 stable APK includes parent-lock support introduced in upstream 0.10.22; DNS EDNS OPT replies and bounded resolver fallback were developed for Android. The upstream Linux-only proxy/port changes have no direct Android equivalent. Automated CI and signer validation passed; promotion alone does not demonstrate real-device validation.

**Stable 0.10.35** carries forward the 0.10.27 reconnect policy and adapts upstream through 0.10.35. See [release notes](releases/v0.10.35.md). The separate [0.10.38-rc2](releases/v0.10.38-rc2.md) on `dev` reports numeric `0.10.38` (versionCode 29), carries forward the 0.10.36 and 0.10.38-rc1 functionality and corrects Android app accounting. The client footer displays the separate build code to distinguish the RCs. The 0.10.37 SteamOS and 0.10.38 Linux PAM/login changes have no direct Android system-login equivalent. None of these development changes are part of stable 0.10.35.
