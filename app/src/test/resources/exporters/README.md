# Public exporter regression inputs — 2026-12-02

These are small **template-derived fixtures**, not captures of production subscriptions.
They use TEST-NET-3, a fixed synthetic UUID and fixture credentials. The VLESS
X25519 password was generated locally for tests; it is not a service credential.
The existing 33 panel captures and their source hashes remain unchanged.

## Provenance and expected semantics

- `remnawave-vless.txt`: the public [Remnawave URI generator](https://github.com/remnawave/backend/blob/6853666801d6d1925b6aec55824106100485777a/src/modules/subscription-template/generators/xray.generator.service.ts)
  exports `protocolOptions.encryption` as `encryption`, and active Reality
  `mldsa65Verify` as `pqv`. Its [Mihomo exporter](https://github.com/remnawave/backend/blob/6853666801d6d1925b6aec55824106100485777a/src/modules/subscription-template/generators/mihomo.generator.service.ts)
  also preserves VLESS encryption. Retain encrypted and plain siblings as distinct
  connections; reject the PQV sibling because the pinned core cannot enforce it.
  The fake PQV value is deliberately unusable and must never reach a connection.
- `3x-ui-gecko.txt`: follows [3x-ui's explicit Gecko exporter tests](https://github.com/MHSanaei/3x-ui/blob/7a5a25fae225e83431656a705ef57055f9997bad/internal/sub/hysteria_geco_uri_test.go):
  `obfs=gecko`, `obfs-password`, `minPacketSize` and `maxPacketSize`. Keep the
  512–1200 range as `obfs-min-packet-size` / `obfs-max-packet-size`, never silently
  use the native defaults. Preserve the ordinary salamander control. Malformed,
  incomplete and out-of-bounds ranges reject only the Gecko node.
- `hiddify-snell.txt`: follows the [Hiddify link template](https://github.com/hiddify/hiddify-panel/blob/f06c9edd0f0d92ffd92b330ea6689d262e1234a6/hiddifypanel/proxy_v3/proxy_templates/sublink/uri/snell.j2)
  and matching [server template](https://github.com/hiddify/hiddify-panel/blob/f06c9edd0f0d92ffd92b330ea6689d262e1234a6/hiddifypanel/proxy_v3/proxy_templates/hiddify-core/server/protocols/snell.j2).
  Its v6 userinfo is a user identifier, separate from the PSK. Mihomo v1.19.34
  has no `userkey` option, so this node stays rejected with an explicit security
  loss; the compatible sibling remains. No fake server replaces it.

`malformed-encryption.txt` is a deliberately corrupted Remnawave-style negative
control. URI, JSON and native conversion must discard malformed encryption while
retaining compatible siblings. The shared structural guard checks the declared
algorithm/mode/RTT, raw Base64URL key sizes and padding bounds; native crypto
validation and wire tests remain separate.

## Pinned runtime reference

The application bundles `core-v1.19.34-mihomet.1`, based on
[Mihomo v1.19.34](https://github.com/MetaCubeX/mihomo/tree/0455d0d28c4526937380505153e65a843d8612e8).
The protocol adapters, not moving documentation, determine available fields:
[Snell](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/snell.go),
[Snell v6](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/transport/snell/v6.go),
[VLESS Encryption](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/transport/vless/encryption/factory.go),
[Hysteria2](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/hysteria2.go),
and [built-in URI conversion](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/common/convert/converter.go).
The latter preserves VLESS encryption, but ignores `pqv` and Gecko packet sizes,
and has no Snell URI case. It is not a safe fallback for rejected app imports.

Official documentation checked at fixed revisions:
[Xray VLESS](https://github.com/XTLS/Xray-docs-next/blob/9c1e02f216d8ae9f59997d7cb31cf84a08a7ab40/docs/en/config/outbounds/vless.md),
[Xray TLS/Reality](https://github.com/XTLS/Xray-docs-next/blob/9c1e02f216d8ae9f59997d7cb31cf84a08a7ab40/docs/en/config/transports/tls.md),
[Mihomo VLESS](https://github.com/MetaCubeX/Meta-Docs/blob/0ec4dad4496d905b42db3794c49b2ce690a13a5b/docs/config/proxies/vless.en.md),
and [Mihomo Snell](https://github.com/MetaCubeX/Meta-Docs/blob/0ec4dad4496d905b42db3794c49b2ce690a13a5b/docs/config/proxies/snell.en.md).
The Snell docs already mention `userkey`; this is newer than the pinned adapter.
Do not enable a field just because current documentation lists it.

`ExporterCompatibilityTest` pins mapped fields, accounting, URI decoding,
malformed ranges, Snell versions/modes, unsupported user authentication, PQV
rejection and safe diagnostics. Android native validation and the Xray loopback
suite provide separate syntax and network evidence; these fixtures alone do not
certify every deployed panel/protocol.
