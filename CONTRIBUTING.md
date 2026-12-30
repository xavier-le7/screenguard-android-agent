# Contributing

This project is an independent Android client for ScreenGuard (current stable 0.10.38, Android 12+). See [documentation](docs/README.md).

## Before contributing

- Keep the upstream server, database, Linux agent and WebSocket contract unchanged.
- Preserve cumulative `usage_sync` and zero-active-seconds heartbeat semantics: a duplicate additive usage delta would break shared quotas.
- Protect network credentials, tokens, signing material, local server names and information about children. Use fictional profiles and domains in examples.
- Write code comments, documentation, commit messages and pull-request descriptions in **English**. French is retained as a localization source, not as a documentation language.
- Put translatable user-facing text in Android resources; provide all six supported locales where practical.
- Do not introduce root, mandatory Device Owner or restrictions that block network, emergency access or unrelated app installation.

## Development

Required tooling: Java 17, Gradle 8.9 and Android SDK 35.

```bash
gradle --no-daemon -PscreenGuardApiAudit :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
```

Test whole-device and per-app accounting independently, app-group/approval rules, offline cumulative upserts, UI permissions, network reconnection, and message parsing when changing related features. Android instrumentation/manual device validation is required for manufacturer-specific Accessibility screens **and VPN behavior**; passing unit tests alone is not sufficient. Verify the explicit parent-PIN-protected DNS ON/OFF actions and retained restart choice, Android's VPN consent, the server's `web_filter_available` indicator and `fetch_logs` diagnostics. Avoid claiming bypass-resistant filtering: browser DoH/DoT, IPv6 DNS and other VPNs are limitations.

## Pull requests and releases

Pull requests run privacy preflight, API lint, unit tests, compilation and API 31/35 emulator launch checks without maintainer signing secrets. Trusted tag-triggered stable signing and reviewed dev-only candidate signing are separate; an exact candidate can be promoted from main to GitHub Releases and GHCR without rebuilding. See [releasing](docs/RELEASING.md). Never use or copy maintainer signing secrets in pull requests. Never share or request a private keystore.

All contributions to this Android agent are submitted under **GNU AGPL-3.0-or-later**, unless explicitly agreed otherwise in writing. Contributors must have the necessary rights to submit their changes. Do not copy code from projects under incompatible terms.

Maintainers of the original ScreenGuard project are explicitly welcome to reuse, adapt or integrate this agent under the applicable AGPL terms. Please coordinate API/protocol changes with upstream rather than changing the ScreenGuard server in this repository.

Do not assume publication readiness solely because the current source has been sanitized: old Git history and attachments must be independently checked.

## Documentation review

Update `README.md`, `docs/PROTOCOL.md`, `docs/ROADMAP.md`, `docs/PHASE3.md`, and the relevant feature/security/privacy guides when changing behavior. Document which features are released versus experimental, and distinguish the server's capability badge from a live runtime state. Follow the matching `versionName` / increasing `versionCode` rule for supported Android upgrades.
