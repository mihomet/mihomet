# Changelog

## Unreleased

## 1.4.1 (unreleased)

### DNS compatibility under integration
- Preserve explicit Xray non-address DNS rejection and silent-drop policies
  with a compatible candidate core. Check both DNS capabilities before enabling
  Android capture. Refuse conditional or shadowed source rules that would change
  their meaning under capture. The bundled core pin is unchanged.

### Subscription import
- Read Xray `domains` and `sourceIP` with their original precedence. Preserve
  comma-separated alternatives and keep the remaining conditions when a list
  is empty. Empty selectors alone never become a catch-all.
- Honor Xray's default and explicit `AsIs` when matching destination IPs.
  An IP rule no longer requests a DNS lookup just to decide how to route a domain.
- Group repeated conversion warnings by cause. Expand a group to see the exact
  fields and rule numbers. Saved reports and diagnostic exports retain all occurrences.
- Fix rejection of Xray subscriptions that combine a burst `leastLoad` balancer
  with a separate DNS service. Keep DNS out of server lists, probes and fallback
  groups. The app reports when DNS rules use its own resolver; explicit blocking
  policies and upstream overrides are not silently discarded.
- Point import failures to the affected probe or DNS field. Anonymized reports
  preserve supported probe methods, bounded timings and recognized DNS modes
  without including probe URLs or resolver addresses.

## 1.4.0 (2026-12-18)

### Connection speed and reliability
- Start faster: cache the bundled core digest/version, skip redundant re-hashing
  and YAML parsing, poll core readiness every 100 ms, and stop the settings screen
  from contending for the core update lock while connecting.
- Root TProxy: stop hijacking inbound return packets on mobile interfaces, redirect
  IPv4 DNS (port 53) to the core resolver, use `redir-host` DNS in Root mode and
  fall back from nftables to iptables when the kernel lacks NAT support.
- Ignore volatile link-property changes (buffer sizes, lifetimes) so LTE/5G updates
  no longer drop live connections; handle 464xlat stacked interfaces.
- Telegram on mobile data: do not override destinations from the sniffer, fail IPv6
  dials immediately when IPv6 is off so clients fall back to IPv4 at once, and use
  two plain bootstrap/default resolvers.
- Show the actually active server on the dashboard and server list after switching
  while connected, including GLOBAL mode.

### Routing and core compatibility
- Add per-profile Smart-mode rules for domains, installed apps and remaining
  traffic, with server, group, direct, block and ordered server-chain targets.
  Rule and chain membership comes from the profile; there are no service-specific
  location, tier-name or node-count assumptions. Missing targets block matching
  traffic until the rule is edited or disabled.
- Discover the capabilities of the executable actually selected for VPN, root,
  updates and probes. Check required features after configuration generation;
  refuse incompatible profiles with localized diagnostics before replacing a
  working session. Bind admission, launch and rollback to owned binary identities.
- Preserve supported Xray leastLoad costs, observatory settings, selectors and
  original outbound identities with capable Mihomet cores. Unsupported conditions
  remain explicit conversion losses; they are not silently removed.

### Converter and connection fixes
- Keep valid siblings in mixed REALITY subscriptions when another proof key is
  malformed. Invalid explicitly selected provider entries fail without choosing a
  different endpoint. Prefer the active Xray REALITY password on supported streams.
- Preserve grouped routing conditions, chain dependencies and per-profile server
  selection without exposing balancing-only members as standalone choices.
- Serialize rapid server selections and distinguish rejected selections from a
  successful switch whose old connections could not be closed or saved.
- Reset DNS and observatory state on physical upstream changes; preserve network
  changes that arrive during reconnects. Avoid selecting a VPN as its own upstream.
- Align root listener ownership with the daemon and fail explicitly when root
  access is unavailable. Keep probe, watchdog and service teardown ownership bounded.
- Compare actual bundled and installed core versions, including numeric Mihomet
  revisions. Apply a newer APK core to Root TProxy after admission and readiness;
  preserve a newer downloaded image and restore the previous file on failed promotion.
  Show bundled, installed and running core versions separately in settings.
- Bound monitoring and diagnostics, close retired API engines, and retain useful
  graph structure while anonymizing diagnostic source exports.

### Core update
- Qualify Mihomo `v1.19.35` with the Mihomet fork's UID ownership, Xray balancing,
  scoped subjects, REALITY ML-DSA-65 and network-reset extensions.
- Accept Android JSONObject URL escapes without weakening YAML duplicate-key,
  type or required-capability validation.
- Bundle the verified signed `core-v1.19.35-mihomet.2` release for all three ABIs
  at Android API 26. The published binaries match the qualified candidate;
  manifest signature, SHA-256, size, ELF page alignment and source provenance
  were independently rechecked after the four stable/regression Android gates.
- Keep manual and CI core revision selection consistent. Verify SDK 37's
  scheme-specific APK signer output without accepting multiple signing identities.

