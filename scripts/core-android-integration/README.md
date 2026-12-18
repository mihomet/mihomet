# Android app/core integration qualification

These scripts produce local test artifacts and fresh owned rootless x86_64 Android evidence. They do not change the tracked core pin, native sources, manifest, version, release configuration or release signing. `package-test-core.py` replaces only the selected library (`--abi x86_64` or `--abi arm64-v8a`) in an existing debug APK and signs with the debug key; its receipt records extracted binary, unchanged payload, manifest and signature. Never present this as a published core or ARM/root qualification.

Run heavy phases with `run-phase.py --label UNIQUE -- COMMAND...`. It takes the shared collaboration flock, limits CPU affinity to two CPUs, selects JDK21, removes release signing variables, snapshots all source before/after and preserves exact input APKs and real command exit status. Gradle commands also require `--max-workers=1 --no-daemon -Dorg.gradle.jvmargs=-Xmx2g`. Do not edit source while a phase runs.

AVD phases additionally run in a user systemd scope with `MemoryMax=3G MemorySwapMax=0`; use `run-owned-avd.py` under that phase runner. Supply exact APK, test APK, helper APK, lane, core SHA and API26/35. The runner creates a fresh low-RAM AVD, verifies serial/name/PID/start ticks for every ADB command, waits for boot quiescence and tests exact JUnit counts. It captures raw files and shuts down/reaps only its own emulator. Failed AVDs remain evidence. No physical device, adb root, generic emulator selection, kill-server or pattern cleanup is used.

The integration guest is actually checked <=1024MiB, with two CPUs. The separate direct-routing fixtures request1536MiB after measured API35 boot thrashing and API26 guest helper death at1024MiB; actual guest memory and the unchanged3GiB host ceiling are recorded independently. RSS/PSS samples must stay <=3GiB; cgroup max3GiB/swap0/noOOM is checked. Retain exact memory.peak/events; Linux memory.max allows temporary charge/reclaim overage, so peak is not silently rounded down or substituted for RSS/PSS. Sampling continues through capture and reap. Identity-checked shutdown remains possible after a failed memory gate, and the original resource failure still fails qualification.

Choose the tunnel method for the lane (`nativeSelectionFallbackTcpUdpWatchdogAndModeRefusal` or `realOldImageLegacyTunnelAndFeatureRefusal`), then optional `stopWhileWaitingForExecutableAdmissionDoesNotResurrect`, then `CoreAndroidAdmissionInstrumentedTest`. The helper runs in a separate UID and sends controlled TCP/UDP to203.0.113.42:19808 via app-owned SOCKS relays. Synthetic scoped selectors, aliases, membership/costs/fallback are asserted against the controller and actual relay records. Negative requests before TUN/after STOP must fail. Working-session mode/profile refusal, post-override last-good refusal, watchdog/backoff STOP, startup cancellation, child reap and FD census have distinct evidence.

`verify-run.py PHASE --receipt OUTPUT` rereads source snapshots, APK/core hashes, exact raw JUnit logs, installed image/SELinux/UID, controller membership, relay destinations and protocol, refusal/cleanup and resource receipts. It rejects wrong-core, shell-UID, crashed teardown and successful-negative controls. Historical evidence retains the original runner snapshot; evidence from earlier sampler versions must include an overlapping external through-reap readback. `python3 -B scripts/core-android-integration/test_owned_runner.py` checks actual runner functions without starting an emulator.

ARM execution, physical root, root snapshot/receipt/TProxy/routing, and a direct connectivity/protect hook remain separate gates. Rootless AVD evidence proves none of them.

For the separate Android platform seam phase, select individual `WidgetActionInstrumentedTest#...` methods for the changed mode dispatch and owned/unowned cleanup handlers, plus `CoreAndroidReportContractInstrumentedTest#strictDiscoverySchemaAndMissingCapabilityRefuseSafely`. The latter uses synthetic JSON on the production Android decoder/Report.require; it does not represent malformed native discovery output. Preserve that scope separately from real ELF admission cohorts.

The separate `--direct-routing` lane uses the host-loopback relay and the windowless
helper receiver; see `docs/verification/vpn-direct-routing.md`. `--routing-cancel-admission`
adds bounded cancellation after its routing matrix. The owned Wi-Fi toggle requires both
the host readiness nonce and a marker written after the app consumed its echo; command
help is read even when Android returns255, while mutating commands must exit0. This is
an owned guest network test, not physical roaming or a per-socket protect bridge.

## Profile routes

Use a new-lane test build with `mihomet.android.connection-owner-uid` revision 1. Build the two helpers in separate output directories with `helper/build-helper.py`, once normally and once with `--peer`. The same debug certificate should sign both helpers, the test APK and the app. Pass the matching ELF digest to the owned runner. The following arguments extend the usual `--sdk`, `--api`, `--apk`, `--test-apk`, `--core-sha256` and `--output` arguments.

```sh
--lane new --helper /path/to/probe/core-integration-probe.apk \
  --profile-peer /path/to/peer/core-integration-probe.apk \
  --test-class 'ProfileRoutingInstrumentedTest#twoApplicationsInOneTunnel' \
  --test-class 'ProfileRoutingUiInstrumentedTest#editChainAndAppAndSwitchProfile'
```

Both helpers use the same destination and port. The host compares each TCP and UDP token with the actual direct, single SOCKS or nested SOCKS path. A blocked request must have attempted I/O and must be absent from every receiver. Tests reverse the routes, exercise a group, an unavailable hop and a TCP-only server, and disconnect the owner socket on API 29+. The last session removes only the disposable peer in this fresh AVD. Android must stop the VPN automatically and release the TUN and core process. `proof/uid.json`, `proof/routes.json`, `host-relay/` and the instrumentation logs record the results. The UI case searches for the remaining probe, edits and reorders a chain and rules, and checks that switching profiles preserves independent state. The runner retains screenshots under `app-files/route-screens/`.

For domain precedence and the order of three intermediate connections, set `MIHOMET_TEST_CORE` to a verified local Linux executable and run `RouteTrafficTest` with `testDebugUnitTest`. The test uses only loopback HTTP CONNECT fixtures and checks the original server pool after adding the chain. This is separate from Android app ownership and from root TProxy tests.
