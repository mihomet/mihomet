# Client quality — 11–12 December 2026

Objective: converter correctness across services, diagnostic privacy, network/resource lifecycle, first connection and a verified RU/EN tester kit.

## Scope and current gates

Worktree: `codex/client-quality` from `dc792f9`, isolated under `/home/misha/.codex/worktrees/client-quality/mihomet`. The main checkout, site/quick-start/README, core repository, application version and core pin are unchanged by this task. All heavy commands use the shared outer `build-resources.lock`, JDK 21 and one Gradle worker with 2 GiB heap / 512 MiB metaspace. Foreign jobs are not interrupted.

The latest application code is `2c488f3`. Compile, **965 JVM tests** (101 suites; no failures/errors/skips), detekt and debug APK/Android-test assembly passed after the DAG/probe changes. Actual Android first-connection gates now passed on API 26 and 35. Final debug/release/Android-test assembly and lint passed on `c5eb8a9`: 0 lint errors, 55 warnings; the baseline was not changed. The first assembly completed but its lint rejected a legacy test receiver. That failed attempt is retained; `ContextCompat.RECEIVER_EXPORTED` fixed the cross-UID test registration, followed by narrow API 26/35 first-connection reruns. Earlier APKs from `123cea9` and `4647971` are historical evidence and are not current tester deliverables.

Task-owned fresh AVDs `client_quality_26` / `client_quality_35` may install the APK, instrumentation and bounded separate-UID helper. Every ADB action verifies the spawned AVD and uses its explicit serial. The physical phone, its VPN, the old phone harness and global ADB-server control remain excluded.

## Converter and diagnostic evidence

- Existing provenance-bearing corpus: 33 panel inputs, 4 exporters, 3 WG/AWG inputs, 9 public Xray inputs and 2 synthetic name-collision inputs. Fifty positive sources produce 100 converted/runtime YAML graphs with accounting and semantic checks; the unsupported KCP source remains rejected. Raw captures and expected manifests were not changed.
- Historical pinned x86_64 native core `-t`: **100/100 on API 26 and 100/100 on API 35**. The current 100-file inventory is byte-identical to that accepted inventory, so those parser runs were not repeated. This does not imply remote credentials, ARM execution or live networking. The fresh controlled VPN fixture has its own separate app evidence.
- Varying literal prefixes (regexp punctuation and Unicode) and 1, 2, 7, 11 and 37 balancer members have semantic regressions. No subscription/tier names or fixed member counts enter production selection.
- Canary source exports cover UUID, private/public/PSK/password, addresses, URLs/tokens/HWID, URI userinfo/query, headers, arbitrary names/fields, numeric tokens and malformed paths across JSON/YAML/URI/VMess/Base64/WireGuard. Unsupported/malformed source is omitted. Saved ordinary reports do not reconstruct raw source.
- Confirmed export fixes: `users`/`clients` array items retain schema keys; unknown references remain unresolved even before definitions; generated tags are injective; unknown subtrees mask familiar leaves. Numbers and numeric strings now require their actual schema path and protocol. The exact coordinator input with VLESS `settings.value`, `expected` and `version` exports `[redacted]`; real strategy expected/maxRTT/tolerance/cost values, WG MTU and native group interval remain useful.
- Xray substring/regexp cost matching preserves the finite match set. Automatic costs depend on original tag text: `_mihometDiagnosticCosts` explicitly records effective per-outbound weights and first-match indices plus `AUTOMATIC_COST_TEXT_REDACTED`. Tests include zero, fractional/absent/negative values, nonnumeric fallback, multiple nodes and ordering. This is diagnostic metadata, not a runtime capability; JVM matching covers common RE2-compatible patterns.
- Log copy/share emits fixed summaries and safe levels, with RU/EN explanations. Raw messages remain local. Structural diagnostics still reveal topology and recognized numeric settings; review before sharing. No claim of anonymizing every unsupported format or preserving arbitrary regexp semantics is made.

## Connected selection and delay-probe fixes

Actual Proxies ViewModel + DataStore + loopback controller regressions reproduced and now pass: `overridePatch` in offline graph; graph rebuild on relevant AUTO settings/test URL; helper selector before the MATCH root; GLOBAL leaf → RULE; same group name with a different type in a new profile; stale persisted preference vs live `now`. A connected Dashboard startup test checks the same real routing root and valid saved-member restoration. Unrelated settings do not overwrite the effective live node. Explicit native MATCH to a leaf is preserved.