### Widgets and lifecycle

- Keep VPN/ROOT start admission closed until owned teardown finishes; preserve rendered
  widget mode/actions after process recreation and coalesce duplicate service commands.
- Keep VPN interface binding idle before and after consent, reject unconsented startup,
  and acknowledge rejected foreground commands within Android's lifecycle contract.
- Retain owned VPN admission through revoked-command cleanup and retire its ownership
  before a later destruction callback can affect a replacement session.
- Complete cached ROOT STOP in a recreated process without reconfiguring an existing
  libsu shell or restarting a stopped service.
- Follow Android 12+ wallpaper colors in every widget surface and control instead
  of using fixed brand colors; keep light/dark fallback colors on Android 8–11.
- Let the launcher resolve the activity icon resource for widget artwork and the current adaptive launcher
  icon for the startup splash, removing the outdated splash drawing.
- Show animated connecting/disconnecting progress for both VPN and Root TProxy,
  ignore repeated taps while busy, and avoid decrypting settings during widget actions.
- Support a 1×1 tile, a horizontal strip, a portrait card, and standard/expanded
  layouts; preserve readable text with large fonts and adapt across orientations.
- Optically align the launcher and themed monochrome artwork with the Telegram
  logo while keeping the full mark inside the circular adaptive-icon safe area.
- Redesign the home-screen widget with a Material 3 Expressive surface, prominent
  power control, mode chip, and separate light and dark palettes. Preserve compact
  placed widgets and adapt the layout when the widget is resized.

## 1.3.10 (2026-12-10)

### Converter and UI
- Keep Xray/Happ balancer members dynamic: selector prefixes from the source
  configuration determine both names and the number of members; no service-specific
  `TIER` names or counts are embedded in the client.
- Use the same approved Mihomet mark as the Telegram avatar for the launcher,
  monochrome icon, Quick Settings tile and home-screen widget.
- Keep the widget's active mode visible for both VPN and Root TProxy sessions.

### Root TProxy
- Add an opt-in root-only persistence helper that enables boot restart and opens
  Android's battery-optimization exemption settings for the user.
- Keep Root TProxy in an immediate foreground notification with the existing
  watchdog and sticky-service recovery. OEM autostart permissions may still be
  required on restrictive firmware.

### Verification
- `compileDebugKotlin` and `testDebugUnitTest` pass on JDK 21.
- Bundled core remains `v1.19.34-mihomet.1`; this release does not change the core pin.

## 1.3.10-beta5 (2026-12-09)

### Converter and diagnostics
- Split subscription conversion into format-specific readers, protocol mappers,
  reference validation and profile assembly while keeping one public entry point
  and the existing conversion outcome/report contract.
- Preserve named Xray/Happ profiles independently from the subscription balancer;
  keep technical pool members inside the balancer and retain selectable paths.
- Export an anonymized structural copy of the available subscription source,
  including rejected URI entries and unsupported source fields, without using the
  successfully converted profile as the diagnostic source.
- Replace private tag suffixes and transport/plugin values in source exports.
  Preserve independent and nested selector membership and cost matcher coverage
  on synthetic identifiers.
- Align source-export UI tests with the current file action and retain the
  cancellation/recreation safeguards without persisting the raw source.
- Keep the root selector active after selecting a nested server, so switching
  back to the subscription balancer and other branches continues to work.

## 1.3.10-beta4 (2026-12-08)

### Fixed
- Keep nodes owned by subscription `url-test`, `fallback`, and `load-balance`
  groups inside their balancing card instead of showing them as separate servers.
- Resolve the active server through the live nested proxy chain so the selected
  node is not replaced by the subscription balancer name after startup.
- Synchronize the selected node correctly when Global mode is enabled.

### Tests
- Add regression coverage for nested proxy selection and subscription balancer
  leaf visibility.

## 1.3.10-beta3 (2026-12-08)

### Fixed
- Show imported WireGuard configurations in the server list when their endpoint
  is inside `peers`. Keep one card per outbound and retain every peer in the
  profile; accept `PersistentKeepalive = off` as disabled keepalive.
- Read boot-start flags without resolving unrelated Keystore secrets. Give root
  autostart up to a minute for the initial network before changing DNS or
  starting the daemon; a user stop cancels the wait.
- Use separate, softly filled rounded cards for servers and subscriptions,
  removing card outlines while keeping the existing selection and actions.

## 1.3.10-beta2 (2026-12-06, test build)

### Converter fixes
- Preserve supported VLESS Encryption URI parameters, Gecko packet-size ranges
  and Snell 6 modes from public exporter fixtures. Reject mandatory Reality PQV
  and Snell ClientID requirements that the pinned core cannot enforce.
- Preserve single-value sing-box WebSocket/HTTPUpgrade header arrays and valid
  Hysteria2 port-hopping ranges, including configurations without `server_port`.
