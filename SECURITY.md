# Security Policy

## Supported Versions

| Version | Supported |
|---------|-----------|
| latest release | ✅ |
| older releases | ❌ |

## Reporting a Vulnerability

Please report security issues privately via **GitHub Security Advisories**
(Security → Report a vulnerability) rather than public issues.

Include:
- affected version / commit,
- steps or PoC to reproduce,
- impact assessment.

You can expect an initial response within **7 days**. Please do not test
against devices you do not own.

## Notes

### Bundled core

- Mihomet does **not** ship the stock [MetaCubeX mihomo](https://github.com/MetaCubeX/mihomo)
  binary. Stable app v1.4.0 bundles the patched
  [core-v1.19.35-mihomet.2 release](https://github.com/mihomet/core/releases/tag/core-v1.19.35-mihomet.2),
  based on upstream Mihomo v1.19.35, including the non-root TUN fix
  (patch idea: [Tropa](https://github.com/Tropa-App), GPL-3.0).
  The actual selected runtime core may differ after an explicit root-core update.
- **GPL-3.0 corresponding source:** the exact bundled core release publishes
  `mihomet-core-v1.19.35-mihomet.2-source.tar.gz`, with fork and upstream source,
  patch, licenses, build recipe and verifier. See the [release assets and source links](https://github.com/mihomet/core/releases/tag/core-v1.19.35-mihomet.2).
  For other app versions, use the core pin from the matching app tag. The app's
  own source and license are available in this repository.
- **Build-time integrity:** the exact release is pinned in
  `gradle/mihomo-core.properties`; the Gradle `downloadMihomoCore` task verifies
  the sha256 (and byte size) of every ABI before the binary enters the APK. CI
  additionally re-checks the sha256 of the `.so` packed into the built APK.
- **Runtime update integrity:** the in-app core updater downloads ONLY from
  `github.com/mihomet/core/releases` (never MetaCubeX) and installs a release
  only when the full chain passes: RSA-4096 `SHA256withRSA` signature over
  `manifest.json` (public key embedded in the app) → manifest version/tag/ABI
  sanity → signed minimum app version → sha256 + exact byte size of the downloaded `.so` → the new binary is
  executed (`mihomo -v`) under the root shell **before** the installed one is
  touched → isolated config/API/WebSocket/local forwarding compatibility check →
  atomic replace with the previous binary kept as backup and restored
  on any failure. Releases without a valid signed manifest are refused.
- The temporary probe core (offline node delay testing) uses a **per-run random
  controller secret** and a **free ephemeral port** — no static credentials are
  baked into the APK.

### Core manifest signing-key migration (1.3.10-beta1)

- The core manifest verification key is rotated because the original private
  key could not be recovered. This does not rotate the Android APK signing key.
- The new RSA-4096 SPKI SHA-256 is
  `6f4de98730d61dd7246be54164643019149516f0f94b016d9bbf4b82c62ed0d2`.
- Clients older than 1.3.10-beta1 must update the APK before installing new-key
  core releases. They retain their bundled or installed core; rejecting a new
  signature must not replace a working binary. Existing release assets remain
  unchanged. New releases declare a signed minimum client version.
- Private signing material and its recovery copy are outside the repositories;
  private keys and passphrases are never release artifacts or diagnostic output.

### Runtime surface

- The controller REST API listens on `127.0.0.1` with a **per-install random
  secret** (generated at first launch, `SettingsRepository`); LAN access is
  disabled by default (`allow-lan: false`, `bind-address: 127.0.0.1`).
- External deep-link imports (happ://, clash://, incy://, …) are **never**
  applied silently: every import shows a confirmation dialog (payload + source +
  target profile name), and panel behavior headers (including root/VPN mode
  switching) apply only after explicit user consent.
- Control links (`mihomet://start|stop|toggle`) are not reachable from browsers
  (no BROWSABLE intent filter) and are accepted only from the app's own
  PendingIntents.
- User profile YAML is filtered through a top-level key whitelist before it
  reaches the core: panel-supplied `listeners`, `tunnels`, `external-ui`,
  `geox-url`, etc. are dropped with a user-visible warning.

### Subscription migration and secret writes (1.3.10-beta1)

- Persistent `New-Url`/`Fallback-Url` changes are accepted only within the original
  scheme, host and effective port. Cross-origin hints are ignored; the user can
  explicitly edit the URL. This prevents later refreshes from sending existing
  panel authentication or HWID headers to a server-selected origin. Ordinary
  HTTP redirects continue to strip identity headers across origins.
- AndroidKeyStore unavailability, key refusal or encryption errors reject new
  secret writes. There is no plaintext persistence fallback. Existing ciphertext
  is left intact, and legacy unmarked values remain readable for migration.
  A generated controller secret can stay in memory until encryption recovers.
- Conversion losses use generated schema paths and stable codes. Parser error
  excerpts and arbitrary source field names are excluded from ordinary reports.
  Unsupported verification requirements reject the affected node rather than
  disabling certificate verification.

### Diagnostics and optional analytics

See [data handling and privacy](docs/data-handling.md) for what stays on the
device, provider-facing requests, analytics and diagnostic sharing.

Source export and optional analytics shipped in v1.3.9; the subscription and
secret-write hardening above is included starting with 1.3.10-beta1.

- Ordinary conversion-report saves and shares omit original source payloads.
  Starting with 1.3.10-beta5, the separate source export writes an anonymized
  structural copy, retaining unsupported entries and fields while replacing
  credentials, endpoints and private values. Unsupported or invalid source
  formats are omitted rather than copied verbatim. The raw source remains in
  memory for the current import/manual-refresh report when input is available.
  Closing or replacing that report discards this extra diagnostic copy; saved
  profile reports and background refreshes do not retain it for later source
  export. The converted profile YAML is still saved normally. Earlier releases,
  including v1.3.9, export the original input after a separate confirmation; those
  files can contain credentials and require trusted recipients.
- A remote source export contains one retained text response body, after Happ
  decryption when successful; key/decryption errors retain the encrypted body.
  Request/response headers and the full fallback-response history are excluded.
  A response that exceeds the size limit before it is fully read provides no
  source export. Bodies from earlier User-Agent fallback attempts are not retained
  when the current attempt fails the size check.
- [Usage analytics](docs/analytics.md) is off by default and requires both a
  supported cloud app key configured before building and user opt-in. Events
  exclude subscription URLs, source payloads, credentials and error text; the
  settings disclose SDK metadata. Once the tracker observes the disabled setting,
  it blocks new SDK handoffs; events already handed to the SDK cannot be recalled.