Both offline delay callers use the already-generated runtime snapshot. A regression proved the old callers displayed `PatchedNode` but tested original Alpha/Beta/Gamma YAML; the final regression checks the actual production generator boundary and removal of traffic/TUN listeners in the temporary probe.

Without MATCH, root scoring now uses an iterative queue and a shared visited set per candidate, counting distinct leaves once. Meaningful shared-DAG and deep-chain tests failed before the fix; shared DAG, cycles/stable ties, duplicate paths and a 12,000-deep chain pass. The coordinator's exact Java probe against compiled production code changed from 31 groups / 4677 ms and 37 groups / 10-second timeout to 31 / 0.414 ms and 37 / 0.316 ms (one cold JVM sample; not a general performance guarantee).

## Network and bounded resources

- Real host HTTP/WS callers prove hidden/stopped Dashboard, Connections and Logs do not poll/reconnect; visible Logs has one socket. Explicit persistent logging owns one socket only while a service runs. Dashboard receives 45 traffic frames, retains exactly the latest 30, and closes graph/memory/connections monitoring when hidden/stopped.
- Production watchdog + virtual-time regressions cover at most three restarts, stale generations and user stop/replacement. Retired API engines are closed on provider disposal; unrelated settings retain the current client. Log retention is 1000 events × at most 4096 payload characters with bounded level cardinality.
- Host sample uses real bounded streamed subscription reading/conversion (512 nodes, one chunked local request), 24 local HTTP node tests capped at 8, panel conversion and a log burst. Payload bytes exclude objects; process CPU can exceed wall time. The sample below is JDK/host evidence, not phone battery/temperature.

```json
{
  "environment": "JDK 21 JVM; loopback HTTP only; timings vary with JIT and host load",
  "samples": {
    "logBurst": {
      "received": 10000,
      "retainedEntries": 1000,
      "retainedPayloadCharacters": 4096000,
      "payloadUtf16UpperBytes": 8192000,
      "wallMs": 99,
      "processCpuMs": 410
    },
    "panelConversion": {
      "fixtures": 33,
      "sourceNodes": 704,
      "wallMs": 545,
      "processCpuMs": 2350
    },
    "subscriptionStreamAndConvert": {
      "nodes": 512,
      "requests": 1,
      "sourceBytes": 35739,
      "convertedBytes": 35738,
      "downloadCapBytes": 20971520,
      "wallMs": 184,
      "processCpuMs": 820
    },
    "localHttpNodeTest": {
      "nodes": 24,
      "requests": 24,
      "peakInFlight": 8,
      "wallMs": 239,
      "processCpuMs": 720
    }
  }
}
```

## Android execution and evidence limits

API 26 and API 35 each passed **14 Android tests**: three external-import tests, six source-export/restoration tests including RU at320dp/2× font, two server/WireGuard selection tests, actual platform network-callback registration, boot-settings gates, and one real first-connection scenario. The13 unchanged tests are reused from the first passing cohorts; final first-connection uses the current test APK. Every cohort uses the identical current app APK (`b1900182c4783ab2a64e63636be607f66f559cc86c4e6a9c7704b5d5f7292058`).

Executed cohorts are identified separately; APK compilation is not counted as test execution:

| API | 13 unchanged tests: test APK SHA-256 | First-connection rerun: test APK SHA-256 |
|---|---|---|
| 26 | `539f0699b1c74c6f13ec726ed05cb684ce9f99ecfcb8284986f19b48bd56e096` (`ui-api26-attempt1`) | `80b74e542e564a657e456bca622997e0939ea2a41d3847c38262f6cceccfe94c` (`ui-api26-attempt5`) |
| 35 | `0a2800d9bf408b0969b4b75a5003d00ab2731c7725841fadd2800ecd358a7e65` (`ui-api35-attempt1`) | `80b74e542e564a657e456bca622997e0939ea2a41d3847c38262f6cceccfe94c` (`ui-api35-attempt3`) |

Final first-connection evidence: API26 `ui-api26-attempt5`, API35 `ui-api35-attempt3`, using test APK `80b74e542e564a657e456bca622997e0939ea2a41d3847c38262f6cceccfe94c`. Prior accepted attempts4/2 remain retained; the final reruns additionally exercise the lint receiver fix. Both execute actual VIEW import cancel/confirm, Android VPN consent cancel/accept, ready controller/TUN, normal UI start/stop and chunked subscription refresh without restarting the session. Visible Connected and `ControlledSocks` are asserted before screenshot, and visible Not connected after stop. Separate helper UIDs10079/10211 differ from appUIDs10077/10209. HTTP203.0.113.42:19808 gets the exact controlled marker with the selected SOCKS handshake only while connected; before/after requests fail. App services are absent after teardown. Fresh owned AVDs were stopped and writable images deleted.