- Keep selected Xray balancer members inside their group instead of adding them
  as separate top-level choices. Map roundRobin to round-robin and explicitly
  report the unrepresented leastLoad cost and filtering settings.
- Require actual JSON booleans for sing-box TLS/Reality/uTLS flags, retain the
  rejection of unknown active uTLS options, and reject malformed explicit Gecko
  sizes instead of silently applying core defaults. Keep compatible siblings.
- Redact arbitrary Xray balancer setting names in saved conversion diagnostics
  while retaining known schema paths. Cost-match values are never report data.
- Keep Xray-style Hysteria v1 Base64 `auth` separate from text `auth_str`, and
  use the legacy password alias only when neither standard field is present.


## 1.3.10-beta1 (2026-12-02)

### Core update migration
- Bundle verified `core-v1.19.34-mihomet.1`, based on upstream v1.19.34, for all
  three ABIs at Android API 26. The release passed both stable 1.3.9 and the
  regression client on API 26/35; signature, binary hashes/sizes and raw test
  evidence were independently rechecked after publication.
- Derive the initial core version shown in settings from the build-time pin
  instead of displaying an outdated fixed bundled version.
- Rotate the core-manifest RSA-4096 verification key after the original private
  key could not be recovered. New core releases require this client or newer;
  the APK signing certificate and application data are unchanged.
- Verify the exact size and SHA-256 of an already installed build-time core,
  including cached files, instead of trusting a same-sized local binary.

### Added
- Before replacing a root-mode core, enforce its signed minimum client version
  and run an isolated compatibility check with this client's generated config,
  authenticated REST API, server selection, WebSocket traffic and local HTTP
  forwarding. A failed or cancelled check leaves the installed core untouched.

### Fixed
- Close the accepted loopback socket when a candidate compatibility check is
  cancelled, so a slow local peer cannot hold the update mutex past the deadline.
- Wait for the initial proxy map before probe callbacks, candidate compatibility
  checks and root readiness; a reachable version endpoint alone can precede
  profile installation and return transient HTTP 404 on server selection.
- Decode an idle core's `connections: null` as an empty connection list and read
  one memory sample from Mihomo's ongoing stream without waiting for it to end.
- Reject unsupported 32-bit x86 artifacts instead of treating them as x86_64.
  Serialize core update staging and preserve cancellation. Remember the running
  daemon before renaming its executable so a successful update restarts it.
- Preserve distinct same-named URI nodes, decode components once, validate explicit
  ports and Reality keys, and retain VMess/VLESS TCP HTTP camouflage. Account for
  exact duplicates and unsupported options with safe per-format loss reports.
- Resolve sing-box aliases, groups, defaults, final targets, detours and cycles;
  preserve compatible route conjunctions and inline rule sets. Reject unportable
  TLS requirements and HTTP/H2 transports instead of claiming working conversion.
- Preserve WireGuard/AWG peers, AllowedIPs, PSKs and supported obfuscation options;
  report unrepresentable addresses/keepalive settings. Keep valid native Mihomo
  YAML intact and check structural references before profile writes.
- Validate converted and runtime profiles during import/refresh, retain a working
  profile on invalid responses, and keep selected response metadata/report together.
- Restrict persistent panel URL migrations to the same origin and refuse new
  plaintext secret writes when AndroidKeyStore is unavailable.
- Report Xray/Happ Trojan without TLS as an unsupported transport instead of
  importing it with different connection semantics. Retain compatible siblings,
  remove broken dependencies and reject a profile with no representable nodes.
  Add source-Xray positive controls and TLS Trojan transport regression checks.

## 1.3.9 (2026-11-30)

### Added
- Export available conversion input, including unimported fields, with the current
  import/manual-refresh warning or error report through a separately confirmed
  file action. Ordinary saved/shared reports exclude the source; this extra
  diagnostic copy stays in memory and cannot be recovered from saved reports.
  Happ key/decryption errors retain the encrypted response body. The source
  export choice survives activity recreation without storing the source in
  saved state; losing the confirmed source handler requires fresh confirmation
  rather than substituting another operation's source.
- Add optional Aptabase analytics, off by default and inactive without a supported
  cloud app key configured before building. Bounded launch/conversion events are
  sent on a best-effort basis after user opt-in; subscriptions, configurations
  and error text are excluded. The settings disclose
  the SDK metadata and the limits of withdrawing already handed-off events.

### Fixed
- Raise screen and settings-category headings while retaining the Settings menu's
  title position; align the server count with its heading.
- Remove server-group tabs and the Dashboard routing controls. Keep all servers
  selectable through the subscription's existing groups, including returning
  from a manually selected node to the subscription's automatic choice.
- Use one log-level menu in the journal and an explicit TUN-stack choice dialog.
  Open Advanced settings directly and remove its duplicate log-level selector.
- Reconcile English/Russian README descriptions with the shipped interface,
  source export, storage, update scope and physical-device verification limits.
