# Mihomet tester guide

This checklist is for the client-quality branch based on 1.3.10. The APK version alone does not identify these changes: record the source commit supplied with the APK. Do not replace a working install with an APK signed by another certificate. This task does not publish or install an APK.

## Setup and privacy

Use a spare device or emulator, synthetic subscriptions and a local controlled server where possible. Keep the Android version/API, device model, connection mode (VPN or root TProxy), app version, bundled core version and source commit. Do not post your subscription, QR code, node credentials, controller secret, HWID, raw core log, or unredacted screenshots.

The ordinary conversion report contains counts, generated paths and stable issue codes. Copy/share from Logs produces fixed event summaries with level and order; free-form messages and addresses are omitted. The visible log still contains private details. Its buffer keeps the latest 1000 events, at most 4096 payload characters each; longer messages are truncated while total counters keep growing. The separate **export source** action creates an anonymized structural copy for a current import/manual refresh; it requires a retained response body and is not available from an old saved report. Review even anonymized files before posting: protocol/group structure and supported numerical settings remain visible. Unrecognized or malformed formats are omitted. For automatic Xray `costs` (`value <= 0` or missing), renamed tag text cannot reproduce the original number extraction: `_mihometDiagnosticCosts` records effective weights by anonymized outbound tag, the first matching rule index and an explicit limitation. Common RE2-compatible patterns are evaluated on the JVM; engine-specific regexp behavior needs separate validation. These files are not runnable subscriptions and anonymization is not a promise to preserve every unsupported option.

## Scenarios and expected results

| Scenario | Expected result / evidence |
|---|---|
| Fresh install, cancel external import | Confirmation shows the source; cancel creates no profile and sends no subscription request. |
| Confirm the same pending import once; rapid second link | One profile per confirmed operation; each dialog belongs to its own link. Metadata/report/body belong to one chosen response. |
| URI/Base64, Xray JSON/JSONC, sing-box JSON, native Mihomo YAML, WG/AWG | Compatible nodes retain credentials, transport/TLS and references. Unsupported requirements are reported; a valid sibling remains. Parsing alone does not prove a working connection. |
| Failed import or size/key/network error | No unusable profile replaces a working one. A normal report contains a failure code without raw input; source is omitted when no full body is retained. |
| Panel balancer with renamed nodes and varying pool sizes | The imported balancer is available as a group, its membership stays in the same profile, internal members do not appear as extra choices unless separately offered. No tier-name assumptions. |
| Panel selector called PROXY, AUTO already used by a node/group | Panel default stays unless prefer-default is enabled; the generated AUTO uses a unique name. Runtime and Servers show the same group graph. |
| Profile with two or more nodes and no groups | App AUTO is first in the app-generated selector. Exclusions change its pool while retaining excluded nodes for manual selection. One remaining eligible node means no generated AUTO. |
| First VPN connection | Grant Android VPN consent; connected state requires a live controller and usable TUN. Test one controlled local request and stop normally; declined consent starts no VPN. |
| Root connection on a dedicated rooted device | Grant root explicitly; require ready proxy map before connected state. Confirm routing and teardown separately; an emulator VPN check does not certify TProxy. |
| Select nested node, then automatic group | Parent path remains reachable; restoring an automatic group releases manual overrides only within that pool. |
| Refresh selected subscription during a session | File/report update atomically. Editing/deleting the profile during a delayed response must not be undone. A stored refresh is not a reason to claim the live core reloaded it. |
| Wi-Fi → mobile and return; loss → recovery | Record exact handoff times, actual request failures and controller/core restart events. Repeated capability updates or loss of an obsolete upstream should not flush current connections. |
| Screen off/on or background/foreground | UI polling/WS should stop without stopping VPN; foregrounding resumes current samples. Persistent logging, when enabled, is a separate explicit choice. |
| User stop during automatic restart | No later watchdog restart revives a stopped or replaced session. Crash loop has at most three automatic restarts before teardown. |
| Reboot/autostart | Only the opted-in last successful mode may start; missing prior VPN consent must skip startup. Verify on a test device without an active user VPN. |

## Resource checks on a dedicated device

Run each condition for a fixed five-minute window, once after a warm-up and again after the same reset. Record start/end time, screen state, network and persistent-logging setting. Use Android Studio Profiler or a bounded manual `dumpsys meminfo`/CPU sample; keep only aggregate numbers. Check idle disconnected, idle connected in background, dashboard graph, open Logs, one node-test pass, and one subscription refresh. Use the same controlled request rate and fixture size. Stop at the end of each window. No repeating phone smoke script or indefinite monitor is required.

For Telegram reconnect reports, add wall-clock timestamps for handoff/sleep, whether the app process/core restarted, and whether another controlled long-lived connection broke at the same moment. Do not attach Telegram traffic or account data. Host/emulator results cannot establish phone battery drain, temperature, OEM sleep behavior, carrier handoff quality or real Telegram reliability.

## Safe bug report template

- Source commit / app / core version:
- Android/API and device model (no serial/HWID):
- VPN or root TProxy; rule/global/direct mode:
- Sanitized source format and approximate node/group counts:
- Exact steps and time (with timezone):
- Expected / observed result:
- Connection/network/screen state before and after:
- Reproduces with controlled fixture? yes/no/unknown:
- Attach ordinary conversion report and summarized log export; an anonymized source copy only when needed and reviewed.

Use a private report channel for a suspected leak and include only synthetic canaries. Never paste working access credentials into a public issue.

## Verification record

See [client-quality-progress.md](client-quality-progress.md) for executed checks and source commits. JVM/host results, compiled Android tests and executed Android tests are separate entries. Physical battery/thermal tests, real carrier handoffs and Telegram reconnect claims require dedicated evidence and are not implied by a successful build.
