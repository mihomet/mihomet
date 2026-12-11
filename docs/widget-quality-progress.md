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
