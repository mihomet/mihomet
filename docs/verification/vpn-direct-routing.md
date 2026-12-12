# Android VPN direct routing qualification

Stage parent: `fc1b0b49d675694d87e8f5cc2014b4df7cec394f`.
This is a new evidence delta; the independently accepted Android integration kit
and APKs remain inputs. Frozen hashes live in `work/app-vpn-direct-routing/frozen-inputs.json`.

## Plan and acceptance

1. Freeze APK/core/pin/version/signing/release inputs; trace production and Android contracts.
2. Self-check a bounded host-loopback TCP/UDP/SOCKS relay and extend the existing
   helper and identity-checked owned runner. No public or LAN listener.
3. Fresh API26 and API35: before/during/after app and separate helper UID requests,
   host REJECT vs TEST-NET native SOCKS routing, all per-app branches, OS network,
   installed image, controller and host nonce receipts. `bypassLan=false` throughout.
4. Observe actual NOT_VPN upstream callbacks and a persistent captured flow on a
   stable network. Attempt bounded interruption/recovery only on the owned guest.
   Record IPv6/alternate-network availability honestly. STOP/cancel must release
   TUN/image FDs and owned children, followed by normal emulator/relay teardown.
5. Run final compile/JVM/debug/unsigned release/AndroidTest/lint/detekt gates with
   the shared lock, two CPUs, memory.max=3GiB, swap.max=0, JDK21, one worker,
   heap2GiB. Deliver tested local commit, canonical patch and compact manifest.

Production changes require a reproduced defect and before/after evidence. No
protect-hook feature, core/pin/version/signing/release changes, main/core work,
phone/root ADB, push or integration. No repetition of the accepted four cohorts.

## Production path

`MihometVpnService` validates the selected profile and holds the installed image
through `CoreManager.withBundledExecutable` / `OwnedCoreExecutable`. It calls
`TunBuilder.configure(Builder(), ...)` then `establish()`. With bypassLan=false,
IPv4 and IPv6 default routes enter TUN. ALL and blacklist exclude our package;
whitelist skips our package, and zero actually allowed packages falls back to
self exclusion. Package selection resolves the actual installed UID's packages.
`ConfigGenerator` rebuilds TUN with inherited FD3, removes root routing marks,
and keeps the controller and optional listeners loopback-bound.
`CoreProcessLauncher` executes the held image under the app UID, handing over the
TUN via stdin/FD3. Core outbound sockets therefore inherit the excluded app UID.
There is no `protect(fd)` call or per-socket JNI bridge in this source.

`UnderlyingNetworkTracker` requests INTERNET + NOT_VPN. API31+ observes the best
match; older devices request it. `setUnderlyingNetworks(null)` delegates selection
to Android. First availability and same-network events do not flush; a selected
network change/loss serializes `closeAllConnections()`, guarded by registration
and change generations. It does not override capability-change callbacks.

## Official contracts (checked 2026-12-12)

Primary Android references, fetched directly from developer.android.com:

- [VpnService.Builder](https://developer.android.com/reference/android/net/VpnService.Builder):
  `addDisallowedApplication` excludes the installed package from VPN networking;
  excluded apps use their ordinary networking. Allow and disallow lists cannot
  be mixed. `addAllowedApplication` limits access to listed installed packages;
  without an allow list all applications are eligible. This supports the
  production whitelist fallback and requires empirical actual UID routing tests.
- [VpnService](https://developer.android.com/reference/android/net/VpnService):
  `protect` is the separate socket-level API to keep tunnel sockets outside VPN.
  `setUnderlyingNetworks(null)` follows the system default network; an empty array
  means no underlying network. Do not equate UID exclusion with a protect bridge.
- [ConnectivityManager](https://developer.android.com/reference/android/net/ConnectivityManager):
  `registerBestMatchingNetworkCallback` (API31) observes the best matching network;
  `requestNetwork` may bring up a network and must be released by unregistering.
  [NetworkCallback](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback)
  distinguishes availability, loss and capability updates. Repeated observations
  are not proof of a network transition or a reason to flush active flows.
- [Emulator networking](https://developer.android.com/studio/run/emulator-networking-address):
  guest `10.0.2.2` aliases the development host's loopback interface; guest
  `127.0.0.1` is the guest itself. A host-loopback receipt proves the core left
  guest loopback. It does not qualify physical hardware, ARM or root TProxy.

## Actual new-scope qualification

The compact delta under `work/app-vpn-direct-routing/delivery` binds the tested
commit, canonical patch, full build reports, source inventories and raw receipts.
`delivery-seal.json` hashes its manifest and archive. The old integration kit is
referenced by its frozen hash; it is not repackaged or overwritten.

| Surface | API26 `api26-9` | API35 `api35-5` |
| --- | --- | --- |
| Fresh installed image | new-core APK `e04185e1…`, native `60a55a59…` | same exact APK/native |
| Separate UID routing | 7 branches, 95 requests, 90 host events | 7 branches, 116 requests, 120 host events |
| Native TCP/UDP | 12 successful TEST-NET requests via host SOCKS | 12 successful TEST-NET requests via host SOCKS |
| Stable flow | 16 controller observations, 24 TCP echoes, same flow ID/source port/host connection | same |
| Guest interruption | command unsupported; actual wlan0 exists | Wi-Fi network 100 lost, 103 available with Wi-Fi capabilities; TCP/UDP recovered |
| STOP/cancellation | all branch STOPs; blocked image ownership start cancelled; no late child/TUN/image FD | same |
| Resources | guest 1536 MiB; max PSS 2,203,709 KiB; 202 samples through reap | guest 1536 MiB; max PSS 2,364,601 KiB; 340 samples through reap |
| Teardown | console 0 / process 0 / reaped; OOM 0 | same |

Both cohorts run the same `693f89aa…` instrumentation APK and unchanged production
app/core. API35 uses helper5 `0ac82000…`; API26 uses helper6 `fa78a737…`.
The only helper delta clears the worker busy flag before delivering its result,
so an immediate next request cannot be dropped. A compiled actual-receiver seam
proves the old ordering fails and the new ordering succeeds. This does not
establish the cause of the separate guest helper process death in API26-8.
The runtime/source binding records this delta and the later runner-only guest RAM
and bounded diagnostic capture changes. No repeat API35 cohort is inferred.

Actual per-app branches are ALL, empty BLACKLIST, helper+self WHITELIST,
self-only WHITELIST, stale-UID WHITELIST, empty WHITELIST and excluded-helper
BLACKLIST. Selection resolves installed UIDs/packages at runtime. Kernel UID
ranges for unmarked capture must match the explicit TUN table ranges; the verifier
does not assume a policy-rule priority or table number. Our UID is always outside
those ranges. Captured helpers fail TCP/UDP to the host alias with actual REJECT
core logs, while our UID reaches that same endpoint. Their TEST-NET TCP/UDP
requests instead reach the host through the real native adapter. The excluded
helper control reverses those outcomes. Before/after requests, dead listeners,
nonces, exact UID, native logs and host receipts distinguish a network rejection
from absent execution or a malformed proof response. Helper timeouts, invalid
frames, internal exceptions and missing socket attempts fail the cohort.

API35's five-second owned Wi-Fi toggle starts only after an app-owned ACK of a
successful echo, and always restores Wi-Fi. A virtual cellular/eth0 upstream
remained during the interruption: all 16 UDP observations succeeded. This proves
controlled guest fallback and recovery, not a complete network outage or physical
roaming. The production callback log and raw snapshots show the actual transition.
Stable observations demonstrate no continual flush of the observed TCP flow;
they do not prove every possible callback interleaving. API26's unsupported command
is retained as a gap despite its actual wlan0 network.

## Failure history and limits

Failed phases remain evidence, including terminal host OOM after API26-3's method,
API26-4 disk exhaustion, API35 help exit 255 despite usable help, API35-4's
pre-echo interruption race, and API26-8's helper process death/missing response.
API26-8's filtered logs establish process death, not its exact LMK/crash cause.
The final API26 guest uses 1536 MiB instead of 1024, with unchanged host 3 GiB cap
and extra bounded guest diagnostics; no retry or longer timeout masks a request.
Vulkan is disabled for these owned fixtures; `-lowram` avoids launcher RAM
inflation. Requested smaller userdata is not claimed: this emulator builds a
6 GiB userdata image. Only exact reproducible owned disks were compressed/relocated
with decoded hashes; accepted earlier artifacts remain intact.

The final build gate runs compile/JVM/debug/AndroidTest, unsigned release, and
lintDebug/lintRelease/detekt in separate Gradle processes under the shared lock,
2 CPUs, memory.max 3 GiB / swap.max 0, JDK21, one worker and heap 2 GiB. Exact task
exits, XML reports, source inventories and APK hashes are in the sealed delta.
Readback negative controls cover wrong UID, unexcluded app, missing native receipt,
missing REJECT, split stable flow, malformed helper result, no socket attempt,
OOM and abnormal teardown. Policy-rule tests reject mismatched tables/ranges and
wrong interfaces. These are oracle tests, not additional Android traffic claims.

No production defect was established in this stage, so production bytes and
core pin/version/release/signing configuration remain unchanged. IPv6 underlying
transport, physical roaming/alternate physical network, ARM, physical root/TProxy
and a per-socket protect bridge remain explicit separate gates. IPv6 default TUN
routes in snapshots are not proof of an actual IPv6 upstream transport.
