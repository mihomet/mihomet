# Widget and icon quality — 12 December 2026

New native goal, accepted parent `183679028063c95fa62fc4ebc5a5b7464a3bcca3`, same isolated `codex/client-quality` worktree. The completed client-quality kit is immutable. Main, core/pin, releases, physical phone/VPN and social accounts are excluded. No new agents/chats.

## Import checkpoint

- Read the assigned `app-widget-stage.md`, complete manifest and merge-scope. Verified all 24 frozen entries and patch SHA-256; eight new files were absent before import.
- Baseline actual `ServiceStateStrictTest` + `CoreWatchdogLifecycleTest`:17 tests, no failures/errors/skips, JDK21/one worker/shared build lock. Log and XML retained under `work/widget-quality`.
- Applied only the16 tracked widget deltas relative to `dc792f9` with `git apply --3way`. No conflicts. Imported eight new files only after exact source hash checks. Both accepted RU/EN `logs_export_privacy` strings remain present. `work/widget-quality/import-receipt.json` identifies inputs and scope.
- Existing imported WidgetSize/ServiceStateStrict and connected Dashboard/watchdog tests passed:23 tests,0 failures/errors/skips. Debug and Android-test APKs built successfully. Actual WidgetAppearance/host/animation execution is the next gate; no Android result is claimed yet.

## Required acceptance gates

1. ServiceState ownership/readiness, VPN/ROOT failure/cancel/retry, repeated actions and process recreation; actual service/application/tile/dashboard/boot/watchdog/revoke callers.
2. One application collector and non-decrypting preferred-mode flow; quality visibility/network/buffer fixes retained.
3. Five breakpoints, both orientations/locales, font100/200%, phases, RemoteViews apply/reapply/parcel and actual AppWidgetHost/resize on owned API26/35. Monet day/night and changed wallpaper on Android12+; readable fallback on API26.
4. Launcher activity icon resource and adaptive splash/safe-circle. Attached host animation with enabled scales and distinct compositor frames; skips are not success. Early captures must not substitute for rendered state.
5. Actual separate-UID controlled TUN start/stop after integration; state/model ROOT tests do not establish physical root/firewall or Xposed behavior.
6. Final-input JDK21 compile/JVM/detekt/lint/debug/release/AndroidTest, exact APK source/hash/cert/manifest/unchanged nested core pin, screenshots/animation and a new separate kit.

All heavy work runs under one outer shared build lock, with bounded Gradle/emulator resources. Preserve failed attempts, do not interrupt foreign processes. Current review/test questions remain open until backed by actual regressions and Android evidence.

## Lifecycle and actual Android checkpoint

- Existing `WidgetAppearanceInstrumentedTest` ran unchanged on fresh owned API26/API35 AVDs with all three animation scales explicitly1 and restored afterward:7 tests on each API,0 skips. Retained106 PNGs per API, command/UID/APK receipts and logs under `work/widget-quality/appearance-api{26,35}-attempt1`. The two Android12-only methods return early on API26; they do not establish Monet there. Existing animation assertion covers VPN connecting only and does not save its compositor frames.
- Two new ServiceState regressions failed before the fix: another-mode START changed CONNECTED to CONNECTING, and another-mode cleanup cleared a pending start. Exact failing XML/log is in `state-regression-before`. Added ownership checks and watchdog reconnect phase handling. Targeted ServiceState/watchdog/connected Dashboard tests then passed26/26,0 skips; debug + Android-test APK builds passed (`lifecycle-fix-attempt1`).
- Added actual handler tests with a recording Android Context for rendered/stale STOP, failed dispatch, busy taps and the Quick Settings tile. Tile now stops the actual mode, uses the non-decrypting preference flow and observes connection phases. Services coalesce repeated STARTs; a queued VPN START no longer clears an already received STOP. Real duplicate STARTs are also checked inside the separate-UID TUN cohort.
- Renderer now reads the pending connection mode before the preferred mode, so a ROOT boot/start cannot be labelled VPN while not yet ready. This extra caller regression and final source inputs still require the next Android run.
- `cmd appwidget` returned `No shell command implementation.` on both images; these setup failures are retained in `lifecycle-api{26,35}-attempt1` and are not test passes. The next runner inspects the separate `appwidget` command's live help before granting bind permission to the task-only helper.
- Added a separate-UID bound AppWidgetHost helper and a640-case resize/configuration matrix, persisted compositor frames for VPN/ROOT connecting/disconnecting, and actual synthetic-wallpaper palette checks. These are new verification work, not yet claimed successful. All heavy stages remain under one outer shared lock.