Visual proof uses `connected-active-server.png` in each final run and `stopped-dashboard.png` after normal stop. API26 attempt5 `connected-dashboard.png` still captures an early **Not connected** compositor frame after the semantics assertion; it is retained unchanged and is **not** used as connected visual evidence. The later active-server frame correctly shows Connected + ControlledSocks. API35 final connected frames are correct. The coordinator contact sheet/receipt and a separate visual readback preserve this distinction. Semantics readiness alone does not guarantee that a screenshot has reached the next compositor frame.

Earlier failed attempts remain in the kit. API26 attempt1 exhausted queued mock responses during the real User-Agent search; a controlled-destination rule made the fixture channel rich and exactly one import request is still required. Attempt2 used an incorrect Compose matcher for a merged profile card. API35 attempt1 stalled behind background TLS in the single fixture worker; immediate SOCKS rejection outside203.0.113.42:19808 removed the blockage without changing production routes/timeouts. API26 attempt3's TUN proof passed, but its immediate screenshot showed stale Compose state; the final tests wait for and assert visible status/server. These intermediate results do not count as final UI success.

Each final run records six five-second PSS/CPU windows. PSS is KiB for the app process including instrumentation overhead; it excludes native core memory and is not device-wide RSS or a battery/thermal measurement.

| Condition | API26 PSS before→after KiB | API26 CPU ms | API35 PSS before→after KiB | API35 CPU ms |
|---|---:|---:|---:|---:|
| disconnected-dashboard | 134492→134322 | 29 | 228843→228927 | 1808 |
| connected-dashboard-graph | 131584→131853 | 254 | 228885→227432 | 174 |
| connected-background | 131386→131599 | 241 | 227669→227246 | 149 |
| connected-open-journal | 133436→133915 | 203 | 228444→228872 | 388 |
| node-test | 131854→132337 | 206 | 231928→232451 | 304 |
| subscription-refresh | 132341→135301 | 318 | 232451→234585 | 334 |

Actual carrier handoff, OEM sleep, rooted TProxy/firewall teardown, reboot/autostart execution, Telegram reproduction, ARM native execution and physical battery/thermal measurements are not established by host or AVD tests. The RU/EN guides specify expected behavior and bounded physical follow-up without accessing the user's phone. Callback registration/injected network events and boot-settings gates are reported at their actual scope.

## Local commits and tester deliverables

- `690ce74`: diagnostic privacy, supported graph semantics and log summaries.
- `3b1f731`: panel defaults, unique generated names and runtime/UI consistency.
- `123cea9`: bounded monitoring/logs and retired engine cleanup.
- `d4a4920`, `75eb7b5`: corpus, host resource sample and actual Dashboard lifecycle tests.
- `f26df35`: schema-context numeric privacy with reproduced canary regression.
- `4647971`: shared routing-root selection and connected selection regressions.
- `2c488f3`: iterative DAG traversal and generated override graph for delay probes.
- `721cbf1`: real import/consent/separate-UID TUN tests and bounded owned-AVD automation.
- `c5eb8a9`: explicit cross-UID test receiver flags, lint fix and final API 26/35 reruns.

Current RU/EN guides include 22 matching scenarios, safe report contents, bug template, source-export limitations and physical resource/handoff procedures. The current local kit is `client-quality-2026-12-12` under `/home/misha/Documents/Codex/2026-12-11/mihomet-app/outputs/`, with a sibling ZIP. It contains six ABI/variant APKs (debug test-signed, release unsigned), exact source/build hashes, independent signatures/manifest/core-pin evidence, all 101 JVM XML reports, Android logs/commands/screenshots, the test/helper APKs, fixtures and SHA256SUMS. All six produced APK byte counts and SHA-256 match the coordinator’s independent verification; those aapt/signature/core checks were reused, not rerun. The final app debug x86_64 bytes equal every executed emulator cohort. Earlier kits remain historical. No push or release is part of this task.

`evidence/acceptance-readback.json` verifies the source/evidence boundaries; `evidence/completion-audit.json` maps the assigned requirements to their exact evidence and limits. The sibling `client-quality-2026-12-12-verification.json` records the post-packaging audit of every file digest, archive member and local Markdown link. Its archive SHA identifies the delivered bundle. The final docs-only checkpoint does not change the APK inputs or require repeating the unchanged JVM/native corpus.

Heavy verification commands:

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
