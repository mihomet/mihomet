# Compatibility with the Happ / Incy / CMFA / FlClash ecosystem

## Pre-release parser review — 2026-12-06 (Unreleased)

Four focused regressions failed before the fixes and now pass:

- Xray balancer diagnostics preserve known schema names (`costs`, `baselines`,
  `expected`, `maxRTT`, `tolerance`) but replace arbitrary setting names with
  `unmapped`. Unknown keys and cost-match values never enter the saved report.
- sing-box TLS, Reality and uTLS flags must be JSON booleans. A quoted `"true"`
  cannot pass validation and then be ignored while generating TLS settings.
- Unknown active uTLS fields are rejected for that outbound with a safe
  `tls.utls` issue instead of disappearing without a report.
- Explicit Gecko packet sizes must be JSON integers with a complete, valid
  range. Nulls, strings, arrays and objects cannot silently select core defaults.

Each rejection retains a compatible sibling. The complete local JVM suite
passed **884 tests with no failures, errors or skips**. These guards do not
change the core, certify live Gecko servers or resolve the separately reported
Telegram/TUN reconnections. Native and loopback evidence below remains scoped
to the configurations and revisions recorded for those runs.

Delivery check: signed test build **1.3.10-beta2 / versionCode 22** was built
from `bca9f60ef08b736888b424b32fca816a080b1ce7`. [CI 47559019498](https://github.com/mihomet/mihomet/actions/runs/47559019498)
passed JVM/static/debug checks and 58 instrumented tests on each of API 26/35.
[Signed build 47559019490](https://github.com/mihomet/mihomet/actions/runs/47559019490)
passed APK signature, version, minimum SDK, pinned core SHA-256/size and previous
verified signing-certificate checks. ARM64 APK SHA-256:
`0a8effb1a209584fb4be1cea1431c192b8132da8d0e13ebf01ab08e3f3c54506`.
This is an Actions test artifact, not a public release; the website's stable
1.3.9 download is unchanged. No phone installation or physical VPN/TProxy test
was performed for this delivery.

## sing-box parsing edge cases — 2026-12-05 (Unreleased)

A follow-up added loss-aware handling for malformed outbound blocks and port-hopping inputs:

- Hysteria2 `server_ports` accepts only strings (one value or a string list) that are valid ports or ordered port ranges in `1..65535`. If a Hysteria2 block omits `server_port` but provides a valid range, the converter uses its first port as the required base `port` and retains the full range in `ports`. Invalid types, bounds, and reversed ranges reject only that outbound and point at `server_ports`.
- WebSocket and HTTPUpgrade headers with a single string value are mapped to Mihomo headers. Multi-value arrays are rejected because Mihomo cannot represent them without choosing or combining values.
- Malformed sing-box TLS, Reality, uTLS, and transport object shapes are rejected per outbound, so a broken security block cannot silently become a node without the requested TLS settings.
- Xray Hysteria v1 keeps `auth` and `auth_str` in their distinct Mihomo fields; the old `password` alias is used as `auth-str` only when neither explicit field exists.

The Hysteria2 range behavior is exercised with valid and malformed input, including numeric and mixed-type arrays. These parser tests do not claim a live connection to a Hysteria2 server. Upstream references: [sing-box Hysteria2 outbound documentation](https://sing-box.sagernet.org/configuration/outbound/hysteria2/), [pinned Mihomo v1.19.34 Hysteria2 adapter](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/hysteria2.go), and [pinned sing-box v1.14.7 outbound options](https://github.com/SagerNet/sing-box/blob/v1.14.7/option/hysteria2.go).

## Xray balancers, tiers and costs — 2026-12-05 (Unreleased)

Xray has no `tier` or `fake-node` field in its balancer schema. `selector`
matches outbound tags by prefix, so names such as `TIER1-11`, `TIER1-12` and
`TIER1-13` are ordinary outbound candidates when they match the selector and
pass the observatory filters. Xray does not infer that they are placeholders
from their names; a converter must not drop them by name alone. In the supplied
Xray report, `TIER1-11` is selected and represented as a VLESS outbound.

`costs` belongs to `leastLoad`: its ordered rules match outbound tags (substring
by default, or regex when `regexp` is true), and only the first match is used.
A positive `value` is the weight; otherwise Xray derives it from a number in
the matched text or uses 1. It multiplies the measured RTT deviation by the
square root of that weight when health-ping statistics exist; without those
statistics, it weights the measured delay instead. Larger weights worsen the
rank. Xray filters dead nodes, nodes above `maxRTT`, and—when configured—nodes
above the failure-rate `tolerance`. It orders the remaining candidates, applies
`baselines` and `expected` to determine the eligible top set, then randomly
chooses from that set. Thus `costs` is a selection weight, not a declaration
that a tag is a marker, nor a strict “tier 1 always wins” rule or a measure of
CPU utilization or traffic load.

Mihomo has no equivalent `leastLoad` cost table, baselines, expected-candidate
selection, or the same `maxRTT` and failure-rate filters. The converter keeps
the prefix-selected members, represents `leastLoad` with `url-test`, and reports
each unrepresented `strategy.settings` field at its own path, including
`costs`. This means tag weights on fake/placeholder outbounds are not recreated
as weights in Mihomo; whether a selected placeholder is usable depends on its
outbound data and the target core's health checks. Xray's
`settings.tolerance` is an observatory failure-rate threshold; Mihomo's
`url-test.tolerance` is a latency difference in milliseconds, so the values
must not be copied across. `leastPing` uses zero Mihomo tolerance to avoid adding
the previous fixed 50 ms hysteresis. Xray `roundRobin` now maps to Mihomo
`load-balance` / `round-robin`; `random` remains an explicitly reported
approximation because the target does not provide Xray's random strategy.

Regression tests cover prefix-selected tier-like tags, loss reporting for
`costs` and other `leastLoad` settings, exact `roundRobin` mapping, and the
`leastPing` tolerance. These are
conversion checks, not live balancing or failover tests. Sources: [Xray routing
documentation](https://xtls.github.io/en/config/routing.html), [Xray balancer
schema](https://github.com/XTLS/Xray-core/blob/main/infra/conf/router.go),
[Xray leastLoad strategy](https://github.com/XTLS/Xray-core/blob/main/app/router/strategy_leastload.go),
[Xray cost weighting](https://github.com/XTLS/Xray-core/blob/main/app/router/weight.go),
[Mihomo group documentation](https://wiki.metacubex.one/en/config/proxies/groups/),
and [pinned Mihomo URL-test selection](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outboundgroup/urltest.go).


## Public exporter follow-up — 2026-12-02 (Unreleased)

This pass compares official Xray documentation, the **pinned Mihomo v1.19.34
implementation**, and public Remnawave, 3x-ui and Hiddify exporters. New inputs in
`app/src/test/resources/exporters/` are anonymized template-derived examples, not
production captures. Their README records fixed source revisions and protocol
references. The existing 33 local-panel captures remain unchanged.

- Remnawave VLESS `encryption` is preserved in URI conversion, as it already is
  for Xray JSON and by the core converter. Non-`none` encryption stays part of
  connection identity. Native validation remains authoritative for the detailed
  cryptographic parameter grammar; it must never fall back to plain VLESS.
  Shared structural checks reject malformed algorithm/mode/RTT, key encoding/size
  and padding in URI, JSON and native input while retaining compatible siblings.
  Import-time validation is structural; native `-t` is a separate verification
  step, not an automatic check performed on every profile import.
- REALITY `pqv` in a VLESS URI and Xray JSON `mldsa65Verify` require the same
  verification. The converter preserves a valid key. The selected executable
  must advertise `mihomet.reality.mldsa65-verify` before launch. The legacy
  `core-v1.19.34-mihomet.1` pin cannot enforce it and its native provider drops
  `pqv`. The [loopback test modes](../CONTRIBUTING.md) cover both generations.
- If a node specifies a malformed REALITY verification key, the app reports
  `INVALID_NODE` with the field path, such as `lines[1].pqv`. In plain or
  base64 URI lists and Xray JSON, other valid nodes keep their verification
  settings. The converter never retries the rejected node without its key.
  If an Xray rule explicitly targets that rejected node, the converter keeps
  the condition and position, sets the target to `REJECT` and reports
  `BLOCKED_RULE`. If it cannot preserve the condition, the import fails.
- 3x-ui Gecko `minPacketSize` / `maxPacketSize` map to native
  `obfs-min-packet-size` / `obfs-max-packet-size`. Incomplete, malformed and
  out-of-bounds explicit ranges are rejected, not replaced with defaults. The
  exporter range is `1 <= min <= max <= 2048`. Explicit non-TLS Hysteria2 settings
  are rejected; ordinary salamander stays unchanged.
- Snell 6 without a user identifier passes the old version gate, retaining its
  `default` / `unshaped` / `unsafe-raw` mode. Validation follows the pin's UTF-8
  PSK byte limits (12–255), v6 simple-obfs restrictions and version/mode coupling.
  Absent Snell version means v1 in the core, so URI conversion no longer requests
  unsupported UDP for that default.
- Hiddify Snell 6 includes a separate per-user ClientID in userinfo. Current
  documentation lists `userkey`, but the pinned adapter has no such field.
  These nodes remain explicitly rejected; accepting v6 alone would silently drop
  authentication. Native `userkey` configurations are rejected for the same
  reason. Only the reasons for two existing Hiddify rejections changed; every
  old node/group/rule digest and source/accounting value is identical.

The built-in `common/convert` is **not a lossless fallback**: it preserves VLESS
Encryption, but ignores PQV and Gecko packet-size query parameters and has no
Snell URI case. The Android wire harness now exercises this actual converter
through a local HTTP proxy-provider, separately from app URI and JSON import.
It checks provider membership before probing, preventing an empty provider's
DIRECT fallback from producing a false pass. Reality native controls explicitly
set the hybrid-key flag used by the app, isolating PQV from handshake defaults.

Gecko and Snell additions have field/negative and native syntax coverage;
this pass does not claim live Gecko/Snell server certification. Mandatory PQV
and Hiddify ClientID support need an audited core update, not an app-side
verification downgrade. Previously rejected sing-box H2 remains gated pending
its own successful native wire regression.

### Verification completed on 2026-12-02

- JDK 21: `compileDebugKotlin`, all **872 JVM tests** (including 14 new exporter
  regressions), `assembleDebug`, `assembleDebugAndroidTest`, `assembleRelease`,
  `detekt` and `lintDebug` passed. Lint retains 49 warnings and 3 hints, including
  two baseline notices; no lint errors. Release APKs are local unsigned outputs.
- On both API 26 and API 35, the full instrumentation runner returned
  `OK (58 tests)`; opt-in wire fixtures were supplied in separate runs below.
  The converter/core test includes **44 inputs × converted/runtime = 88 native
  `-t` checks per API**: 33 unchanged panel captures, 4 exporter inputs and
  7 Snell/WireGuard/AWG/native controls.
- Xray 26.10.31 loopback: API 26 reached 62 successful requests plus 8 expected
  refusals and one explicitly unavailable TFO case; API 35 reached 63 successes
  and 8 expected refusals. Each run also passed 18 source-core positive controls.
  VLESS Encryption covers X25519 and ML-KEM-768 authentication, all three
  appearances and both RTT modes, through app URI, app JSON and the actual native
  provider converter. The native Reality control and the bogus mandatory PQV
  case both connected, confirming that the pin ignores PQV; app import rejects it.
- sing-box 1.14.7 loopback, on each API: 14 successful Android requests, 2 expected
  TLS failures, 1 explicit H2 import rejection and 17 source-client controls.
- All six debug/release ABI APKs contain exactly the pinned core SHA-256 and
  byte size. Core pin, source and binary are unchanged by this converter pass.

The initial overlapping build/emulator run was invalidated by a host OOM.
Final checks were rerun sequentially: one Gradle invocation at a time with
`--no-daemon --max-workers=1`, 2 GiB heap and 512 MiB metaspace, then one emulator
at a time after Gradle exited. Both owned emulators were stopped. No physical
phone, retired root smoke harness, release publication or version bump was used.

## Converter fidelity pass — 2026-12-01 (Unreleased)

The converter now reports losses across URI lists, native Mihomo, sing-box,
WireGuard/AWG and Happ as well as Xray. The old report JSON and `xray_loss` keys
remain readable. Diagnostics contain generated paths and codes, not credentials
or arbitrary source-field names. A missing historical report is shown as
unavailable rather than as proof of lossless conversion.

The exact contract for 33 unchanged local-panel captures is in
`app/src/test/resources/panels/expectations.json` with review notes in the adjacent
README. It covers complete canonical node/group/rule structures and source/rule
accounting; counts alone are insufficient. Native profiles passing structural
checks retain their payload and ordering. These checks do not replace the native
core's protocol validator or certify all nested providers/sub-rules.

URI names no longer merge different credentials/transports. Percent decoding is
single-pass and preserves literal `+`. Invalid explicit ports and malformed
Reality requirements reject the affected node. VMess share JSON no longer loses
nested unsupported security requirements by flattening primitive fields. VLESS
and VMess TCP HTTP camouflage selects native `network: http`; HTTPUpgrade selects
WebSocket with `v2ray-http-upgrade`. SS2022 keys are checked against the cipher's
key size; unsupported plugins remain explicit rejections.

sing-box conversion resolves aliases, selector defaults, route.final, detours and
cycles. Destination domain/IP alternatives and their conjunction with ports,
sources and networks are kept; logical/inverted rules and compatible inline sets
are translated as whole conditions. Unknown conditions/actions and external/binary
rule sets are not guessed. WireGuard INI conversion retains multiple peers,
AllowedIPs, PSKs and supported AWG options; extra addresses and unrepresentable
per-peer keepalive settings are reported.

### Limits found by independent source controls

- sing-box HTTP without TLS uses a different transport from native h2. With TLS,
  the source client reaches the local server, but the converted H2 node stalls on
  the pinned Android core `.3` against sing-box 1.14.7. Both variants are explicitly
  rejected until a core fix passes the source-control and Android wire regression.
- sing-box `tls.certificate` is a trust anchor; Mihomo's `certificate` is client
  certificate material. They are not copied between each other. Unsupported SPKI,
  ECH and custom-CA verification requirements reject the affected node. Xray's
  single DER-certificate pin has a separately tested compatible mapping; it is not
  an SPKI hash.
- WireGuard multi-peer+PSK passes actual requests via both peers; AWG is covered by
  native syntax checks, not an AWG server. The harnesses do not certify every
  QUIC protocol, panel version, real subscription or physical device.

Implementation references: [sing-box route matching](https://sing-box.sagernet.org/configuration/route/rule/),
[sing-box TLS](https://sing-box.sagernet.org/configuration/shared/tls/),
[Mihomo v1.19.33 adapters](https://github.com/MetaCubeX/mihomo/tree/v1.19.33/adapter/outbound).
The full work order, acceptance criteria and verification record are in
[converter-plan.md](converter-plan.md).

## Remnawave verification matrix — 2026-12-01

A separate profile, internal squad, synthetic user and 12 hosts were created in
a local Remnawave **3.4.7** lab. Existing profiles and the active phone subscription
were preserved. The captured Xray response is
`app/src/test/resources/xray-public/remnawave-matrix.jsonc`; its provenance and
coverage are described in the adjacent README. This expands the existing panel
corpus rather than treating any user's subscription as a universal format.

- `sockopt.tcpFastOpen` maps to `tfo` (boolean or signed integer; zero preserves
  the default), and `tcpMptcp` maps to `mptcp`. Xray's outbound fast-open code uses
  the sign of the integer, not the listening-socket queue length. Per-socket
  keepalive overrides and other unsupported socket fields remain reported losses.
- A single `tlsSettings.pinnedPeerCertSha256` maps to Mihomo's certificate
  `fingerprint`, independently of the browser `client-fingerprint`. A single
  `verifyPeerCertByName` maps to `name-cert-verify`. Both cores accept a matching
  pinned leaf, or verify the certificate chain/name against a pinned CA.
  Multiple pins/names, obsolete chain-hash formats, custom certificate material
  and disabled system roots remain rejected when their semantics cannot be kept.
- Independent XHTTP download streams explicitly reset inherited pin/name
  requirements, then apply their own verification options.
- The matrix previously retained 9 of 12 nodes; the corrected mapping retains
  11. The multi-pin case remains explicitly rejected. There are no extra UI
  groups, synthetic subscription servers or new settings.

Primary implementation references: [Xray TLS verification](https://github.com/XTLS/Xray-core/blob/ded8443fee25bcaf5ae30f49d661199aef625cb8/transport/internet/tls/config.go),
[Xray outbound socket options](https://github.com/XTLS/Xray-core/blob/ded8443fee25bcaf5ae30f49d661199aef625cb8/transport/internet/sockopt_linux.go),
[Mihomo 1.19.33 certificate verification](https://github.com/MetaCubeX/mihomo/blob/v1.19.33/component/ca/config.go),
and [Remnawave Xray generation](https://github.com/remnawave/backend/blob/6853666801d6d1925b6aec55824106100485777a/src/modules/subscription-template/generators/xray-json.generator.service.ts).
The Remnawave generator reference is a separately inspected upstream revision;
the fixture provenance records the actual running 3.4.7 image.

## Trojan security in Xray/Happ — 2026-12-01

Xray permits Trojan without stream TLS (`security: "none"`, empty or absent
security), whereas the pinned Mihomo Trojan adapter always establishes TLS.
Previously these nodes were counted as imported even though the generated
connection could not reach the original endpoint. The converter now reports
`UNSUPPORTED_TRANSPORT` and preserves compatible siblings. A wholly
unrepresentable result stays empty and fails profile validation; no replacement
server or TLS setting is invented. Existing dependency resolution excludes
chains and balancer members referring to the rejected node.

This is present in the captured `panels/remnawave/subscription.xray.json`:
two compatible VLESS nodes survive and its plaintext Trojan WebSocket node is
reported. The separate 12-host Remnawave matrix still retains eleven nodes;
its Trojan hosts explicitly use TLS. Valid TLS Trojan TCP, WS, gRPC and
HTTPUpgrade remain covered, including flat and `servers[]` source shapes.
The wire harness includes native Xray positive controls for the four plaintext
transports, so an incompatible conversion cannot be excused by a broken source
server. Existing legacy XTLS handling keeps its explicit loss warning; the new
rejection is limited to the verified plaintext cases. This correction is scoped
to Xray/Happ JSON; URI and sing-box handling are not certified by this check.

Primary sources: [Xray stream security defaults](https://github.com/XTLS/Xray-core/blob/v26.10.31/infra/conf/transport_internet.go)
and [Mihomo Trojan TLS establishment](https://github.com/MetaCubeX/mihomo/blob/v1.19.33/adapter/outbound/trojan.go).

## Device and wire verification — 2026-12-01

- The final source build passed all 754 JVM tests, including six Trojan security
  regressions. Full Android instrumentation passed 50 tests on each of API 26
  and API 35 using the final rebuilt APKs. Debug/release assembly, lint and app
  detekt passed. The bundled core remains `core-v1.19.33-mihomet.3`; its SHA-256
  and size match the pin inside all six debug/release ABI APKs.
- The extended local Xray 26.10.31 wire suite has 30 cases, including certificate
  pin/name success and rejection, MPTCP, TCP Fast Open and Trojan stream security.
  API 35 delivered 23 expected requests and rejected three invalid TLS cases plus
  four incompatible plaintext Trojan conversions. API 26 delivered 22 expected
  requests and rejected those seven plus unsupported TFO. Each run additionally
  passed four source-Xray positive controls for plaintext Trojan TCP, WS, gRPC and
  HTTPUpgrade. No rejected case reached the destination.
- The API 26 emulator's Linux 3.18 kernel lacks `TCP_FASTOPEN_CONNECT`. The test
  probes the socket option and checks rejection when unavailable. The pinned
  Mihomo TFO implementation has no fallback for that option; this kernel limit
  is not a converter success or a newly fixed core feature.
- Network-tracker instrumentation checks that repeated capabilities and stale
  network callbacks do not delete live connections, whereas selecting a different
  upstream sends `DELETE /connections`. This is not proof that a long-running
  Telegram session on every OEM firmware no longer reconnects.
- An initial resource-constrained API 35 cold boot produced system-process ANRs
  and a stale System UI dialog that blocked the import UI tests. After dismissing
  the dialog, the import tests passed unchanged. Final verification ran emulators
  sequentially, with 3 GB RAM/four cores for API 35, and passed both full suites.
  This is a test-environment limitation, not a production-app startup fix.

## OEM firmware testing options — checked 2026-12-01

| Option | What it provides | Fit for Mihomet |
|---|---|---|
| [Android Device Streaming](https://developer.android.com/studio/run/android-device-streaming) | Physical Google, Samsung, Xiaomi, OPPO, OnePlus and vivo devices; ADB over SSL; Android Studio or Android CLI. Requires a developer account, project permissions and available quota. | First choice for stock-firmware coverage. Check actual model, firmware and VPN permissions before relying on it. |
| [Samsung Remote Test Lab](https://developer.samsung.com/remote-test-lab) | Physical Galaxy devices, APK upload and [Remote Debug Bridge](https://developer.samsung.com/sdp/blog/en/2021/02/18/get-started-with-remote-test-lab-for-mobile-app-testing) after signing in. | Separate One UI option; VPN/network-control restrictions still need a trial. |
| [HyperOS-AVD](https://github.com/NEORUAA/HyperOS-AVD) / [ColorOS-AVD](https://github.com/YuKongA/ColorOS-AVD) | Community firmware ports; their READMEs target Apple Silicon Macs with ARM64 AVDs and advertise KernelSU. | Useful experimental userspace/root labs on supported hosts; neither image was downloaded or boot-tested here. |
| Existing local AOSP AVDs | API 26/API 35 regression testing on this Linux x86_64 machine. | Keep for repeatable CI; they do not run Samsung/Xiaomi/OPPO firmware. |

Local limits:

- This machine is Linux x86_64. Android documents that [ARM guests cannot use VM
  acceleration on Intel/AMD](https://developer.android.com/studio/run/emulator-acceleration).
  The community ARM ports above are not an accelerated extension of our current
  x86_64 AVDs. Samsung's [skin guidance](https://developer.samsung.com/galaxy-emulator-skin/guide.html)
  explicitly says skins do not supply One UI features.
- BrowserStack App Live [does not support VPN applications](https://www.browserstack.com/support/faq/app-live/features-app-live/why-do-vpn-applications-not-work-on-app-live):
  the provider also documents a mandatory [device VPN/proxy](https://www.browserstack.com/support/faq/app-live/devices-and-operating-systems/why-do-browserstack-devices-have-vpn-or-proxy-enabled-and-can-it-be-disabled).
  It is not a suitable default for full-tunnel Mihomet verification.
- `android device remote --help` works on this host and exposes model listing,
  reservation and connection commands. Only help/version commands were run:
  no account was connected, device reserved, cloud charge incurred or OEM image
  started. Pricing/quota must be checked for the selected backend before booking.

First trial on any remote stock device: use a synthetic profile; grant VPN
consent; confirm routed traffic and clean start/stop; then check lock/unlock and
background survival. Read the actual manufacturer, model, Android/firmware build
and ABI into the test report. Do not infer hardware Wi-Fi/mobile roaming, vendor
power-management or root/TProxy coverage from an emulator or a cloud session.
TProxy needs separate rooted hardware with its real kernel/firewall rules.

*Russian version: [compatibility-research.ru.md](compatibility-research.ru.md)*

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
- A separately tagged Xray `dns` outbound can be the target of a translated
  rule in the selected policy. It is not a server, probe subject, dialer,
  default, fallback or balancer member. Selectors that include it fail rather
  than silently losing a candidate. The app reports resolver substitution:
  empty/default settings or `nonIPQuery: skip` preserve the **route**, not the
  response for every DNS record type. The current integration additionally
  preserves explicit `nonIPQuery: reject` and `drop` through the candidate
  core's revision-1 DNS contracts. An empty explicit value or an explicitly
  empty `blockTypes` list selects `reject`. Only the first source rule,
  exactly an unconditional destination-port-53 route, can opt into Android DNS
  capture. Conditional, shadowed or duplicate DNS-policy rules are refused.
  Nonempty DNS rules, nonempty `blockTypes` and upstream overrides remain
  unsupported. Both DNS capability IDs must be announced by the selected
  executable before capture is admitted. This candidate is not the bundled
  release core yet.
  The multi-profile regression uses synthetic values, not a customer export.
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
side, not in the client). Recommendation for users of such panels: Settings →
Subscriptions → User-Agent = `ClashMetaForAndroid/2.11.5.Meta` (or a per-subscription
`User-Agent` header) to receive YAML with a group.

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