- Exclude an unused Android test monitor from the Aptabase runtime dependency
  so it cannot shadow the monitor used by Espresso instrumentation tests.
- Install the Keystore data-loss gate before starting the analytics settings
  collector, preserving encrypted data when a stored key is unavailable.
- Count routing rules from the selected Xray/Happ configuration separately from
  rules in alternative configurations that are not merged.
- Preserve the failed operation's source and converter context when profile
  persistence fails; keep source, report and warnings tied to the same selected
  failure across User-Agent retries, including when a later attempt has its own
  payload or fails with a network error.
- Build failure diagnostics from the failed operation so overlapping imports
  or refreshes cannot export another profile's source.
- Keep screen titles and action labels readable on compact layouts and larger
  font scales; restore the standard Material typography and use "Connected" /
  "Подключено" for the active connection state.
- Correct dock-tab transition direction and align screen transitions around a
  consistent, shorter motion curve. Keep the selected accent color while
  connecting and remove the pulsing hero animation.
- Keep the log view pinned only while the reader is already at the bottom, and
  track cumulative log totals beyond the 1,000-entry display buffer.
- Export conversion diagnostics from failed imports as sanitized text files or
  through the system share sheet.
- Run CI on Android API 26 and 35, including navigation-motion regression tests.

### Verification
- This release uses the restored working baseline with the UI corrections from
  the device-tested signed Actions build (1.3.8, version code 19). Converter,
  subscription processing and bundled-core code are unchanged from that build.
- Version code 20 permits in-place updates from earlier releases, release
  candidates and the signed Actions builds without deleting application data.
- API 26/API 35 CI and 738 JVM tests cover the application changes; the UI was
  also checked on a physical ARM64 phone. Full physical-device roaming and
  root/TProxy traffic coverage remains incomplete.
- Earlier backend and diagnostic-export checks are recorded in
  [the November 28 verification report](docs/verification-2026-11-28.md).

## 1.3.8

### Converter and import
- Rebuilt Xray JSON/JSONC and Happ-array conversion around scoped tag references,
  complete server/user expansion, connection-aware deduplication, validated
  dependencies and native logical routing rules.
- Preserve compatible transports and XHTTP options supported by the pinned core;
  report unsupported settings instead of silently dropping them. Xray Mux is no
  longer mislabeled as sing-box smux; unsupported VLESS KCP and additional Reality
  server-verification requirements are rejected explicitly.
- Save conversion reports with profiles (non-destructive Room 5→6 migration),
  including skipped nodes/rules and schema paths without source credentials.
- Validate each UA response before selection; prefer a less lossy rich response
  over an earlier partial conversion. Keep the selected response's quota, title
  and update interval together.
- Unify validated, atomic profile creation across URL, clipboard, file and
  external-link imports. External links navigate to Profiles and wait for their
  own confirmation; duplicate import actions are guarded while work is running.
- Add sanitized, pinned official XTLS examples and bundled-core instrumented
  configuration tests alongside the existing panel corpus.
- Restore Reality interoperability with current Xray without changing the core
  pin; supply modern key shares and the default fingerprint, and normalize padded
  public keys. Add isolated wire tests against current and older Xray.
- Correct separate XHTTP download security inheritance, strict XMUX fields,
  `extra` precedence and modern session options. Keep regex commas, named groups
  and literal parentheses usable in native logical rules.
- Report a full external-import queue instead of silently losing incoming links.
- Accept current flat Trojan/Shadowsocks/HTTP/SOCKS outbounds, including proxy
  authentication and HTTP headers. Preserve explicit WebSocket hosts,
  HTTPUpgrade headers and gRPC user agents.
- Count malformed server/user entries individually while keeping valid siblings;
  reject malformed active stream shapes and whole malformed routing conditions.
  Report unmapped source fields using credential-free schema paths, and expand
  large server/user lists lazily instead of retaining every intermediate map.

### Fixed
- Honor one-hour subscription intervals and update existing periodic work.
- Keep separate lines in AUTO exclusions when reading and saving preferences.
- Run temporary latency probes without privileged listeners or socket marks;
  isolate their working directories and close process/client resources.
- Prevent Android 8 release imports from crashing when R8 repackages the two
  SnakeYAML classes whose logger initializers require a nonempty package.
- Match system-bar icon colors and navigation-bar backgrounds to the app theme,
  including dark and AMOLED modes on Android 8.
- Preserve profile selection, edited headers, overrides and manual intervals
  when a delayed subscription refresh completes; discard responses for deleted
  profiles without recreating their files.

### Interface and build
- Use MaterialExpressiveTheme and expressive motion with native navigation,
  button groups, loading indicators and floating actions. Restructure Dashboard,
  Servers, Profiles and Settings around shared geometry and typography.
- Default new preferences to Material You; preserve existing theme choices.
  AMOLED keeps neutral black/graphite surfaces and the chosen control accents.
- Move lifecycle collection and system insets to their owning layers; bound local
  file imports to 20 MB and read them off the UI thread.
