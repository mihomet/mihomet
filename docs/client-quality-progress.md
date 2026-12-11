# Client quality — 2026-12-11

Goal: verify conversion, diagnostic privacy, network/resource lifecycle and first connection; prepare an evidence-based tester kit.

## Scope and baseline

- Isolated `codex/client-quality` worktree from `dc792f9`; main checkout and core repository are outside this change set.
- Read project rules and existing converter/privacy/network tests. Existing panels/exporters/Xray corpora are the starting point; no production subscriptions are used.
- Go/race/reference containers and host workers were absent at the resource check before Gradle; builds use JDK 21, one worker, 2 GiB heap. Later ADB commands were confined to fresh owned emulator serials for native `-t`. No physical phone, phone harness, APK installation, release or core/pin change. Heavy stages use the shared `build-resources.lock`; foreign jobs are not interrupted.
- Baseline compile/JVM task succeeded in this isolated worktree. Final full run: 947 JVM tests, no failures/errors/skips; compileDebugKotlin and detekt succeeded. Counts come from this worktree’s JUnit XML, not a different checkout.

## Executed host checks

- Existing provenance-bearing corpus: 33 panel inputs, 4 exporters, 3 WireGuard inputs, 9 public Xray inputs. Fifty positive sources yield 100 converted/runtime YAML graphs; the unsupported KCP negative remains rejected. Accounting, semantic graph validation and loopback runtime defaults pass. Existing captures/expected manifests were not changed.
- Synthetic balancer regression varies four literal prefixes (including regexp characters and Unicode) across 1, 2, 7, 11 and 37 members.
- Real loopback HTTP/WS against ViewModels proves hidden/stopped Dashboard, Connections and Logs do not poll/reconnect, and visible Logs has one socket. Explicit persistent logging opens one socket only while a service runs. Watchdog virtual-time tests prove the restart budget and stale/user-stopped generations.
- Native pinned x86_64 core `-t`: 100/100 generated files passed on API 26 and 100/100 on API 35 (200 independent process checks). Hash/size match the unchanged pin. Fresh AVDs were stopped and writable images removed. No APK was installed. Final debug/release/APK, Android-test compilation and lint checks passed.

## Evidence limits

Native Android parser execution is distinct from application instrumentation or an established VPN/TProxy session. Application UI instrumentation has not been executed because APK installation is outside authorization. Real carrier handoff, OEM sleep, root routing, boot execution, Telegram reliability, Android application RSS/CPU, battery drain and temperature are not measured. Both tester guides specify bounded follow-up checks; these limitations are not presented as passed tests.

## Confirmed regressions and verified fixes

- Three source-export failures reproduced first: arbitrary JSON keys/numeric secrets; sing-box group/default/final links; Xray observation/fallback links. Canary tests now cover JSON, YAML, URI, VMess, Base64, WireGuard and malformed inputs. Literal Xray costs are evaluated as substring matches; when labels cannot preserve that relation, the export encodes the same finite matched set as a regexp.
- Ordinary log copy/share previously copied raw messages. Both paths now use fixed summaries and safe levels; details remain local. Added RU/EN explanation.
- Runtime AUTO incorrectly identified a panel selector named PROXY as its own fallback and could collide with an existing AUTO. Regressions reproduced; group synthesis now preserves provenance/defaults and allocates unique names. Servers reads the runtime graph rather than synthesizing a second divergent graph.
- Log buffer test reproduced unbounded payload length and arbitrary level cardinality. Retention now caps payloads at 4096 characters and levels to the known set while retaining received counts.
- Hidden Connections polling reproduced with a real loopback HTTP server. Dashboard/Logs/Connections monitoring is gated by active UI subscriptions and running state; persistent logging is separately gated by running state. Watchdog tests cover bounded crashes and obsolete/user-stopped generations.
- Initial host resource baseline: 10,000 oversized repeated logs retained 1000 × 4096 characters (at most 8,192,000 UTF-16 payload bytes, excluding objects); the loop consumed 5466 ms wall / 6240 ms process CPU on this host. Snapshot equality now compares the monotonic count before long equal message lists; the final bounded sample below records the changed path. 33 panel inputs represented 704 source nodes; 24 local HTTP probes made 24 requests with peak concurrency 8. These are JVM results, not device power measurements.

The successful final JVM/detekt run supersedes failed intermediate runs. The latter included intentional regressions and test-fixture shutdown problems; none is counted as successful lifecycle evidence.

## Additional review regressions

- Xray `users`/`clients` array items keep `id`/`flow`/`encryption` schema keys; arbitrary fields remain masked.
- Generated tag IDs are injective even when undefined references precede definitions. Unknown references remain unresolved in either traversal order.
- Unknown subtrees cannot retain numeric tokens under familiar keys (`value`, `expected`, `v`), nor promote their children into supported schema.
- Automatic Xray costs depend on original matched text. Anonymized source now explicitly marks `AUTOMATIC_COST_TEXT_REDACTED` and stores effective per-outbound weights and first-match indices in `_mihometDiagnosticCosts`. Tests include literal/regexp, zero, fractional/absent/negative values and ordering. This is diagnostic metadata, not a runtime cost-mapping feature; JVM matching is limited to common RE2-compatible patterns.
- A loopback regression proved that provider disposal cancelled delayed engine closes while leaving retired clients usable. Disposal now closes all retired/current clients. Unrelated settings preserve the current client.

