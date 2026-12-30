# Version numbers and server capability reporting

**Current stable:** [Android v0.10.38](https://github.com/xavier-le7/screenguard-android-agent/releases/tag/v0.10.38), build 32, Android 12+ (minSdk 31; targetSdk 35). The stable APK is the exact signed RC5. Application ID and maintainer signing certificate remain unchanged. The agent targets upstream ScreenGuard server 0.10.38; server-side functionality depends on the server version.

## Version check

The server compares numeric semantic version components in `agent_hello.agent_version` with its known latest version. The agent reports its numeric `BuildConfig.VERSION_NAME` (0.10.38), not the historical `android-0.5.3` string. The footer also displays the Android build code.

The separate Android `versionCode` must increase for each distinct official upgrade, including signed candidates (v0.10.35: 26; v0.10.36-rc1: 27; v0.10.38-rc1…rc5: 28–32). Promotion of the exact signed RC5 deliberately retains code 32. It requires no reinstall. A distinct future APK must use a higher code and the same official certificate and application ID.

## Server compatibility

| Server version | Relevant supported behavior |
| --- | --- |
| 0.10.17 | Historical pairing/screen-time protocol; no incoming `app_usage_sync`. Not recommended for this release. |
| 0.10.18+ | App/group usage reports, group restrictions and remote logs available in upstream protocol. |
| 0.10.22+ | Parent lock independent of the actual remaining quota. |
| 0.10.35+ | Later server approval metadata/dated group adjustments used by the agent when available. |
| 0.10.36+ | Explicit extra-time requests, pass and extended allowed-hours support. |
| 0.10.38 | Recommended matching upstream release. Android omits Linux-specific PAM/D-Bus/login features. |

This table describes protocol feature introduction, not a comprehensive certification of every older server. Optional fields are handled conservatively when absent. Check the actual running server container, not solely an image `latest` tag or the WebUI version. The official ScreenGuard Mobile parent app is separate from this Android child agent.

## Capabilities vs. live state

- `app_usage` is advertised when the Android app usage integration is configured; Usage Access and real data still need to be verified.
- `pass` and `time_request` describe supported protocol behavior, not a local grant of time.
- `web_filter` is advertised only when the parent opted in and the DNS VPN reports itself running. Android sends a fresh hello on VPN state change.
- Server `web_filter_available` is an availability badge, not a timestamped DNS status or proof of coverage. Offline indicators can be stale.
- Android reports app foreground usage through Android platform APIs and applies Accessibility overlays. Identical semantic versions do not imply identical Linux enforcement. DNS filtering remains experimental.

For a new release, follow [Releasing](RELEASING.md). See the [stable notes and physical regression checklist](releases/v0.10.38.md) and [documentation index](README.md).
