# Core selection and app upgrades

The core update control installs a **root-mode executable**. VPN launches the
library supplied by the installed APK, including for temporary node probes. A
root download cannot update the VPN library. A newer APK supplies the VPN update.

Root startup compares the actual executable versions, including the numeric
`mihomet.N` revision. `core-v`, `v` and undecorated release versions normalize to
the same value. A newer downloaded core survives an older APK; an older download
is superseded by the newer bundled core. For equal versions the APK image wins
when bytes differ. A missing/empty install can be provisioned; an unknown
nonempty executable version causes a diagnostic refusal rather than a guessed
upgrade based on its size or a stale `installed_core_version` file.

Selection and launch hold the same update mutex. Root startup executes a private
snapshot, checks the generated post-override requirements and supported config,
then verifies controller identity and ownership of all configured sockets. Only
once startup and firewall readiness succeed is this inode promoted to the root
install path. Admission, identity, readiness or cancellation failure before
promotion leaves the old installed image available. Promotion keeps the old
image as `mihomo.bak`; identity or version-marker commit failure restores it.
Renaming the running snapshot preserves its inode and the receipt used by STOP.
Geo assets are prepared before configuration admission, including on a first run.

The downloader still requires the detached signature against the embedded public
key, manifest/tag/minimum-client/ABI validation, exact size and SHA-256, and an
isolated controller/loopback compatibility probe. Version comparison grants no
capability. Downloads below either the bundled or installed release are refused;
equal versions may be reinstalled. The staged CLI version must match the signed
release. No local unsigned manifest is accepted through this path.

An active root session's generated config is checked before a downloaded image
is installed. Its restart rechecks the actual installed digest, capabilities and
captured session config before replacing the daemon. Refusal before replacement
keeps the old daemon. A failure after daemon replacement rolls back the running
session/firewall, not automatically to another profile or executable. Installation
and running version are therefore shown separately. A successful install does
not certify a later asynchronous daemon restart. Offline saved profiles are
checked when selected for startup; the updater does not rewrite them to fit a
candidate or claim it tested every inactive profile.

No storage schema change is needed for the move from the stable
`core-v1.19.34-mihomet.1` bundle to `v1.19.35-mihomet.2`. Room v6, profile files,
overrides, saved loss reports, DataStore keys, selected nodes, routes, ports,
controller settings and keyring are retained. A profile requiring a capability
missing from the selected image fails closed without deleting the profile or
silently substituting the last-good config. Legacy profiles do not acquire a
new capability requirement solely because the core version changes.

## Local verification

Focused JVM tests are `CoreUpgradeSelectionTest`, `CoreVersionTest`,
`RootCoreUpgradeTest`, `RootUpdateOwnershipTest`, `RootBootstrapCommandTest`,
`CoreUpgradeDataTest`, `CoreUpgradeArtifactTest` and `SettingsCoreVersionTest`.
Run them together with the root lifecycle/watchdog/last-good, admission and
compatibility suites, compile and detekt under the shared resource lock.

The filesystem tests execute production copy/identity/install/rollback commands
as an ordinary user in temporary directories. MockWebServer tests cover late
controller replies and UI version ownership. `CoreUpgradeArtifactTest` verifies
the existing public manifest signature without generating keys; optional
`MIHOMET_TEST_DIST` verifies the prepared candidate bytes but cannot authorize its
unsigned manifest. Optional `MIHOMET_TEST_CORE` exercises a release-stamped host
image with bounded CLI discovery, matching capability report/controller version,
and real API/loopback. When `MIHOMET_TEST_DIST` is supplied its manifest version
must also match. A separate synthetic unstamped CLI fixture (`1.10.0`) proves
version refusal without assuming that version for the optional host image.
None of this establishes Android root, SELinux, TProxy or physical ARM behavior;
APK and Android release qualification are separate gates.
