# Android CI lanes

The default CI matrix is API26/API35 x86_64 × `platform`, `client`, `native`. Each
job creates a fresh disposable GitHub emulator. It does **not** run unfiltered
`connectedDebugAndroidTest`. `scripts/ci/android-tests.json` assigns every current
AndroidJUnit4 method to exactly one lane, with explicit platform and core
applicability. `android_inventory.py` rejects unclassified new methods, stale or
duplicate entries, ignored tests and unsupported declaration styles. Update this
inventory intentionally when adding a test; do not add exclusion globs.

The current source inventory contains 103 methods. The bound-host locale/font/orientation/phase/size
matrix is split into four independently selected methods (English/Russian × portrait/landscape),
with 160 cases each. Their union retains all 640 original cases and assertions. Current selection
sizes are:

| Lane | API26 | API35 | Preconditions |
| --- | ---: | ---: | --- |
| platform | 52 | 52 | Fresh data; platform/UI/Room/Keystore/MockWebServer and synthetic report contracts |
| client | 25 | 28 | Signed separate-UID client-quality helper; real widget grantbind; animation scales 1 |
| native, historical old image | 16 | 16 | Pinned installed x86 ELF; explicit `coreLane=old` and digest; core integration helper |
| native, capable new image | 17 | 17 | Pinned installed x86 ELF; strict discovery; `coreLane=new` and digest; core integration helper |

These are **selected method counts**, not a claim that every inventory entry ran.
Three widget methods require API31+ and are scheduled on API35 only; an API26 early
return is not counted as a test. Five methods belong to the opt-in fixtures below.
Old and new native expectations are mutually exclusive. A green default matrix
qualifies its recorded selection, not all 100 methods, optional host traffic,
physical ROOT/TProxy, ARM, roaming, or a release candidate containing another core.

## Normal GitHub jobs

The workflow builds debug + AndroidTest APKs, then calls the existing helper
builder with the same JDK/debug keystore as Gradle. SDK platforms35/37 and build-tools37
are installed explicitly for helper and app compilation. No helper is needed for `platform`.
`client` uses `scripts/client-quality/build-helper.py`; `native` uses
`scripts/core-android-integration/helper/build-helper.py`. There is no new APK
builder, test runner dependency, release signing or core pin override. The shared
release verifier parses both historical numbered signer output and SDK 37
scheme-specific certificates, requiring one matching signing identity.

The entry point is `scripts/ci/android.py`. It invokes the standard
`androidx.test.runner.AndroidJUnitRunner` on one explicit `Class#method` at a time.
Before any instrumentation it verifies APK signatures, one identical debug signer
for app/test/helper, package IDs, x86-only native contents and the exact ELF
SHA/size from `gradle/mihomo-core.properties`. On the addressed emulator it verifies
AVD name/API/ABI/qemu, unprivileged ADB UID2000/enforcing SELinux, installed APK
hashes, and distinct actual package UIDs.
For `native`, the installed library hash, release banner and native discovery are
checked before running tests. The same digest goes to `expectedCoreSha256`.
The production admission methods independently exercise the selected held image.

The canonical pin names the verified signed `core-v1.19.35-mihomet.2` release.
Only the historical `core-v1.19.34-mihomet.1` identity selects `old`; its failed
`-capabilities` must specifically report the unsupported flag, rather than an
arbitrary exec/SELinux/identity error. All other pins must execute a valid,
matching schema/version/capability report before selecting `new`. The workflow
therefore selects the capable-new methods for the current pin. It neither fetches
nor substitutes another candidate. Version strings alone never establish feature
support. Qualification of another executable requires its own bound receipts.

The checked-in `scripts/ci/fixtures/capabilities-v1.19.35-mihomet.2.json` is an
unaltered saved `-capabilities` stdout from the qualified local host build;
`fixtures/origins.json` binds the producer, raw hash and executable. A selfcheck
feeds these actual bytes to `capability_lane` and compares the schema/meta/id
contract with production `CoreCapabilities.kt`. This prevents a synthetic guessed
report from being the only decoder input. It is a reader regression fixture,
not execution of that host or Android ELF by CI selfcheck, and does not replace
the installed-image checks of each native job.

For every method the runner force-stops the app/test/helper, checks that no fixture
UID process survived, clears their data and resets appops/VPN consent. It grants
notifications where needed, restores animation scales to 1 and addresses only the
named emulator. `client` grants binding to the installed widget host after each
reset; the existing bound-host tests themselves require real binding, rendering
and a separate UID. They are not satisfied by the shell command's exit alone.
The existing first-connection and pre-consent tests still assert their consent
preconditions. No production or test assertions or deadlines are rewritten.

A fresh instrumentation process prevents prior Koin objects, dispatcher overrides,
Compose state, settings, Room rows or native children from being reused between
methods. This is fixture isolation, **not proof of the cause** of the historical
ImportFlow timeout. Preserve the original failure, and rerun the prepared general
suite to establish current behavior. No ImportFlow production fix is implied.

