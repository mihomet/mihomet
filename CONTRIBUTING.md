# Contributing to Mihomet

Thanks for your interest! Mihomet is an Android client for the
[mihomo](https://github.com/MetaCubeX/mihomo) core, licensed under **GPL-3.0**.
By contributing you agree your work is licensed under the same terms.

## Development setup

- **JDK 21** and the **Android SDK (platform 37)**. The wrapper pins Gradle 9.3.1;
  AGP 9.1.0 uses built-in Kotlin 2.3.20. Do not reapply `kotlin-android`.
- On memory-constrained hosts, keep the configured two-worker limit and run
  emulators separately from release/R8 builds.
- The mihomo core binary is **not stored in git** — it is downloaded on the
  first build (see `gradle/mihomo-core.properties` for the pinned version and
  checksums). The `.mihomo-core-cache/` directory makes subsequent builds
  offline-friendly.

```bash
./gradlew compileDebugKotlin   # fast compile check
./gradlew testDebugUnitTest    # unit test suite
./gradlew assembleDebug        # debug APK
./gradlew assembleRelease      # unsigned without KEYSTORE_* environment variables
./gradlew lintDebug detekt     # existing baselines must not conceal new issues
./gradlew assembleDebugAndroidTest # device tests, including bundled-core validation
```

For local wire compatibility checks, install the debug and androidTest APKs in a
booted emulator and run `python3 scripts/test-xray-loopback.py --serial
emulator-5554 --adb /path/to/adb --xray /path/to/xray`. This starts an isolated
loopback-only Xray instance and temporary HTTP/TLS servers, then checks converted
clients through the bundled Android core. It never uses your active Xray
configuration or contacts a public proxy. The optional device test is skipped
when this harness has not supplied its ephemeral fixture.

Choose the expected REALITY behavior before running the test. The default
reproduces the `core-v1.19.34-mihomet.1` provider's loss of `pqv`. Use
`--require-reality-mldsa65` for a core with ML-DSA-65 support, including when
testing it inside an older app. The test uses Xray's `mldsa65` command to
generate temporary keys. The native provider must reach the signed peer with
the correct key and reject both a different key and an unsigned peer.
Add `--check-converted-mldsa65` to check the same cases through a compatible
app's VLESS URI and Xray JSON converters. For a separate Preview installation,
also pass `--preview`. Both modes check the malformed URI and ordinary REALITY.
For the partial-import revision, add `--check-mixed-reality` to both signature
flags. Rebuild the instrumentation APK first. The test checks the surviving
signed peer, the rejected selection, an empty provider, and the conversion
report for plain URI lists, base64 lists and Xray JSON.

The [2026-11-27 verification record](docs/verification-2026-11-27.md) describes
the tested device matrix, release checks and remaining portability limits.

## Ground rules

1. **User-facing strings go through resources.** All UI copy lives in
   `app/src/main/res/values/strings.xml` (English) and
   `values-ru/strings.xml` (Russian). Do not hardcode text in Composables or
   ViewModels.
2. **No new hardcodes for core integration constants** — ports, fwmarks, TUN
   settings and root paths live in `CoreConstants.kt`.
3. **Tests for pure logic.** Subscription parsing, config generation and
   helpers must come with unit tests. Xray/Happ changes also need sanitized
   fixtures and a check against the pinned core; do not equate YAML shape with
   wire compatibility. Record public fixture provenance and hashes.
4. **Both connection modes must keep working** (non-root VPN and root TProxy).
5. Run the checks above before opening a PR; CI will run them again.

## Releasing

Push a GitHub-verified signed annotated tag `v<version>`; the release workflow
builds and signs the APK. Tags with a prerelease suffix, such as
`v1.3.10-beta2`, are published as prereleases and do not replace the latest
stable release. Stable version tags, such as `v1.3.10`, become the latest release.
Signing keys are provided via repository secrets (`KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) and never committed.