## Latest bounded resource sample

```json
{
  "environment": "JDK 21 JVM; loopback HTTP only; timings vary with JIT and host load",
  "samples": {
    "logBurst": {
      "received": 10000,
      "retainedEntries": 1000,
      "retainedPayloadCharacters": 4096000,
      "payloadUtf16UpperBytes": 8192000,
      "wallMs": 53,
      "processCpuMs": 200
    },
    "panelConversion": {
      "fixtures": 33,
      "sourceNodes": 704,
      "wallMs": 312,
      "processCpuMs": 1380
    },
    "subscriptionStreamAndConvert": {
      "nodes": 512,
      "requests": 1,
      "sourceBytes": 35739,
      "convertedBytes": 35738,
      "downloadCapBytes": 20971520,
      "wallMs": 92,
      "processCpuMs": 410
    },
    "localHttpNodeTest": {
      "nodes": 24,
      "requests": 24,
      "peakInFlight": 8,
      "wallMs": 199,
      "processCpuMs": 560
    }
  }
}
```

Payload bytes exclude object/list overhead. CPU time is whole JVM process time and can exceed wall time. Single-host timing is not a battery or thermal estimate.

## Lifecycle and first-connection evidence boundaries

| Path | Evidence | Limit |
|---|---|---|
| Wi-Fi/mobile selection, obsolete losses, capability refresh | Existing `PhysicalNetworkStateTest` passes; tracker registration generation and serialized close path inspected | Platform callbacks compiled in instrumentation; no real carrier switch executed |
| Restart while user stops or replaces session | New `CoreWatchdogLifecycleTest` executes production watchdog with exited fake processes and virtual time | No service crash was induced on a phone |
| Screen/background resources | Real loopback Connections/Logs and persistent-logging lifecycle tests; real Dashboard ViewModel + DataStore/HTTP/WS test executes subscriber gating, 45 traffic frames, exact 30-point retention and memory updates | Actual Android graph/idle RSS and power require device follow-up |
| Selected subscription refresh | Existing bounded-stream/failure/refresh-policy suites pass; DAO transaction/atomic file merge inspected | Room/Keystore refresh races require app instrumentation; not claimed executed here |
| Import/onboarding | Confirmation queue, failure metadata, source export, VPN consent and startup-readiness paths traced; parser/deep-link/core-probe JVM suites pass | Compose flow/consent tests compiled; UI not driven by installing an APK |
| First default selection | Panel PROXY, generated fallback, occupied AUTO/PROXY and arbitrary balancer pools have regressions; generated graphs pass native `-t` | Native parsing alone does not prove remote credentials, TUN traffic or TProxy routing |
| Reboot | Opt-in/last successful mode/consent gate and receiver scope cleanup inspected | No reboot or autostart on a user device |

## Local commits

- `690ce74` — diagnostic/source privacy, schema/graph regressions, fixed log summaries.
- `3b1f731` — panel defaults, unique generated names and runtime/UI group consistency.
- `123cea9` — monitoring cancellation, log bounds, retired engine cleanup and resource/watchdog regressions.

The final documentation/corpus commit records the remaining build and packaging evidence. No push or release is part of this task.

## Build and tester kit

- JDK 21, `--no-daemon --max-workers=1`, Gradle heap 2 GiB / metaspace 512 MiB. Full JVM/compile/detekt: success. Separate `assembleDebug assembleRelease assembleDebugAndroidTest lintDebug`: success in 12m 53s.
- Three ABI debug APKs are signed; three ABI release APKs are unsigned. `apksigner` checked each status. Exact SHA-256 and byte size of each embedded core match the unchanged pin (`core-v1.19.34-mihomet.1`) for arm64-v8a, armeabi-v7a and x86_64. APK checksums and sizes are in the kit manifest.
- Lint has no unfiltered errors; 55 warning entries remain. No baseline, dependency/build file, application version or core pin was changed. Android instrumentation was compiled only.
- Tester output: `/home/misha/Documents/Codex/2026-12-11/mihomet-app/outputs/client-quality-2026-12-11/` and sibling ZIP. Contains six APKs, RU/EN guides, synthetic graph examples, counts/native/parser/resource/build evidence and `SHA256SUMS`. No install, push or release.

Reproduce host checks in this worktree (heavy stages remain sequential):

```sh
flock -x /home/misha/Projects/mihomet-collaboration/build-resources.lock \
  env JAVA_HOME=/home/misha/.jdks/jdk-21 ./gradlew \
  compileDebugKotlin testDebugUnitTest detekt --no-daemon --max-workers=1 \
  '-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8' --console=plain
flock -x /home/misha/Projects/mihomet-collaboration/build-resources.lock \
  env JAVA_HOME=/home/misha/.jdks/jdk-21 ./gradlew \
  assembleDebug assembleRelease assembleDebugAndroidTest lintDebug --no-daemon --max-workers=1 \
  '-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8' --console=plain
```