On success, refusal or timeout, capture runs before the next reset/final teardown.
Raw instrumentation logs, logcat, service/widget state and available external test
files are retained. `receipt.json` distinguishes attempted, passed, not-passed,
unexecuted selected methods and methods assigned elsewhere. An ADB zero exit or
`OK` substring is insufficient: the reader requires exactly one start and one
successful completion for the requested method, `OK (1 test)` and terminal runner
code -1. Failure, crash, ignored/assumption status, initialization error, duplicate
execution or missing method fails the job. Missing helpers/grant/lane are failures,
never test skips. Artifacts upload on PASS and FAIL. Emulator lifetime is managed
by the GitHub action; a local selfcheck is not evidence of its actual teardown.

## Opt-in fixture gates

These methods stay in the inventory and in every lane's `notExecuted` manifest.
They must be requested through their corresponding harness, not added to an
ordinary method list. These commands are **instructions**, not executions or
accepted results. Use fresh outputs, verified APKs/helper/core inputs and the
usual owned-emulator resource/ownership gates.

- `VpnDirectRoutingInstrumentedTest#hostOutboundPerAppMatrixAndStableUpstream`:
  `scripts/core-android-integration/run-owned-avd.py --direct-routing` with an
  exact `--core-sha256`, appropriate `--lane`, app/test/core helper and API26/35.
  It owns the loopback HostRelay, sets `proof_*` arguments and collects the
  immediate routing/receiver/core evidence before optional later methods. A pass
  also needs readback of actual helper UIDs, TCP/UDP nonces, REJECT/native paths,
  raw kernel capture ranges, interruption scope, STOP and relay teardown against
  that **actual** ELF digest/size. The historical
  `scripts/vpn-direct-routing/{verify-run.py,receipt_checks.py}` embeds a stage7
  core/APK identity; it is **not used by the new CI runner** and must not certify a
  new core. Do not reuse that reader for another image without parameterizing
  its digest/size and binding the current build/host receipts first. Until that
  readback exists for the requested image, the direct qualification gate remains
  unaccepted even if its JUnit method passes.
- `ProfileRoutingInstrumentedTest#twoApplicationsInOneTunnel` and
  `ProfileRoutingUiInstrumentedTest#editChainAndAppAndSwitchProfile`:
  the same owned runner with `--lane new --profile-peer PEER_APK`, exact digest,
  normal helper plus the separately built `helper/build-helper.py --peer`.
  Pass both explicit `--test-class` selectors as documented in
  `scripts/core-android-integration/README.md`. It supplies `proof_profileRoutes`
  and host ports; `HostRelay.check_profile_routes` takes the actual digest and
  checks per-UID TCP/UDP and the real receiver path. Missing connection-owner UID
  capability is a blocked prerequisite, never a skipped green profile test.
- `XrayLoopbackInstrumentedTest#convertedClientsReachTheLocalHttpServer`:
  `scripts/test-xray-loopback.py --adb "$SDK/platform-tools/adb" --serial
  "$OWNED_SERIAL" --xray "$VERIFIED_XRAY"` on a separately prepared, installed
  disposable emulator. Request `--require-reality-mldsa65
  --check-converted-mldsa65 --check-mixed-reality` only for a verified capable new
  ELF; old native-provider expectations use the old default explicitly. This
  runner generates local fixtures/arguments and checks exact positive/negative
  receiver sets; invoking the Android method without it produces an assumption,
  not qualification. Bind installed APK/core/Xray hashes and retain its output.
- `WidgetBoundHostInstrumentedTest#leaveRenderedBusyActionForActualProcessRecreation`:
  `scripts/client-quality/run-owned-emulator.py --widget-host --widget-recreation
  --animation-scale 1` with the matching helper and fresh owned AVD. Preserve the
  two ROOT/DISCONNECTING and VPN/CONNECTING preparations, kill only the recorded
  old app PID through the harness, deliver the cached action and verify a stable
  different PID and actual handler acknowledgement. The preparatory method alone
  leaves intentional state and is **not a completed recreation gate**. Pick an
  ordinary safe `--test-class` for any subsequent instrumentation. The existing
  harness uses a local JDK/owned-output convention; see its CLI and source before
  scheduling it outside the coordinator environment.

The default CI deliberately does not own these host/recreation fixtures. A release
requiring them needs their separate, current-source artifact receipts in addition
to the default jobs. It cannot turn the explicit opt-in inventory into green
coverage by suppressing assumptions or renaming a smaller count.

## Lightweight checks and coordinator validation

No Gradle or device is needed to run:

```sh
python3 -B scripts/ci/android_inventory.py --output build/ci-android/inventory.json
python3 -B -m unittest discover -s scripts/ci -p 'test_android.py' -v
git diff --check
```

The tests exercise the actual shared planner/readers with mutations: unclassified
methods, wrong old/new selection, API26 no-ops, skip/failure/fake summaries,
duplicate ZIP entries, wrong native digest/machine or capability schema/revision,
unexpected stamp, arbitrary old CLI failure, signer parsing, lingering fixture UID
and transport timeout retention. They do not compile Kotlin or execute Android.

The coordinator must run the workflow/general suites on API26/API35, preserving
all failures. Check helper install/signature/UID, actual grantbind, no skips,
exact per-method logs and current core lane before accepting. The separate
capable-new APK and opt-in fixture gates remain explicit until actually run.
