# Mihomet

[![CI](https://github.com/mihomet/mihomet/actions/workflows/ci.yml/badge.svg)](https://github.com/mihomet/mihomet/actions/workflows/ci.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Min API](https://img.shields.io/badge/API-26%2B-green.svg)](https://developer.android.com/about/versions/oreo)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3.20-7F52FF.svg)](https://kotlinlang.org)

**EN.** Mihomet is an Android client for the [Mihomo](https://github.com/MetaCubeX/mihomo) core (`Clash.Meta` v1.19+) with a **Material 3 Expressive** interface. It supports both non-root VPN mode (`VpnService` + TUN/gVisor) and root transparent proxying (iptables/nftables), conversion of supported subscription formats (Base64, Clash YAML, sing-box JSON, Xray JSON, share-link URIs incl. VLESS/Reality, VMess, SS/SS2022, Trojan, Hysteria 1/2, TUIC, Snell, WireGuard), per-app proxy, live traffic charts, a true AMOLED theme, and RU/EN localization. Grab a prebuilt APK from [Releases](https://github.com/mihomet/mihomet/releases) or build it yourself below.

**RU.** Русская версия этого README: [README.ru.md](README.ru.md).

**Start here:** [Website](https://mihomet.cmd.page/en/) · [Download the signed APK](https://github.com/mihomet/mihomet/releases/latest) · [First connection](docs/quick-start.md) · [Telegram updates](https://t.me/Mihomet_VPN) · [Русская инструкция](docs/quick-start.ru.md)

Bring your own subscription or configuration; Mihomet does not provide VPN servers. Most phones need the `arm64-v8a` APK. Normal VPN mode works without root. Import your subscription in **Profiles**, review the conversion report, select a server and connect. See the [quick start](docs/quick-start.md) for steps, troubleshooting and safe feedback.

> **Stable download.** The published stable APK is
> [v1.4.0](https://github.com/mihomet/mihomet/releases/tag/v1.4.0).
> See the [changelog](CHANGELOG.md) for version-specific changes.
>
> **Bundled core.** This release pins the verified signed release
> `core-v1.19.35-mihomet.2`, based on Mihomo `v1.19.35` with Mihomet extensions.
> All three published binaries match the qualified candidate; the app checks
> the configured SHA-256 and size again while building.
> Features that require newer core capabilities are checked against the actual
> executable before connection. Local Linux tests and Android emulator results
> have separate scope; they do not establish physical-device VPN/TProxy coverage.

---

Widget development notes and verification scope: [home-screen widget and icon](docs/widgets.md).

## ⚡ Key features

- **Two operating modes:**
  - **No Root (VPN):** the standard Android `VpnService` with a TUN/gVisor stack (no root required).
  - **Root (TProxy):** transparent proxying via `iptables` / `nftables` on rooted devices with compatible firmware.
- **Material 3 Expressive interface:**
  - Native expressive navigation, button groups, floating controls and loading indicators; Material You on fresh installs.
  - A true deep **AMOLED theme** (pure OLED `#000000` with neutral graphite containers and no color tint).
  - Smooth cinematic screen transitions (Shared-Axis motion).
  - Live traffic chart and real-time speed monitoring.
  - Localization: Russian and English.
  - Aligned screen headings and server count; one journal filter menu and an explicit TUN-stack choice dialog. Advanced settings open directly in their own screen.
- **Modern protocol support:**
  - VLESS (Reality, Vision, post-quantum encryption fields), VMess, Shadowsocks (incl. SS2022), Trojan, Hysteria 2, Hysteria (v1), TUIC v5, WireGuard, AnyTLS, ShadowTLS, HTTP/SOCKS5.
- **Universal subscriptions:**
  - Automatic conversion of supported subscription formats: Base64 URI lists, Clash YAML, sing-box JSON, Xray JSON, WireGuard/AmneziaWG `.conf` files and share links (`vless://`, `vmess://`, `trojan://`, `ss://`, `hysteria://`, `hysteria2://`, `tuic://`, `snell://`, `wg://`, `awg://`, `ssh://`), incl. SIP003 plugins (simple-obfs, v2ray-plugin).
  - URI decoding preserves literal `+`, IPv6 and distinct credentials/transports; exact duplicates have explicit counts. WireGuard files retain multiple peers and PSKs. sing-box groups/detours and compatible inline route sets retain their references and condition grouping.
  - Xray JSONC/Happ arrays: scoped tags, complete server/user expansion and compatible routing. Persistent per-profile reports explain skipped nodes, rules and options; unsupported server-verification requirements are rejected. Native Clash/Mihomo stays native.
  - Conversion reports can be saved or shared without source data. A separate
    source export creates an anonymized structural copy, including unsupported
    entries and fields. The raw source stays in memory until the report is
    dismissed or replaced; reopening a saved profile report cannot recover it.
  - Conversion limits depend on the pinned core: sing-box HTTP/H2 transport currently fails the local wire check and is rejected explicitly; unsupported custom trust anchors/SPKI requirements are never replaced with weaker TLS. See [verification and limitations](docs/compatibility-research.md) and the [converter plan](docs/converter-plan.md).
  - Per-subscription custom headers (e.g. a panel access token) — encrypted at rest together with the URL.
  - Global identity settings: custom `User-Agent`, `x-hwid` on/off + override, per-profile overrides with the precedence *profile > global > default*.
  - Content-aware UA fallback: validate every response, prefer balancing/routing content over a flat list, and continue after a partial conversion to seek a less lossy rich response.
  - Node latency testing (HTTP, TCP, honest ICMP via the system `ping`) even when the core is stopped.
  - Free-form MTU (1280–65535) and TUN stack selection (gVisor / system / mixed).
  - Subscription-provided automatic groups remain selectable from the server list without group tabs. The optional built-in AUTO balancer creates a `url-test` group only when the profile has no balancing group and at least two eligible nodes remain after exclusions.
  - In-app language selection independent of the system (Android 13+).
  - Conversion coverage is explicit: WebSocket hosts, HTTPUpgrade headers, gRPC user agents, XHTTP options, authentication, Reality keys and supported routing conditions are preserved when the pinned core has a compatible field.
  - Supported Xray `leastLoad` costs, scoped outbound subjects and observatories
    use Mihomet core extensions. The selected executable must advertise the
    required capabilities. Unsupported fields such as `mux`,
    `realitySettings.spiderX`, TLS session resumption, some inbound/DNS settings
    and routing conditions remain credential-free warnings, with no claim of
    an exact conversion for those options.
- **Connection backend hardening:**
  - VPN and root mode accept only physical networks with Internet capability; VPN interfaces are never selected as their own upstream. Wi-Fi/mobile changes refresh routing and close stale core connections.
  - Readiness requires a usable controller response (and TUN-enabled `/configs` in VPN mode), not merely a live process or PID. Watchdogs keep a bounded restart budget until the core is stable.
  - The VPN wake lock is held for the active session and released during teardown; OEM/root recovery paths remain fail-closed.
- **Recovery and background refresh:**
  - Core watchdog: a crashed mihomo restarts automatically with backoff (VPN and root daemon).
  - Background subscription auto-refresh by `profile-update-interval` (WorkManager).
  - Always-on VPN: system service restarts and `onRevoke` are handled correctly.
- **One-tap import and ecosystem compatibility:**
  - Deep links: `happ://add/…`, `happ://routing/…`, `happ://crypt…` (passed through; proprietary link decryption is not implemented), `incy://add|import|crypt…`, `clash://install-config`, `clashmeta://`, `flclash://`, `v2rayng://install-sub`, `sing-box://import-remote`, plus "Share → Mihomet" from the browser.
  - Honest `User-Agent: Mihomet/…` + `x-hwid` device-binding header on subscription fetches; `profile-title`, `New-Url`/`Fallback-Url` (same-origin auto-migration) and `Subscription-Userinfo` are parsed.
  - Subscription formats: Base64 URI lists, Clash YAML, sing-box JSON, Xray JSON, vless/vmess/trojan/ss/hysteria(2)/tuic/ssh/snell/wg links.
- **Per-App Proxy (split tunneling):**
  - Pick the apps to route through or around the proxy (whitelist and blacklist).
- **Site and app rules**
  - Open Settings → Routing & rules → Routing rules. In Smart mode the first matching rule in the selected profile wins. Shared direct domains come next, followed by subscription rules. Reconnect after making changes.
  - Match one domain, a domain with its subdomains, an installed app, or all remaining traffic. Choose a server, group, server chain, direct connection or block. App exclusions still determine which traffic enters the tunnel.
  - Add at least two different servers in entry-to-exit order. Nodes with a preset upstream are unavailable as chain steps. UDP support depends on the selected nodes. When a target disappears or is renamed, matching traffic is blocked until you edit or disable the rule.
  - App rules require a core with `mihomet.android.connection-owner-uid` revision 1. With the older pinned core the app refuses to connect with active app rules. Apps sharing an Android UID share a route. Traffic with an unknown owner is blocked at the first app rule. The VPN system HTTP proxy is paused while these rules apply.
- **Security by default:**
  - The core REST API listens on `127.0.0.1` only, with a random secret generated on first launch; the probe core gets a fresh random secret and port per run.
  - LAN access disabled; subscription URLs and headers are encrypted (AndroidKeyStore). New secret writes fail when encryption is unavailable; existing legacy data remains readable for migration. Panel URL migrations stay on the same scheme/host/effective port; changing origin requires an explicit URL edit.
  - External-link imports require explicit confirmation; panel hints (auto-select profile, per-app routing, mode switch) apply only after user consent.
  - The core binary is a patched build from [mihomet/core](https://github.com/mihomet/core), verified by sha256. In-app root-daemon updates additionally require a signed manifest and roll back on failure; VPN mode uses the core bundled in the APK.
  - Included in stable 1.3.10: root-core updates also enforce the
    signed minimum app version and run an isolated config/API/WebSocket/local
    forwarding check before replacing the installed binary. This checks client
    integration, not every transport or physical-device VPN/TProxy behavior.
  - The client trusts the RSA-4096 core-manifest key used by the current core release. Install
    the new APK before updating to new-key cores; the APK certificate is unchanged.
    Older stable builds cannot verify newer signed core manifests.
  - In-app self-update with a fail-closed verifier: semver, version-info.json binding, versionCode monotonicity and signing-certificate equality before anything is installed.
  - [Optional usage analytics](docs/analytics.md) is off by default and only available
    in builds made with a supported Aptabase cloud key plus user opt-in. The tagged
    v1.3.8 release was built without that key. Subscription/configuration contents
    are excluded; the settings screen discloses the SDK metadata.

---

## 📸 Screenshots

| Servers | Conversion report | AMOLED settings |
|---|---|---|
| ![Servers list with test nodes](docs/promo/media/v1.3.8-servers-api35.png) | ![Conversion report with imported-node and warning counts](docs/promo/media/v1.3.8-conversion-report-api35.png) | ![Pure-black AMOLED theme settings](docs/promo/media/v1.3.8-amoled-api35.png) |

These v1.3.8 API 35 emulator captures were refreshed on November 28, 2026; v1.3.9
updates the heading positions and selection controls. The local endpoints and
profile names shown are synthetic test data.

---

## 📱 System requirements

| | |
|---|---|
| **Minimum OS** | Android 8.0 Oreo (API 26) |
| **Target OS** | Android 16 (compileSdk 37, targetSdk 36) |
| **Architectures** | `arm64-v8a`, `armeabi-v7a`, `x86_64` |

---

## ⬇️ Download

Grab a prebuilt APK from the [Releases](https://github.com/mihomet/mihomet/releases) page or build it yourself (below). Releases contain per-ABI APKs — most devices need `arm64-v8a`.

> GitHub Releases is the distribution channel for the project's signed APKs.

**Optional:** [Add Mihomet to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%257B%2522id%2522%253A%2522org.mihomet.app%2522%252C%2522url%2522%253A%2522https%253A%252F%252Fgithub.com%252Fmihomet%252Fmihomet%2522%252C%2522author%2522%253A%2522mihomet%2522%252C%2522name%2522%253A%2522Mihomet%2522%252C%2522additionalSettings%2522%253A%2522%257B%255C%2522includePrereleases%255C%2522%253Afalse%252C%255C%2522includeDrafts%255C%2522%253Afalse%252C%255C%2522fallbackToOlderReleases%255C%2522%253Afalse%252C%255C%2522autoApkFilterByArch%255C%2522%253Atrue%252C%255C%2522apkFilterRegEx%255C%2522%253A%255C%2522%255EMihomet-.%252A-%2528arm64-v8a%257Carmeabi-v7a%257Cx86_64%2529%255C%255C%255C%255C.apk%2524%255C%2522%252C%255C%2522invertAPKFilter%255C%2522%253Afalse%252C%255C%2522trackOnly%255C%2522%253Afalse%257D%2522%257D) if you prefer managing updates there. It tracks stable releases from the same GitHub repository and filters APKs by device architecture. Confirm the import and check the selected APK before installing.

---

## 🛠 Building

### Requirements
- JDK 21
- Android SDK (platform 37)

### Mihomo core

Core binaries are **not stored in git** — they are a patched mihomo build (non-root TUN, idea by Tropa) published at [mihomet/core](https://github.com/mihomet/core) releases. The current pin is `core-v1.19.35-mihomet.2` (Android API 26; arm64-v8a, armeabi-v7a and x86_64). The `downloadMihomoCore` task downloads the pinned release and verifies it by sha256+size (`gradle/mihomo-core.properties`) on the first build. The `.mihomo-core-cache/` directory makes subsequent builds offline-friendly.

### Commands

```bash
# Kotlin compile check
./gradlew compileDebugKotlin

# Unit test suite
./gradlew testDebugUnitTest

# Debug APK
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-<abi>-debug.apk

# Release APK (without env vars — unsigned)
./gradlew assembleRelease
# → app/build/outputs/apk/release/app-<abi>-release-unsigned.apk

# Install on a connected device via ADB
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

For a local signed build, set `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`.

The GitHub release workflows keep the keystore in the `KEYSTORE_BASE64` repository secret, decode it into a temporary runner file, and pass that path as `KEYSTORE_FILE`; the other three signing values remain separate repository secrets. Without these variables, a local release build is left unsigned.

---

## 🏗 Architecture & stack

- **Language:** Kotlin 2.3.20 (Coroutines, Flow, Serialization)
- **UI:** Jetpack Compose (BOM 2026.09.00; Material 3 1.5.0), Material 3 Expressive
- **DI:** Koin 4.1
- **Storage:** Room 2.8 (profiles and conversion reports; URLs/headers encrypted), DataStore Preferences (settings)
- **Network client:** Ktor 3 (subscription downloads, traffic WebSocket, core REST API)
- **Core:** `libmihomo.so` — a patched build from [mihomet/core](https://github.com/mihomet/core), downloaded at build time (see above)
- **Quality:** 700+ unit tests, API 26/API 35 instrumentation coverage, Android Lint + detekt, and a JaCoCo coverage report
- **Agent/contributor documentation:** [AGENTS.md](AGENTS.md)

---

## 🛡 Trust & threat model (read before installing)

- The project's code is **entirely AI-generated** (including ZCode/GLM, Antigravity/Gemini and OpenAI Codex) under the direction of a single maintainer who did not write it by hand and **does not vouch for its security**.
- **No independent external security audit with a named auditor has been completed.** The
  internal security review of 2026-10-31 (24 findings, all closed) is a self-report.
- Automated verification covers host checks and API 26/API 35 emulators. Physical
  ARM64 installation, launch and clean root-service shutdown were checked on
  November 30, 2026; this does not establish full VPN roaming or root/TProxy
  traffic coverage across devices.
- **Do not use it on your primary phone** for banking or work data. Use a separate profile/device, a throwaway subscription, and avoid the root mode.
- Verify APKs against the file SHA-256 values in the [matching GitHub release](https://github.com/mihomet/mihomet/releases) (the [latest stable release API](https://api.github.com/repos/mihomet/mihomet/releases/latest) exposes asset digests) and the project signing-certificate fingerprint `b85405a2fae2ef6df0ce370f8a89d6d68e1216380f919def5b32e060ae3110f4`.
- In v1.4.0, a stable, derived `x-hwid` device identifier is sent to the configured subscription provider by default. If it is not required, turn it off in Settings → Subscriptions **and** remove any explicit `x-hwid` header in the profile: per-profile headers take precedence. Review the [data handling and privacy notes](docs/data-handling.md).

## ⚖️ License

Distributed under [GPL-3.0](LICENSE) because it bundles the mihomo core binary (GPL-3.0). For stable v1.4.0, the [exact corresponding core source archive and build recipe](https://github.com/mihomet/core/releases/tag/core-v1.19.35-mihomet.2) are available with the pinned core release. Fork: <https://github.com/mihomet/core>; upstream: <https://github.com/MetaCubeX/mihomo>. Third-party components retain their own licenses. For a different app version, use its matching tag and core pin.
