# Compatibility with the Happ / Incy / CMFA / FlClash ecosystem

*Russian version: [compatibility-research.ru.md](compatibility-research.ru.md)*


## Report-only follow-up (2026-11-30)

A second 1.3.8 diagnostic report contains 96 source nodes, 49 imported nodes,
46 duplicates and one rejected node. It contains schema paths, not the source
configuration, so it cannot establish whether each duplicate or rejection was
correct. The 509-rule count in that version also includes alternative policies;
it must not be interpreted as 499 rules lost from the selected policy.

- Xray `sockopt.tcpFastOpen` maps to the pinned core's per-proxy `tfo`.
  Booleans and signed queue sizes retain their enabled/disabled meaning; zero
  leaves the socket default alone. Synthetic tests cover mapping, invalid values,
  connection identity and bundled-core acceptance.
- `tcpKeepAliveIdle`/`tcpKeepAliveInterval` are per outbound in Xray but only
  global in the pinned Mihomo. Copying one node's values to every connection is
  not equivalent; these fields remain reported.
- The pinned VLESS/VMess/Trojan TLS options do not expose Xray's
  `enableSessionResumption`, and its Reality client has no Xray `spiderX`
  crawler setting. These remain explicit losses, not reasons to hide the node.
- `unmapped` deliberately replaces unknown source keys to avoid credential leaks.
  It cannot be diagnosed further without the separately confirmed source export.

References: pinned Mihomo `adapter/outbound/base.go`, `config/config.go`,
`component/tls/reality.go`; Xray 26.10.31 `infra/conf/transport_sockopt.go`,
`transport/internet/tls/config.go`, `transport/internet/reality/reality.go`.

## Converter corrections (2026-11-30)

The conversion target remains **Mihomo v1.19.33**, not the current wiki's full feature set.
The reference Xray parser is v26.10.31. Public client fixtures cover multiple protocol
and panel shapes; a subscriber's payload is a regression input, not a format specification.

- Deduplicate equivalent connection options, not endpoint addresses or display labels.
  Different authentication, transport paths and TLS identities remain separate nodes.
  The Servers screen shows actual nodes across groups; groups are not extra servers.
- Match Xray alias precedence: `domains` replaces `domain`, `sourceIP` replaces `source`.
  A specified but unresolved `outboundTag` must not fall through to `balancerTag`.
  `domainMatcher: linear/hybrid` is a lookup choice, not a missing match condition.
- Inverted custom IP sets and inverted GeoIP sets are independent matcher groups in
  the reference Xray source. Negative custom CIDRs retain their address-family guard.
- WireGuard always emits a `peers` list, even with one peer: the pinned Mihomo shortcut
  otherwise replaces restricted allowed IPs with default routes. Xray hexadecimal and
  URL-safe Base64 keys normalize to standard Base64. Different per-peer keepalives
  cannot be represented by Mihomo's single global value and are reported.
- Nested fallback groups preserve a fallback candidate, but differ from Xray's
  observatory semantics; the conversion report explicitly marks the approximation.
  `random` and `leastLoad` are also approximations, not exact mappings.
- UA fallback retries failed HTTP requests or unusable payloads only. The first
  valid conversion is kept with its own source, headers and warnings; more groups
  or routing rules do not make another panel response universally preferable.
- Request identity is profile-local. Existing global UA/HWID overrides migrate to
  existing remote profiles transactionally before the legacy settings are cleared;
  explicit profile overrides win. A failed migration preserves the old values.
  An empty `x-hwid:` suppresses device identity for that profile.
- Happ response-body decryption remains an optional compatibility path. Its key
  editor is collapsed in Advanced; it does not select a subscription's format.

References checked against source, with implementation details taking precedence
where the rolling documentation differs:

- [Xray routing documentation](https://xtls.github.io/config/routing.html)
- [Xray v26.10.31 routing parser](https://github.com/XTLS/Xray-core/blob/v26.10.31/infra/conf/router.go)
- [Xray v26.10.31 IP matcher](https://github.com/XTLS/Xray-core/blob/v26.10.31/common/geodata/ip_matcher.go)
- [Xray v26.10.31 WireGuard configuration](https://github.com/XTLS/Xray-core/blob/v26.10.31/infra/conf/wireguard.go)
- [Mihomo WireGuard documentation](https://wiki.metacubex.one/config/proxies/wg/)
- [Mihomo v1.19.33 WireGuard implementation](https://github.com/MetaCubeX/mihomo/blob/v1.19.33/adapter/outbound/wireguard.go)
- [XTLS public client examples](https://github.com/XTLS/Xray-examples) (pinned origins in `xray-public/sources.json`)
- [Sub-Store parser](https://github.com/sub-store-org/Sub-Store/blob/master/backend/src/core/proxy-utils/parsers/index.js)
- [subconverter](https://github.com/tindy2013/subconverter) and
  [xray2mihomo jq converter](https://github.com/Medium1992/mihomo-proxy-ros/blob/main/www/cgi-bin/xray2mihomo.jq)
  are comparative examples, not authorities for cross-core equivalence. In particular,
  taking only the first server/user or flattening independent routing policies loses semantics.

Native `-t` tests prove that a configuration is accepted. Only isolated loopback
traffic tests establish the exercised protocol/transport's actual wire behavior;
no claim of universal Xray/Mihomo equivalence follows from either test suite.

## Xray/Happ conversion update (2026-11-27)

- Focus: Xray JSON/JSONC, outbound/config arrays and Happ arrays. Native
  Clash/Mihomo is retained with validation and mandatory app safety overrides;
  additional sing-box portability work is deferred.
- Tags are scoped per configuration. All server/user variants are considered,
  equivalent connections are deduplicated without merging different credentials,
  and balancer selectors match prefixes. Broken or cyclic dependencies are
  excluded with a report.
- Routing preserves source order, AND between fields and OR within a field.
  A rule with an unsupported condition is skipped as a whole; it is never widened
  by keeping only the recognized conditions. For a Happ array, one routing policy
  is selected (balancer configuration, then largest rule set); other policies are
  explicitly reported rather than concatenated into contradictory global rules.
- Xray Mux is not sing-box smux. VLESS KCP and security checks unsupported by the
  pinned core cannot be claimed as equivalent working nodes. Nonportable DNS,
  routing options and balancer approximations are visible in the saved report.
- Reports persist counts and schema paths in Room v6 without source payloads or
  credentials. No usable converted nodes means rejection, preserving the current
  profile. Import and refresh use the same conversion/persistence path.
- UA fallback validates every candidate, prefers rich routing/balancing content,
  and continues after a partial rich conversion; a later cleaner rich response
  replaces both the configuration and its associated metadata.
- Public fixture provenance is in `app/src/test/resources/xray-public/sources.json`
  (official XTLS examples pinned to a commit). API 35 tests verify these outputs
  with the bundled core's `-t`, real HTTP/Room persistence and confirmed UI import.
  The optional `scripts/test-xray-loopback.py` is for actual local wire tests;
  a successful configuration check alone does not establish wire compatibility.
- Reality conversion enables the pinned core's `support-x25519mlkem768` option
  and supplies Xray's default Chrome fingerprint when absent. The isolated wire
  suite covers both Xray 26.10.31 and 25.3.6. Its fallback TLS endpoint explicitly
  negotiates X25519, TLS 1.3 and H2 so it also meets the older Reality server's
  target requirements. Native YAML keeps its original settings.
- Separate XHTTP download streams explicitly reset inherited TLS, Reality,
  certificate bypass, path, headers and reuse settings. Only their active
  security block applies. Nonportable trust/pinning requirements reject the
  affected node, preserving compatible siblings. XMUX maps include every field
  required by the native decoder, including defaults for omitted fields.
- XHTTP `extra` replaces optional outer settings, as in Xray; outer host/path/mode
  retain precedence. Modern `sessionID*` fields map to native `session-*` keys.
- The pinned core's DOMAIN-REGEX uses `regexp2` with ignore-case enabled, not Go's
  `regexp`. Converted expressions explicitly restore case-sensitive matching,
  normalize named groups and literal parentheses for the native logical-rule
  parser, and preserve regex commas. Known incompatible quoting, POSIX classes,
  ungreedy flags and Unicode script properties are reported as unsupported
  rules; Unicode general categories remain supported.
- Current flat Trojan/Shadowsocks/HTTP/SOCKS settings retain authentication;
  HTTP CONNECT headers, independent WebSocket `host`, HTTPUpgrade headers and
  gRPC `user_agent` are mapped. Malformed server/user/config array entries are
  counted, malformed active stream blocks reject the affected node, and
  malformed rule lists skip the whole rule. Unmapped fields are reported without
  persisting arbitrary source keys, which may themselves contain credentials.
- The controlled wire suite now has 16 cases against each of Xray 26.10.31 and
  25.3.6, including flat settings with authentication and HTTPUpgrade. It checks
  that the destination actually received every named HTTP request.

Protocol references for these regressions:
- [Xray 26.10.31 stream and XHTTP configuration](https://github.com/XTLS/Xray-core/blob/v26.10.31/infra/conf/transport_method.go)
- [Reality revision used by Xray 26.10.31](https://github.com/XTLS/REALITY/blob/83f621788ca8/tls.go)
- [Mihomo 1.19.33 Reality client](https://github.com/MetaCubeX/mihomo/blob/v1.19.33/component/tls/reality.go)
- [Mihomo 1.19.33 XHTTP option decoding and inheritance](https://github.com/MetaCubeX/mihomo/blob/v1.19.33/adapter/outbound/vless.go)
- [Mihomo 1.19.33 DOMAIN-REGEX](https://github.com/MetaCubeX/mihomo/blob/v1.19.33/rules/common/domain_regex.go)

Earlier dated observations below describe the behavior and panel responses at
the time of the study, not a promise of complete cross-core equivalence.

> Research results (sources: FlClash `chen08209/FlClash`, CMFA `MetaCubeX/ClashMetaForAndroid`,
> Happ dev-docs `HappDev/happ_su`, Incy docs `INCY-DEV/incy-docs`, panel implementations
> `MHSanaei/3x-ui internal/sub/happ.go|incy.go`, Remnawave SRR presets).

## Deep-link schemes (support in mihomet: `core/DeepLinkParser.kt`)

| Scheme | Format | Status |
|---|---|---|
| `clash://install-config?url=&name=&type=url&update-interval=` | CMFA/FlClash, host must be exactly install-config | ✅ |
| `clashmeta://…`, `flclash://…` | same as clash | ✅ |
| `v2rayng://install-sub?url=` | v2rayNG | ✅ |
| `sing-box://import-remote?url=` | SFA | ✅ |
| `happ://add/<base64-payload>` | one-tap node add | ✅ |
| `happ://routing/add|onadd/{base64-JSON}` | routing profile (GlobalProxy, DirectSites…) | ✅ (onadd = import + activate) |
| `happ://crypt4/`, `crypt5/` | encrypted link that hides the subscription URL | passed through; the link envelope is not decrypted, and the response keyring does not apply |
| `incy://add/<url>`, `incy://import/{data}` | Incy | ✅ |
| `incy://crypt1/<payload>` | base64url(iv‖ct‖tag) | passthrough (warning) |
| `incy://connect|disconnect|toggle`, `mihomet://start|stop` | VPN control via link | ✅ (MainActivity.handleControlLink) |

## Cats VPN (<redacted-remnawave-host> — Remnawave + Happ HWID gating), 2026-11-01

The panel routes content based on **two headers at once** — reproduced with curl:

| Request condition | What the panel returns |
|---|---|
| `User-Agent: Mihomet/*` **without** `x-hwid` | 732 B — fake placeholder nodes: `vless://…@0.0.0.0:1#❌ Данное приложение не поддерживается` / `#✅ Включите HWID в настройках Happ` |
| `Mihomet/*` + valid `x-hwid` | ~11 KB — **base64 URI list** (real vless nodes). There are never any groups in this format → the app builds a fallback PROXY group |
| `ClashMetaForAndroid/*` / `clash-verge/*` + `x-hwid` | ~11 KB — **Clash YAML** with a single `→ Remnawave` group (select, all nodes) |
| `Happ/*` + `x-hwid` | ~180 KB — Happ format |

Conclusions: (1) hwid is mandatory — without it any UA gets the placeholder stubs;
(2) the UA determines the **response format**: unknown clients get a URI list,
Clash clients get YAML; (3) the panel templates currently contain no
url-test/load-balance groups at all (the "auto-balancer" disappeared on the panel
side, not in the client). For a panel that requires a different response format, set `User-Agent` in that
profile’s headers. This dated observation about one panel is not a global default.

## Headers sent/read by Happ and Incy

- **UA**: Happ sends `Happ/<ver>`, Incy sends `INCY/<ver>/<platform>`. SRR panels (Remnawave
  Subscription Response Rules) match the UA and return `XRAY_JSON` / `MIHOMO` / `SINGBOX` /
  `XRAY_BASE64` / HTML. mihomet sends an honest `Mihomet/<ver>` first (lands in the MIHOMO tier),
  followed by Happ/sing-box/ClashMeta/v2rayNG UA fallbacks.
- **`x-hwid`** (alnum 10–64) — device binding for connection limits (SHA-256 of ANDROID_ID).
- Happ headers: `profile-title`, `profile-update-interval`, `subscription-userinfo`,
  `New-Url` / `Fallback-Url` (automatic subscription relocation), `ProviderID`, `Sub-Info-Color`,
  `Subscription-Always-Hwid-Enable`, `Tun-Mode`, `Per-App-Proxy-Mode/List`, `encrypt-tag`.
- Incy adds: `support-url`, `announce-url`, `banner-*`, `sort-order` (`base64:<…>`),
  `fragmentation-*`, `noises-*`.
- Separate response-body encryption: handled only when the response has `encrypt-tag`, the URL supplies a key ID, and the provider has supplied the corresponding key out of band. This optional provider-specific keyring is unrelated to `happ://crypt4/` / `crypt5/`; ordinary subscriptions do not need it.

## Borrowed patterns (FlClash / CMFA) — already in mihomet

- own-uid exclusion in the VPN builder (`addDisallowedApplication(packageName)`) ✅
- Stop button in the notification ✅
- `setUnderlyingNetworks` + NetworkCallback on network change ✅

## Roadmap (from the TOP-8 research)

1. ✅ Deep-link import (see the table)
2. ✅ Core watchdog (auto-restart with backoff, 3 attempts)
   Attribution: non-root TUN core patch taken from Tropa (nvsbunny/tropa,
   tools/mihomo-android-nonroot.patch @ v0.2.5) — the mihomet/core repo,
   GPL-3.0-compatible. VERIFIED on API 35 emulator (non-root): TUN adapter up
   (no packages.xml error), real app traffic routed via the selected proxy node
   (mihomo.log: [TCP] … match Match using → Remnawave[🇫🇷]).
   API-LEVEL MATRIX (emulator): API 26 minSdk ✅ (TUN up + routed traffic + deep-link
   import), API 29 ✅ (TUN up), API 35 ✅. Found+fixed by the matrix: the first patched
   build targeted NDK API 34 and silently exited on Android 8-13 — rebuilt targeting
   android-26 (core-v1.19.33-mihomet.2). Audit tails closed:
   readiness-gate before 'connected', watchdog stability reset, mode-switch
   serialization + root-firewall cleanup on VPN start, updater rollback guard,
   empty-whitelist semantics + own-package loop guard, YAML highlighting.
3. ✅ Honest UA `Mihomet/<ver>` + `x-hwid` + profile-title / New-Url
4. ✅ Builder: `setBlocking(false)`, `setMetered(false)`, `setConfigureIntent`
5. ✅ `FOREGROUND_SERVICE_IMMEDIATE` + core watchdog (auto-restart ×3) + Always-on (null-intent restart, onRevoke) + root-daemon watchdog (10s monitor, backoff ×3) + automatic subscription refresh per update-interval (WorkManager)
6. ✅ Network change → reconnect core connections (UnderlyingNetworkTracker: setUnderlyingNetworks + closeAllConnections), screen-on speed refresh (VpnNotificationController screenStateReceiver)
7. ✅ Always-on VPN + `onRevoke` graceful (MihometVpnService: onStartCommand null-intent restart + onRevoke cleanup)
7.5 ✅ Additionally implemented (morning session + waves from the repeat audit):
   - Fixed: iptables whitelist inversion, IPv6 mark 20/25 by family, fail-closed
     on an invalid profile + last-known-good, mixed-port removed, Keystore lifecycle,
     readiness gate (/configs tun.enable), OEM chain save/restore, updater rollback.
   - In progress (wave A): firewall DNS-hijack for TCP:53 + unified empty-whitelist,
     VPN exit-ownership/cleanup, root readiness + rollback, watchdog stability window.
   - Wave A (done): firewall DNS-hijack for TCP:53 + unified empty-whitelist,
     VPN exit-ownership/cleanup, root readiness + rollback, watchdog stability window.
   - Wave H (in progress): services (missing selected-profile file = fail-closed,
     semantic validation before start, per-app actually-added packages,
     serialization of root start/stop, VPN last-good regeneration), atomic
     OEM snapshot (tmp+mv, flush gated), conservative Keystore gate (enc1: in
     DataStore/Room/keyring), encrypt throws instead of silently falling back to plaintext.
   - Remainder (P2): DoH UI disclaimer, updater scope disclosure ready (partially),
     subconverter, JS-override — in TODO.
 Desktop widget (status+toggle),
    autostart on boot (last successful mode), TUN stack/MTU/bypass-LAN (CMFA
    additive pattern), subscription QR code, 20 MB body streaming limit, log export/sharing,
    memory/connections on the dashboard. N3 in progress: battery prompts, allowBypass, HTTP proxy
    via VPN.
8. ◐ Override layer on top of the profile: the basic typed version is done (unified-delay / tcp-concurrent / log-level / sniffer in Settings → Advanced, taking priority over the profile); the per-profile override patch is done (Room v4 `overridePatch`, YAML fragment in the profile menu, deep merge into the runtime config BEFORE the mandatory settings — the app's allow-lan/ports/DNS always take priority). Remainder (L): full dns block (nameserver-policy, fake-ip-filter-mode), per-protocol sniffer, JS scripts like in FlClash.

## Overnight bench sync (2026-11-02) — format coverage and fixed gaps

Fixtures re-captured from all 7 panels (fresh containers), added
`PanelConversionCoverageTest`: 32 fixtures × (nodes/groups/warnings) — table in the test.

Fixed in `XrayJsonConverter`:
1. **Flat vless/vmess form from 3x-ui** (`settings = {address, port, id, flow}` without
   `vnext[]`) — used to be dropped silently (4 outbounds → 2 nodes, 0 warnings). Both
   forms are now parsed; the node `id` is taken from `vnext[i].users[0]` (two-level
   structure — do not flatten!).
2. **Hysteria v1 is no longer masked as hysteria2** — a separate branch with
   `up`/`down`/`password`/alpn h3 (mihomo supports v1 natively).
3. **Silent losses are forbidden**: an unparsed outbound → `ProxyParseError` warning;
   service protocols (freedom/blackhole/dns/dokodemo-door/api) are skipped without noise.

Verified and left as-is:
- sing-box: ssh/naive/mieru outbounds do not map to mihomo (no such types) — they end up
  in warnings (Hiddify sing-box: 42/50 nodes + 8 warnings — correct).
- Hiddify URI schemes: snell/ssh/wg/hysteria/hy2/tuic — the parser supports snell and wg;
  mierus/snell duplicates and ssh end up in warnings.
- Sub-Store returns `raw-uris` without groups for all targets — expected (a group-less pool).

Content-aware UA fallback (`SubscriptionContentChoice` + the chain
`[Mihomet, mihomo/v1.19.33, Happ, sing-box, ClashMeta, v2rayNG]`): the first response
with nodes+groups stops the chain; a group-less response is kept as a fallback
while attempts continue. The decision is extracted into a pure object
(`SubscriptionContentChoiceTest`, 7 tests) — the repository cannot be constructed on the JVM.