- Upgrade to Kotlin 2.3.20, AGP 9.1.0, Gradle 9.3.1, Compose BOM 2026.09.00 and
  Material 3 1.5.0; limit Gradle workers to reduce peak memory use.
- Production core pin and signing configuration are unchanged.

### Verification
- 664 JVM tests passed on JDK 21, with debug/release builds, detekt and lint.
- On Android 8 and Android 15, 25 mandatory device tests passed per API,
  including delayed-refresh races, Room migrations and confirmed imports.
- All 16 local wire cases passed against both Xray 26.10.31 and 25.3.6 on
  both Android versions; no public proxies were contacted.
- R8 release smoke covered imports, manual refresh, persisted reports, native
  VPN start/clean stop and light/dark/AMOLED rendering on both APIs.
- All six debug/release core hashes and sizes match the pinned artifacts;
  EN/RU resources and sanitized official XTLS fixture hashes were checked.
- Physical ARM and root/TProxy hardware remain unverified. Full results and
  portability limits are in [the verification report](docs/verification-2026-11-27.md).

## 1.3.7

### Fixed
- Subscription UA fallback now lands on the RICHEST channel: panels
  (Remnawave et al.) serve a full Xray config with a balancer and thousands
  of routing rules to the Happ tier — the app stopped at the first grouped
  (Mihomo-tier) channel and silently lost all of it
- Converter: a Remnawave-style subscription item with remarks and multiple
  real outbounds converted only the first node — the rest were silently
  dropped (found by the new on-device instrumented test)

### Added
- Xray→mihomo parameter portability sweep: streamSettings method alias
  (raw/websocket), mux→smux (vision-safe), kcpSettings→mkcp-opts (mihomo
  dropped the legacy kcp-opts key), sockopt.dialerProxy, root-level
  allowInsecure, legacy xtls security, xhttp extras
- sing-box→mihomo sweep: ssh and socks outbounds, packet-encoding,
  hysteria2 up/down, wireguard reserved+mtu
- On-device instrumented verification of the subscription UA fallback
  (MockWebServer serves all three UA-tier channels; the real repository
  stack must land on the richest one)

### Security
- Provider host redacted from the compatibility research docs
- Hiddify bench fixtures no longer carry real-shaped ed25519 private keys

## 1.3.6

### Fixed
- ANR on real devices: HWUI spot-shadow tessellation of the concave cookie
  morph path (stitchConcaveRings) wedged the RenderThread for minutes — the
  UI froze ("Приложение не отвечает") while the VPN itself kept running.
  Shadow removed from the morph button (depth comes from the pulse rings)
