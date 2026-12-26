# DNS policy integration verification, 2026-12-26

This integration preserves explicit Xray non-address DNS policies through
a static DNS outbound and an explicit capture binding. It does not update
the bundled release core.

## Evidence

Raw evidence is local at
`/mnt/DataNew/codex-evidence/mihomet-automation-core-23-Zd7lW7P8/integration/`.

| Executable | Android | Evidence | Result |
| --- | --- | --- | --- |
| Candidate | API 26 | `candidate-c1-26/` | Eight instrumentation tests passed on December 26 |
| Pinned | API 26 | `pinned-c1-26/` | Eight instrumentation tests passed on December 26 |
| Candidate | API 35 | `candidate-c1-35/` | Eight instrumentation tests passed on December 23 |
| Pinned | API 35 | `pinned-c1-35/` | Eight instrumentation tests passed on December 23 |

Each receipt records APK SHA-256 values, per-test results, memory samples
through teardown, normal shutdown and reaping. All four passed without OOM.
The December 26 readback verified all four receipts and rehashed their APKs.

The capture test uses TXT and HTTPS questions over a single TCP connection.
The candidate must return exact empty REFUSED responses with the original
question and ID. The pinned core must fail capability admission. Companion
tests cover source-safe report export, Russian buttons at double font size,
profile-key retention, import/refresh with DNS and executable admission.
These are x86_64 rootless emulators. They do not prove physical ARM, root
TProxy, or a full VPN TUN capture path.

Candidate core SHA-256 is
`7fd6aebfd4bf20c5fd01f3f370696070f6750747bd22d09ece5db05b9657d003`.
The core patch SHA-256 is
`1afd0a3d8f2b3970bc48f4f07afdac40d8aa389cb99846b05aaf5764d3bef6ad`.
The native integration is committed as `21078dd` on
`codex/141-dns-integration` in the core repository.
It matches the clean source projection used for the December 23 ordinary,
gVisor, race, vet and startup checks in the adjacent `core/capture-*.json`
receipts. Those checks were reused after verifying this match.

## Scope of capture

The Xray importer requires the policy-bearing DNS rule to be first and to
translate exactly to an unconditional destination-port-53 rule. A preceding
discarded rule also prevents capture. Conditional and repeated policy routes
are refused. Ordinary DNS routes with no blocking policy remain portable and
report resolver substitution.

The native capture field explicitly applies before routing at the local DNS
listener and TUN DNS relay. A native author cannot use earlier route-table
exceptions to narrow that opt-in. App-managed direct-domain and UID rules do
not bypass the capture policy. Ordinary DNS adapters remain independent.
The resolver publishes the service and capture policy together and reloads
the pair per capture TCP frame. Existing static DNS outbounds retain their
selected policy.

## Final application gates

Run through the shared build lock with two CPUs, a 2944 MiB memory maximum
and swap disabled. The log is `final-20261226/gradle.log`.

```sh
./gradlew compileDebugKotlin testDebugUnitTest assembleDebug assembleRelease
```

The command exited 0 with `BUILD SUCCESSFUL in 11m 40s`.
All 1,178 unit tests in 135 suites passed, with no failures, errors or skips.
Release vital lint reported no errors or warnings. Existing Kotlin and Gradle
deprecation notices remain in the build log.

Debug and unsigned release APKs were produced for arm64-v8a, armeabi-v7a and
x86_64 under `app/build/outputs/apk/`. These final APKs retain the pinned core.
The candidate-core instrumentation APKs described above are separate artifacts.

No release, tag, installation or bundled-core pin change is implied by these
checks. Physical-device and release qualification are separate gates.
