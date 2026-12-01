# Xray client corpus

Derived from the official XTLS/Xray-examples client configurations at commit
`167cded1a33ac7b0ce76fcf00ea2d8fb0604e927`. `sources.json` records each source
and the SHA-256 of the sanitized fixture. Server addresses, user identifiers,
passwords and Reality public keys are synthetic. Comments are deliberately kept
to exercise JSONC parsing. Tests never connect to these endpoints.

The existing `panels/remnawave` and `templates-remnawave` corpora complement
these fixtures with actual panel response shapes and routing templates.

`routing-logic.jsonc` and `mapping-edges.jsonc` are project-authored synthetic
regression fixtures, not XTLS examples. They cover scoped balancers, nested
AND/OR conditions, IPv6, regular expressions and strict XHTTP/XMUX option
decoding, and are also validated by the bundled core on-device.

`remnawave-matrix.jsonc` was captured on 2026-12-01 from an isolated local
Remnawave 3.4.7 instance (`remnawave/backend:3`, image ID
`sha256:5c26c0314be896dfac82020b693c50a73d2f18ef593da2ef97244330ac032bcf`).
It contains 12 independently configured hosts: VLESS TCP/WS/gRPC/HTTPUpgrade/
XHTTP, single pin, verification name and multiple pins; Trojan TCP/WS/gRPC;
Shadowsocks. Host socket overrides include TFO, MPTCP and keepalive intervals.
Addresses and credentials are synthetic; generated user credentials were replaced
with fixed fixture values. The eleven representable nodes must survive conversion;
multiple pins must be reported and rejected, never reduced to the first pin.
This is a panel-response regression fixture, not an XTLS example or proof that all
Remnawave/Xray options have equivalents. The bundled Android core validates its
converted output; separate loopback tests check real TLS acceptance and rejection.

The older `panels/remnawave/subscription.xray.json` capture intentionally keeps
its plaintext Trojan WebSocket source unchanged. `XrayTrojanSecurityTest` expects
that node to be reported as unsupported, since the pinned Mihomo Trojan adapter
always establishes TLS, while its two compatible VLESS siblings remain usable.
The local wire suite proves the plaintext source works in Xray before checking
the converter's rejection, and separately exercises TLS Trojan transports.