- A subscription/link list starting with an `awg://` line was not recognized
  as a URI list (the parser knew the scheme, the detector didn't) and fell
  through to "unknown format"
- "All sites" (global) mode: the GLOBAL selector is now pointed at the user's
  node when switching to global, when starting already in global, and when
  picking a node in global mode — previously it stayed on the first config
  proxy (often dead), so global mode looked broken while "Smart" worked
- Node selections now survive service restarts (profile.store-selected)
- Local profile import: WireGuard/AmneziaWG .conf files (and share-link/JSON
  files) are converted on import and actually added — the converter previously
  emitted a bare proxy map that failed validation, so the profile silently
  never appeared
- "Tunnel taken over" notification when another VPN app revokes our tunnel
  (users running a second client saw a silent disconnect)

### Added
- User site rules: a dedicated "Site rules" screen (Settings → Routing) —
  domains (or a bare TLD like `ru`) that always connect directly, winning over
  subscription rules in Smart mode
- Add-profile "Local file" now opens a file picker and imports WireGuard/
  AmneziaWG .conf, share-link lists, Xray/sing-box JSON or Clash YAML
- Custom color schemes: accent picker (Settings → Appearance) + Material You
  palette styles (TonalSpot, Vibrant, Expressive, FruitSalad, Neutral, Rainbow,
  Fidelity, Content, Monochrome) — the whole scheme is generated from the
  picked tone (material-kolor)

### UI (M3 Expressive)
- Cookie-morph hero button: rounded square at rest, 12-lobed cookie while
  protected (graphics-shapes morph, no Surface-shape limits)
- Screen motion rewritten to M3E kinematics: asymmetric parallax push for
  detail screens (half-duration fade behind the slide), tab switches as
  parallax without scale
- Add-profile form is a bottom sheet now; ping badge timeout state is neutral

## 1.3.5

### Security (property-based fuzzing)
- CR/LF injection guard: URL-decoded node names from subscriptions can no longer
  carry control characters into the YAML config or log lines (found by mutation
  fuzzing, ParserPropertyTest — 600-iteration no-throw / no-injection / no-silent-
  loss invariants over every share-link scheme and mutated YAML/JSON payloads)
- The Hiddify expiry pseudo-link marker is now recognized in any scheme (was
  trojan-only and leaked through as a garbage node)

### Compatibility
- Reverse-engineering notes for Happ 4.9.0 and Incy 3.9.8 documented
  (docs/reverse-happ-incy.md): both are Xray-core clients; deep-link scheme
  inventory, header inventory, Incy's hwid registration + Appwrite backend

### i18n & docs
- README is English-primary with a full Russian version (README.ru.md);
  compatibility research, roadmap and reverse notes translated to English
  (Russian originals preserved as .ru.md)
- Locale-aware date formatting; ASCII fallbacks in connection test results

### UI (Material 3 Expressive pass)
- Dashboard hero: press squeeze + state-differentiated ring motion
  (connecting pulse / connected breathing / disconnecting spin-down)
- Servers: unified latency grading (green ≤200 / amber ≤500 / red), animated
  node selection, expressive empty state
- Settings: unified section rhythm, translucent theme-tinted accent chips
  (fixes heavy dark patches in the light theme), whole-row press feedback
- Brand palette is the default on fresh installs (Material You stays a toggle)

### Build
- Geo databases verified against the .sha256sum published in the same
  MetaCubeX release (routing-integrity; corruption caught, upstream
  republishes self-heal)
- GitHub Actions pinned by commit SHA

## 1.3.4

### Hardening (external supply-chain review round 2)
- Zero cleartext probe URLs in the app: latency/probe defaults and fallbacks are
  https end-to-end; the legacy https→http downgrade for the Cloudflare endpoint
  and the stored test URL is removed
- GitHub Actions pinned by commit SHA (workflows + core repo)
- Release builds without KEYSTORE_* are truly unsigned (were silently debug-signed)
- Honest provenance: Trust & threat model in README; review reframed as
  AI-assisted internal, not an independent audit
- Bench fixtures: real VPS IP replaced with RFC 5737 documentation IP;
  provenance notice added; mihomet/core gained a LICENSE file and SHA-pinned,
  manifest-signing CI (CORE_MANIFEST_KEY secret)

## 1.3.3

### Panel-format conversion — full coverage
- Xray JSON: flat vless/vmess settings (3x-ui export) now parse (were silently
  dropped); two-level vnext[i].users[0].id structure respected; hysteria v1 kept
  as hysteria (not mislabeled hysteria2); http/socks outbounds mapped; TCP+http
  obfs → http-opts; httpupgrade-opts; kcp-opts (mtu/seed/header); grpc
  multi-mode; WS early-data + all headers; TUIC v5 full params
- sing-box: httpupgrade is its own network (was folded into ws); multiplex →
  smux; anytls/shadowtls/http outbounds; hysteria v1 password + bandwidth;
  TUIC both congestion field spellings; ss plugin_opts parsed into
  plugin-opts map
- URI list: xhttp/httpupgrade/kcp/tcp-obfs params; vmess scy cipher;
  ss2022 SIP002; hysteria2 mport/obfs; snell obfs-host; SIP003 plugins
  (simple-obfs, v2ray-plugin)
- Content-aware UA fallback: the chain keeps walking while responses come back
  without proxy-groups and prefers the first grouped response — panels that
  serve bare URI lists to unknown clients (Remnawave-type) now yield their
  groups without any panel-side changes
- Dropped outbounds always warn (no silent losses); PanelConversionCoverageTest
  walks 32 fresh fixtures from all 7 bench panels
- Hysteria v1 bandwidth fallbacks: automatic `50 Mbps` upload / `100 Mbps` download
  defaults across runtime config generator and converters (SingBox, Xray, URI list)
  when panel templates omit `up`/`down`, preventing fatal Mihomo core parse crashes

### UI
- Servers screen: expressive empty state (icon + hint, both locales)
- Brand palette is the default again — Material You wallpaper tones were hiding
  the designed identity on Android 12+ (toggle stays for Material You fans)

## 1.3.2

- Notification layout: active profile name in title, duration timer in native header subText, live speed (↓ / ↑) on a dedicated line with non-breaking spaces preventing mid-unit wrapping
- Notification performance: added setOnlyAlertOnce and paused updates when screen is turned off for battery savings
- Network handover: seamless transitions (Wi-Fi ↔ LTE, LTE ↔ LTE, Wi-Fi ↔ Wi-Fi) without dropping connections on RSSI changes
- Quick Settings tile: enlarged 5-node route glyph to 21.5dp; tap opens client directly; fixed long-press intent resolution (CATEGORY_DEFAULT)
- Launcher icon: scaled foreground safe area to standard 40dp (0.72x) matching Android system grid
- Edge-to-edge UI: eliminated double status-bar and navigation-bar padding (no wasted space at top/bottom of screens)
- Material 3 Expressive motion: directional Shared-Axis X page transitions
- Proxies: protocol transport badge (VLESS, Reality, TLS, WS, gRPC, QUIC) + parallel ping with progressive updates
- Balancers: resolved multi-node outbounds in Happ Xray subscriptions and removed phantom nodes from server list
- Logging: configurable log levels + continuous background logging toggle
- Subscriptions: auto-update interval selection in dropdown menu (1h, 6h, 12h, 24h)
- Core memory usage: fixed WebSocket streaming from Mihomo core

## 1.2.1 — external audit recheck (hardening wave 2)

### Root / firewall
- Per-command verification of root shell results, TPROXY post-check,
  mode-switch serialization, atomic OEM rule publishing (recheck N03/N04/N06)

### Security
- Subscription data (URL, headers) is encrypted BEFORE any disk write;
  keyring add/remove results surfaced to the UI (recheck N07)
- Conservative Keystore encryption gate + typed encrypt failures — a refused
  encryption never leaves a half-written store behind

### Docs
- Root-mode DNS interception path documented (N08); AGENTS.md refresh

## 1.2.0 — external audit response (hardening)

## 1.3.1

- Whitelist refinements: keys the app always enforces itself (`allow-lan`,
  `mixed-port`, `mode`, `log-level`, ports, controller, secret, …) are now
  dropped **silently** — routine panel configs no longer produce scary
  "key removed" warnings; genuinely dangerous drops (listeners, tunnels,
  external-ui, …) still warn
- Refresh snackbar wording: "(пропущено элементов: N)" → "(предупреждений: N)"
- (Fix release-gate pipefail bug shipped in 1.3.0 tag reload)
- Built-in auto-balancer: subscriptions without any balancing group now get a
  synthesized AUTO url-test group (mihomo probes nodes and fails over natively);
  node pool is customizable via exclusions (Settings → Advanced), optional
  "prefer AUTO by default" for panel select-groups; panel balancers always win

## 1.3.0

### Security (external audit wave 1 + 3 — all 24 findings closed)
- Deep-link import now requires explicit confirmation (payload + source + profile name);
  panel behavior headers (auto-select / per-app routing / root-mode switch) apply only after
  an explicit consent dialog; `mihomet://` control links are no longer reachable from browsers
- Core updater: only `mihomet/core` releases, RSA-4096 signed manifest (signature → sha256 →
  size → `mihomo -v` from the new binary), atomic install with backup and rollback
- ConfigGenerator keeps a whitelist of profile keys — `listeners` / `tunnels` / `external-ui`
  from a hostile profile are dropped with visible warnings
- Probe core uses a per-run random secret and an ephemeral port; all HTTP clients release
  their engines (no leaks on settings changes)
- Typed error codes instead of user-facing Russian literals in core/data layers

### Features
- Per-subscription custom HTTP headers (encrypted at rest, editor in the profile card)
- Global subscription identity settings: custom User-Agent, x-hwid on/off + override
- Free-form MTU (1280–65535) and TUN stack selection (gVisor / system / mixed)
- In-app language picker (per-app locales, Android 13+)

### Reliability & build
- Dependencies refreshed (Compose BOM 2026.06, Room 2.8.5, Koin 4.1.1, AGP 8.13.2,
  compileSdk 37 / targetSdk 36); weekly dependency-update CI job
- Per-ABI APK splits (~2× smaller install); shotgun R8 keeps removed and verified by a
  signed-release emulator smoke test (real VPN connect, zero stripped-code crashes)
- Honest ICMP: system `ping` with a distinct "unavailable on this device" state
- God files split (VPN service, settings screen, config converter); typed conversion warnings
- CI: Android Lint + detekt (baselined), emulator matrix (API 29/35) with 14 instrumented tests
- Fixed: YAML editor crashed on every profile (text highlighter offset mapping)

### Hardening (external audit response)
- All P0 findings fixed: Keystore lifecycle, non-root TUN (patched core),
  firewall whitelist semantics, fail-closed profiles, local proxy listener
- Root: readiness gate + full rollback (firewall/Private DNS/OEM chains),
  watchdog stability window; OEM firewall chain snapshots restored
- VPN: TUN-attached readiness gate (connected only when the tunnel is real),
  exit-branch ownership and cleanup, mode-switch serialization
- Firewall: DNS hijack covers TCP:53, policy-rule purge filtered by our fwmark,
  sysctl backup/restore, killall replaced with path-specific matching
- Subscriptions: streamed download with hard byte cap (works without
  Content-Length), semantic profile validation + atomic writes,
  worker refresh validated too
- Honest DNS policy disclosure; updater scope disclosure (root daemon only);
  Happ crypto keyring values encrypted

### Core
- Core releases moved to the dedicated **mihomet/core** repository
  (patched mihomo v1.19.33, Tropa-derived non-root TUN fix); binary retargeted
  to `ANDROID_PLATFORM=android-26` — fixes a silent exit on Android 8–13
- OEM firewall chain save/restore + per-brand setup hints (OnePlus/Realme/ColorOS)

## 1.1.1 — widget & reliability

- Home-screen widget: status + one-tap toggle (RemoteViews, 30-min refresh)
- Connection & memory stats on the dashboard; log export/share
- Battery-optimization prompt (once per install), `allowBypass` and
  HTTP-proxy-through-VPN options

## 1.1.0 — ecosystem compatibility & reliability

### Happ / Incy ecosystem
- One-tap import deep links: `happ://add|routing|crypt`, `incy://add|import|crypt1|onadd|autorouting`,
  `clash://install-config` (+clashmeta/flclash), `v2rayng://install-sub`, `sing-box://import-remote`,
  share-target, and VPN control links (`incy://connect|disconnect|toggle`)
- Honest `Mihomet/` User-Agent (MIHOMO tier on SRR panels) + `x-hwid` device header
- Panel behavior headers applied: `subscription-autoconnect`, `per-app-proxy-mode/list`, `tun-mode`
- Encrypted subscriptions (Happ AES-128-GCM, `encrypt-tag`) with a client-side keyring
- `profile-title`, `New-Url`/`Fallback-Url` auto-migration, `Subscription-Userinfo` quota + expiry
- Background auto-refresh by `profile-update-interval` (WorkManager)

### Core
- Patched mihomo v1.19.33 core (Tropa-derived fix) — non-root TUN no longer fails on
  `/data/system/packages.xml`; core built in CI from the published patch (sha256-pinned)
- Firewall: whitelist semantics fixed (selected apps were going DIRECT), IPv4/IPv6 mark
  symmetry, symmetric teardown; packet-routing simulator tests
- Fail-closed on invalid profiles with last-known-good fallback
- Unauthenticated mixed-port listener removed from the runtime config

### Reliability & security
- Secrets encrypted at rest (AndroidKeyStore AES-256-GCM, Room v5)
- Keystore key lifecycle fixed (reuse, no regeneration per process)
- Core and root-daemon watchdogs with backoff restarts; readiness gate before "connected"
- Always-on VPN handling (`onRevoke`, system restart), screen-on gated speed updates
- Mode switching serialized; core updater rollback prevented

### UI
- Neutral "Layers" brand logo (adaptive icon, themed icons, splash), QR for subscriptions
- RU/EN full localization incl. converter warnings, YAML syntax highlighting
- Advanced overrides: unified-delay, tcp-concurrent, log-level, sniffer
- Autostart on boot, TUN stack/MTU/bypass-LAN settings, live-traffic tweaks

## 1.0.0 — first public release

### Core & security
- Mihomo core v1.19.33 downloaded at build time with pinned sha256 (binaries are not in git)
- Random controller secret generated on first launch; REST API bound to `127.0.0.1` only
- LAN access disabled (`allow-lan: false`), DNS listener on `127.0.0.1`, `allowBackup=false`
- `networkSecurityConfig`: cleartext HTTP forbidden in release (localhost excepted)

### DNS for Russia-restricted networks
- DNS presets classified: plaintext RU / encrypted RU / global (blocked from RU)
- Bootstrap and proxy-server-nameserver pinned to RU-reachable resolvers;
  global DoH choices get an automatic plaintext fallback
- Fixed a tproxy DNS loop: core's own queries bypassed into the tunnel chain

### Subscriptions
- Universal converter: Base64 URI lists, Clash YAML, sing-box JSON, Xray JSON and
  share links — VLESS (Reality/Vision), VMess, SS (incl. SS2022 plain-userinfo),
  Trojan, Hysteria 1/2, TUIC, SSH, Snell, WireGuard; IPv6 hosts
- Fixtures from real panels: Marzban, Marzneshin, 3x-ui, S-UI, Remnawave, Hiddify
  (`PanelsSubscriptionTest` — no node may be lost silently)
- Happ/Incy ecosystem: honest `Mihomet/` UA + `x-hwid` device header,
  `profile-title`, `New-Url`/`Fallback-Url` migration, `Subscription-Userinfo` quota
- Background auto-refresh by `profile-update-interval` (WorkManager, Room v3)
- One-tap import deep links: `happ://`, `incy://`, `clash://`, `clashmeta://`,
  `flclash://`, `v2rayng://`, `sing-box://` and "Share → Mihomet";
  VPN control links (`incy://connect|disconnect|toggle`)
- Non-silent conversion warnings (localized at display time)

### Reliability
- Core watchdog: automatic restart with backoff on crash (VPN + root daemon)
- Always-on VPN: system service restart and `onRevoke` handled
- Root firewall: stale policy-routing rules purged (fixed blackholed DNS)
- Traffic/log WebSockets auto-reconnect; ping concurrency capped

### UI (Material 3 Expressive)
- New brand logo (M-route monogram) with themed/monochrome icon and splash screen
- Full RU/EN localization; live speed in the notification (screen-on gated)
- Subscription quota bar and expiry date; themed snackbars; edge-to-edge
- Advanced overrides: unified-delay, tcp-concurrent, log-level, sniffer
