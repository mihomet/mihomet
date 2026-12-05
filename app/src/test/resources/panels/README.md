# NOTE — synthetic bench data

All addresses, keys, UUIDs, passwords and tokens in this directory come from a LOCAL
Docker bench of the corresponding panels and were never used in production. Since
2026-11-03 every routable address is replaced with the RFC 5737 documentation IP
`203.0.113.10` (TEST-NET-3); the rest are obviously fake (`bench*`, `example.com`,
`203-0-113-10.sslip.io`). Do not treat anything here as a working subscription.


## Exact converter regression contract — 2026-12-01

`expectations.json` pins 33 unchanged captures from the seven local panels/tools.
Each entry records the SHA256 of normalized source text and canonical complete
node, group and rule structures (map keys sorted, list order preserved), plus the
full safe conversion report. `PanelExactExpectationsTest` also checks the node
accounting and profile structure. A changed digest requires reviewing source
semantics; do not regenerate the manifest just to make a failing test pass.

Reviewed non-lossless cases:

- Hiddify's URI responses retain 55/92 candidate entries, with 7 exact duplicates.
  VMess XHTTP/Reality, Snell v6 with unsupported user authentication, and unknown naive/mieru URI schemes are rejected;
  supported TCP HTTP camouflage is distinct from plain TCP and must not dedupe
  into it. Other unrepresented options remain in indexed reports.
- Hiddify's sing-box response retains 30/50 proxy outbounds. Unsupported TLS SPKI
  requirements, VMess Reality, HTTP transports and unknown outbound types are
  not rewritten into a different connection. Broken group references are removed.
- The Marzneshin SS2022 AES-256 synthetic key decodes to 24 bytes, not the required
  32. It is invalid in the capture; the fixture was not changed to hide rejection.
- Plaintext Trojan in 3x-ui/Marzban/Remnawave/s-ui is incompatible with the pinned
  Mihomo adapter's mandatory TLS. Native Mihomo variants can differ from the
  panel's URI/sing-box/Xray variants; equal counts are not assumed across formats.
- Remnawave Stash's SCRIPT rule is not a Mihomo rule. Of 28 original rules, 27
  remain; unsupported sing-box DNS/process actions and Xray routing alternatives
  also remain explicit losses, never independent broadened route conditions.
- The Xray Hiddify array has 194 scoped proxy candidates, 73 retained and 77
  exact duplicates. Alternative routing policies and unsupported source options
  are reported rather than silently merged.

These are synthetic parser regression captures, not working subscriptions or a
claim that every panel version/protocol has passed a live network test. Android
native syntax/runtime checks and local Xray/sing-box wire harnesses are separate.

## Reviewed snapshot update — 2026-12-02

Only the two Hiddify URI reports (`subscription.txt` and `subscription.b64.txt`)
changed: `lines[87]` and `lines[88]` now report `UNSUPPORTED_FIELD` at `.security`
instead of `UNSUPPORTED_TRANSPORT` at `.version`. The new pin supports Snell 6,
but not the Hiddify user identifier in these links. All 33 source hashes and all
node/group/rule digests and accounting values are unchanged. The source captures
were not rewritten. Additional current exporter examples live in `../exporters`.