`ClientCorpusVerificationTest` writes the native YAML inventory. Each Android native check used the verified x86_64 executable with `-t -d <isolated-fixture-home> -f <inventory-file>` on an explicitly owned emulator serial; geo assets came from the app. It did not start the app, proxy service or TUN. Raw captures/expected snapshots remain unchanged.

## Completion audit and follow-up — 2026-12-12

The full suite now has **947 passing JVM tests** after adding a real Dashboard ViewModel + DataStore/loopback regression. Forty-five traffic frames leave exactly the latest 30 samples; active graph/memory/connections endpoints close when hidden and stay closed when the service stops. The test controls virtual time separately from real socket delivery; a failed intermediate full run exposed a test-clock race and was corrected before recording success.

The resource sample also executes one streamed, chunked local HTTP subscription with 512 synthetic nodes through the production byte-limit reader and converter. It checks one request, exact body, imported count and semantic YAML validity. Room/Keystore profile persistence is outside this host sample. No runtime source changed after the verified APK build (`123cea9`); subsequent commits add tests/docs only.

The authorized local fixes, host checks, native parser checks, six APKs and reviewed tester materials are ready. The broad goal remains open for actual Android import/consent and live networking/resource evidence: app instrumentation, real VPN/root traffic, sleep/handoff, reboot, Telegram and physical battery/temperature have not been executed. Existing authorization explicitly excludes automatic APK installation and physical phone access. This is an execution limit, not a passed device gate. No additional runtime change is justified solely by those unknowns.

## Acceptance follow-up — contextual privacy and selection

The coordinator reproduced a remaining source-export leak in VLESS `settings.value`, `settings.expected` and string `settings.version`. An intentional regression failed on the previous code. Numeric pass-through now requires the actual source path and protocol; arbitrary known-looking leaves in unrelated settings remain masked. Misplaced `costs` cannot emit effective-weight metadata. Positive checks preserve real strategy expected/maxRTT/tolerance/costs, WireGuard MTU and native group interval/tolerance. `DiagnosticSourceSemanticsTest` and `ConversionDiagnosticTest` pass (31 tests); detekt passes. These runtime changes supersede the earlier APK equivalence statement: the tester APKs need rebuilding after the remaining selector corrections.

Curated selection regressions reproduced on the actual Proxies ViewModel/DataStore/loopback controller: profile override, relevant settings rebuild, helper selector before MATCH, GLOBAL leaf return, cross-profile nonselect root and stale persisted preference before live `now`. A separate connected Dashboard startup regression reproduced the same first-selector error. The shared root resolver now follows a group targeted by MATCH, or an outer selector reaching real nodes when MATCH is absent. Generator, Servers and Dashboard use it. Explicit native MATCH to a leaf remains unchanged. Reloads cancel obsolete jobs; profile overrides reach the offline graph; relevant settings rebuild it; GLOBAL selection preserves its rule root. Live `now` takes precedence while startup can explicitly restore a valid saved selector member. Unrelated settings no longer overwrite the effective live node. All 34 targeted tests and detekt pass. The Unicode/punctuation generator fixture was quoted after an intermediate YAML-fixture error; no such failure is counted as a passing check. Existing baseline/native corpus evidence is retained; final compile/JVM/static/APK gates are now pending for these runtime changes.

### Connected delay-probe boundary

After the first full acceptance build passed (960 JVM tests; compile, detekt, lint and all APK variants), a connected caller check found that both offline delay-probe paths still passed the original YAML. A production ViewModel regression proved that a profile override showing `PatchedNode` on Servers instead tested the original Alpha/Beta/Gamma graph. Both callers now receive the already-generated runtime snapshot; the source viewer still uses the original source. The regression also checks random-controller-ready probe input has no traffic/TUN listeners. It executes the production generator boundary without spawning a native process or accessing ADB. Final verification and kit rebuild must use the subsequent source commit, not `4647971`.

### Shared DAG gate and updated emulator authorization

The coordinator's actual compiled root-selection probe found exponential path enumeration without MATCH (31 groups: 4677 ms; 37 groups: 10-second process timeout). The new shared-DAG and deep-chain regressions fail on that implementation. Root scoring now uses an iterative queue and one visited set per candidate, counting distinct leaves once; MATCH precedence, outer-root choice and stable ties remain unchanged. The exact coordinator Java probe against freshly compiled production code now selects g0 for all depths: 19 groups 40.538 ms (cold), 25 groups 1.921 ms, 31 groups 0.414 ms, 37 groups 0.316 ms. Shared DAG, cycles, duplicate paths and 12,000-deep chain pass, along with connected selection/probe regressions and detekt.

The updated assignment explicitly permits APK/instrumentation/helper installation in task-owned `client_quality_26/35` AVDs. Earlier notes about installation being outside authorization are historical and no longer block these gates. Actual import/consent cancel+accept, start/stop and separate-UID controlled-endpoint tunnel evidence are now in progress. The physical phone and its VPN remain excluded. Goal remains active.