## Bound-host verification follow-up

- On the current lifecycle APK, all6 actual widget/tile handler tests passed on both APIs. The controlled import/consent/TUN/start/stop test passed on both, including3 duplicate actual START commands with unchanged connection start and ready TUN. `host-api{26,35}-attempt1` retains the evidence. That same attempt rejected the new bound-host class because its `@Before` accidentally returned a value; corrected to explicit Unit. Those rejected methods are failures, not Android passes.
- `host-api26-attempt2` proves cached ROOT STOP and stale VPN CONNECT recovery after actual app PID changes. ROOT STOP reached the recreated process; ROOT is synthetic state and command coverage, not a surviving physical daemon/firewall check. All4 VPN/ROOT connecting/disconnecting animations passed in the bound separate-UID host with compositor frame pairs saved.
- API26's640-case matrix reached the RU landscape fixture, then a late provider options refresh overwrote the manually supplied RU payload using the app's still-English resources. The test now aligns provider application configuration with the same host fixture and restores it afterward. Expected strings/assertions are unchanged; failed PNGs/JSON/log remain.
- API35 diagnostic attempt3 captured an actual helper crash: `getResourcesForApplication("org.mihomet.app")` was filtered by package visibility. Add only that package to the task helper's queries; no application permission expansion. The earlier timeout alone was insufficient to diagnose this.
- A connected Dashboard regression also failed before its fix: pending external VPN start was not shown because Dashboard observed only isRunning. Dashboard now observes phases, cancels obsolete spin-down delay, and chooses a pending mode when cancelling. Positive checks for this new runtime input are still pending.
- Final acceptance/build/kit remains open. The accepted client-quality kit is untouched.

## Start admission and palette follow-up

- Phase/Dashboard targeted JVM checks (27 tests), detekt/lintDebug and debug/AndroidTest builds passed on the captured `phase-host-build-attempt3/tested-source` inputs. API35 attempt4 stopped at process-recreation recovery: app creation was still in flight when the20s deadline ended. It is retained as a failed attempt, never a PASS. The next runner measures recovery with a bounded60s allowance and also captures ROOT logs.
- Caller review found that a rejected `setStarting` still launched the service startup coroutine. The state method now returns admission; both actual START handlers reject foreign active/pending/stopping owners before work begins. ROOT teardown is armed only for admitted startup or an appropriate cached STOP, so destruction of a rejected service cannot tear down another mode's firewall. Tests cover both directions and re-admission only after a completed stop. Verification of these new inputs is pending.
- VPN startup resource cleanup retains the pending owner; watchdog replacement no longer clears ownership before re-entering startup. This avoids a DISCONNECTED gap admitting the other mode.
- Monet test expectations now follow existing layout roles: CARD/EXPANDED use `widget_power_off_content`; TILE/STRIP/PORTRAIT use `widget_status_on`. No runtime colors/XML were changed for this test correction.

- API26 attempt4 completed successfully on the captured attempt3 build:8 handler tests,4 compositor animation cases,640 bound-host resize cases, both actual PID-recreation cases, and the controlled separate-UID TUN cohort (including duplicate STARTs). All requested instrumentation methods passed with0 skips. The later admission/readiness changes still require their own final-input run.

- The first full979-test JVM candidate stopped on a test cleanup timeout: virtual test time advanced5s while the ViewModel was waiting for a real IO cancellation. The failing XML is retained in `final-candidate-6b27884`. Cleanup now awaits termination on a real dispatcher with the same5s bound; behavior assertions are unchanged.
- Visual readback of API26's matrix exposed that the synthetic night override did not change host-loaded drawable resources: the night status color appeared on a day surface. The initial matrix therefore proves fit/resize only, not night palette readability. The strengthened fixture switches the actual owned AVD system night setting, restores it afterward, and asserts surface/mode/progress/control colors for every case. No runtime color workaround has been added.
