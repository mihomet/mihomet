# Capability admission and scoped Xray conversion

This client implements the stage7 schema contract from core commit
`da129c995a877b64ec12f7d5c2b74044b16607c9`, canonical patch SHA-256
`59f4a8485cf6fbef98c4acd13749395b8cde72a81a65833622f58636e1915553`.
The application parent is `a2ecfd59a7390c007c1c8129abff0539ebe0415d`.
This change does not change the packaged core pin or publish the experimental core.

## Admission

`CoreRequirements` strictly validates explicit schema-1 requirements, then derives
requirements from the generated behavior after overrides. Generation retains the
original explicit requirements even when an override removes the marker. Exact
revision 1 is required independently for native bounded burst, REALITY ML-DSA-65,
finite Xray observatories and scoped subjects. Missing/unknown revisions or malformed
native fields refuse the feature profile. Offline import, refresh and manual edit
validate and retain supported semantics without requiring a connected controller.

A feature profile is admitted using the executable actually selected for that
operation. Discovery has no profile arguments, controller secret, HWID or inherited
environment. Stdout is limited to 16 KiB, stderr to 4 KiB, and the subprocess has
a deadline and cancellation cleanup. The JSON token validator rejects duplicate
keys before the structured decoder examines schema, implementation, IDs and types.
Unknown capability IDs are rejected; additive report fields are ignored only with the
exact schema and implementation, and requested IDs/revisions must match exactly. A version string cannot satisfy a
capability request.

Bundled execution holds the installed APK-library inode open and executes feature
profiles through the held `/proc/<owner>/fd/<fd>` path. It does not create an
executable in application data. Root execution snapshots the selected installed
image to a private per-start root path under the install/start mutex. Both owners
remain open until readiness and authenticated report checks finish. Feature
configuration is also checked using `-t` on that owned image before TUN setup or
root DNS/firewall changes. The signature/hash/size update verification remains
independent of discovery.

Launch secrets are generated for each session and bound to the API provider at
the same time as the generated YAML. Feature launches compare the authenticated
controller report against CLI discovery. Bundled launch also checks the actual
child inode; root launch records inode and process start time. Root STOP checks
that receipt before each signal and retains a path-only compatibility branch for
sessions started by the earlier client. It performs no pattern-based cleanup.
Watchdog and temporary-probe launches perform fresh admission. Root watchdog
regeneration retains the active session's settings snapshot and rotates only the
controller secret, so listeners keep matching the installed firewall. Physical-network
routing refresh uses that same snapshot's IPv6 setting while resolving the current
interface. A full stop/start, including an accepted core-update restart, captures new
preferences and rebuilds both listeners and firewall. Capability failures
cannot select last-good; a legitimately selected last-good config is regenerated
with current settings and passes the same executable gates.

Ordinary legacy profiles without feature behavior or explicit requirements keep
the legacy executable path and require no new capability flag. Core refusal uses
fixed typed errors with EN/RU resources, without stdout, stderr or profile values.
Converter contract refusal is a persisted `NATIVE_CONTRACT_REJECTED` issue with a
fixed schema path and a localized warning.

## Xray mapping

The native path requires an explicit basic or burst observatory and a leastLoad
balancer. Existing leastLoad input without an observatory retains the previous
approximation and its loss warnings. The native representation requires finite
and scoped-subject revision 1; native bounded burst alone cannot authorize it.

Each original outbound resolves to exactly one configured runtime leaf. A mapping
entry preserves the original logical tag bytes and an explicit per-input scope,
while traffic, display names, dialer edges and fallback use the unique runtime
alias. Equal endpoints and observer-only subjects are not deduplicated. Named
DIRECT/REJECT leaves retain independent identities. Runtime aliases are bounded
to 256 UTF-8 bytes; source tags remain unchanged. Multiple expanded users/servers,
conflicting declarations and unresolved identities refuse the full native mapping.

Observer and balancer prefix selectors remain separate. A native balancer's leaf
membership is their intersection; only those actual members are hidden from the
main manual selector. Unobserved and observer-only leaves remain selectable. Overlapping pools,
multiple balancers sharing one observer, ordered substring/Go-regexp costs,
zero/auto values, expected, baselines, maxRTT, tolerance and explicit fallback
pass through the finite contract. The app does not execute Java regexes to
approximate Go cost matching. The actual owned core parser is the final syntax
and graph barrier. Basic/burst defaults, clamps and combined request/sample
budgets follow the accepted contract. Connectivity is refused pending a proved
protect/routing integration. Other converter losses remain reported.

Source diagnostics preserve anonymous scope/tag/runtime relationships, selectors,
cost order, cardinality and requirement revisions. Host/SNI/credentials/secrets,
HWID, URLs, labels and raw parser/log excerpts do not pass through these fields.

## Reproduction and qualification boundary

Use JDK 21 and one shared outer build lock. Set `MIHOMET_TEST_BINARIES` to a
folder with the immutable stage7, stock-control and accepted-stage5 Linux/amd64
images to enable actual executable tests; `MIHOMET_TEST_CORE` identifies stage7.
`MIHOMET_TEST_EVIDENCE` selects the synthetic executable evidence directory.
Without these variables the portable JVM tests still run, but no host executable
qualification may be claimed from that run.

```sh
JAVA_HOME=/home/misha/.jdks/jdk-21 \
flock -x /home/misha/Projects/mihomet-collaboration/build-resources.lock \
./gradlew --no-daemon --max-workers=1 \
  '-Dorg.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8' \
  compileDebugKotlin testDebugUnitTest assembleDebug assembleRelease \
  assembleDebugAndroidTest lintDebug detekt
```

`scripts/test-core-preflight-identity.py` independently exercises held-inode exec,
atomic selected-path replacement, private root-image ownership and child cleanup
on Linux, under the same outer lock. The JVM executable matrix tests identical
selected path/version with stage7 → stock → accepted stage5 → stage7. The expected
feature result is admit/reject/reject/admit; legacy config parses on every image.
Authenticated controller tests check CLI/REST equality and missing/wrong-secret 401.

Final delivery evidence binds exact source, command results, test XML, APK/core
hashes and the canonical application patch. Earlier failed attempts remain in the
attempt history and are not final evidence.

Android qualification of the new core is an independent stage8 gate: all three
Android ABI/API26 builds; task-owned API26/API35 runtime with a separate UID;
bundled held-FD exec/SELinux and TUN/protect behavior; root snapshot exec/receipt,
TProxy and routing; ARM execution and physical-root verification where required.
Building an androidTest APK does not execute it. Host identity/parser/controller
results do not prove any Android/ARM/TUN/TProxy gate. No ADB/phone operation,
release/signing/pin update or push is part of this change.
