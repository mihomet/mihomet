# Mihomet: your first connection

[Русский](quick-start.ru.md) · [Download latest stable APK](https://github.com/mihomet/mihomet/releases/latest) · [Project updates](https://t.me/Mihomet_VPN)

**Current stable release: 1.4.0.** [Download the latest stable APK](https://github.com/mihomet/mihomet/releases/latest). This guide was checked against **1.3.10 on December 11, 2026**; version-specific screenshots and behavior below describe that historical build. Check the current release notes for differences. Changes in `main` and test builds do not automatically reach your installed version.

Mihomet is an Android client for Mihomo with subscription conversion. **Bring your own subscription or configuration**: servers are not included. Android 8.0 or newer is required. Normal VPN mode does not need root.

## 1. Install the APK

1. Open the [website downloads](https://mihomet.cmd.page/en/#downloads) or the official [latest stable release](https://github.com/mihomet/mihomet/releases/latest). The [1.3.10 release](https://github.com/mihomet/mihomet/releases/tag/v1.3.10) is retained only for reproducing this dated guide.
2. Choose an APK for your device architecture:
    - **ARM64 / `arm64-v8a`** — most modern phones;
    - **ARMv7 / `armeabi-v7a`** — older 32-bit devices;
    - **`x86_64`** — emulators and Intel devices. No 32-bit x86 APK is published.
3. Open the downloaded file. If Android asks, allow installation for the browser or file manager opening the APK. You can revoke that permission after installation.

Install updates over your existing app. **Do not uninstall the app or delete its data to work around a signature error.** Check the APK source and installed build type first: debug builds and official releases may use different certificates.

Each APK’s SHA-256 is available from the [latest stable release API](https://api.github.com/repos/mihomet/mihomet/releases/latest) (for other versions, use the matching GitHub release) in the file’s `digest` field under `assets`. A checksum confirms file equality, not the absence of vulnerabilities. The project is experimental and AI-generated, without an independent security audit. Read the [threat model](../README.md#-trust--threat-model-read-before-installing); use a separate device/profile and a test subscription to try it.

## 2. Import your subscription

1. Copy the **subscription URL** supplied by your service. It is not the address of your account webpage. It may grant access to your subscription, so do not share it publicly.
2. Open **Profiles → Import from clipboard**. If profiles already exist, use the clipboard icon beside the heading.
3. Confirm the import. Only change headers and HWID according to your service’s instructions; another person’s tokens will not work.
4. Read the **Conversion report**: imported nodes, rules preserved from the selected configuration, and settings that did not transfer. If a report is unavailable, lossless conversion has not been verified.
5. Select the imported profile. Importing does not turn on the VPN.

Inputs include subscription URLs, URI/Base64 lists, Clash/Mihomo YAML, Xray JSON/JSONC and Happ arrays, sing-box JSON, and WireGuard/AmneziaWG files. For a file, open Add profile and choose the local import option. If your service offers native **Clash/Mihomo**, try it first: no conversion between different cores is needed.

**Format support is not full compatibility.** Advanced balancing strategies, some transports and TLS requirements may not transfer. In 1.3.10, Xray/Happ group membership follows the source `selector`; this does not promise exact reproduction of every Xray strategy. Review the report and the [limitations in the release source](https://github.com/mihomet/mihomet/blob/v1.3.10/docs/compatibility-research.md). The research document has dated sections; keep their stated versions and conditions in mind.

[Watch a 24-second clipboard import](https://mihomet.github.io/mihomet/en/#import-demo): an actual 1.3.9 recording, two fictitious nodes and a 2/2 report, with no source rules — 0/0. This shows text import, not a provider subscription download or VPN connectivity. English captions are available. Your configuration may produce a different result.

## 3. Connect and check the result

1. In settings, choose **No Root (VPN)**. **Root (TProxy)** is a separate mode for rooted devices with compatible firmware. Normal VPN mode does not need root access.
2. In **Servers**, choose a node or an automatic group from your subscription.
3. On the **dashboard**, tap connect and accept Android’s system VPN prompt. If another VPN is active, first choose which client should use Android’s VPN connection.
4. Open the website and app you need. Separately check any app exclusions you configured.

Keep three results separate: **profile imported → VPN started → intended connection works**. A VPN icon or a successful ping does not prove that all intended traffic works. This guide does not guarantee speed, privacy or access to a particular service.

## Troubleshooting

### The APK will not install

Check Android 8+, APK architecture, free space and signing-certificate compatibility for updates. If the ABI is unknown, check your manufacturer’s device information; deleting data is not a way to fix a signature mismatch.

### The subscription returns a webpage or an authorization error

Use the subscription endpoint, not the account page. Check expiry, access and documented headers with your service. An error code and version are enough to start troubleshooting; the full URL does not belong in a public issue.

### Fewer nodes or a missing automatic group

Review the report, duplicate counts and alternative configurations. Compare the format your service supplies. Built-in AUTO does not restore every original Xray strategy. Report expected and actual node/group counts and notes without credentials.

### The VPN will not start or traffic does not work

Check the selected profile, Android’s permission and another active VPN. Then try another node and compare conversion notes, DNS and routing with your service’s requirements. Do not disable TLS verification as a general workaround.

### Connections keep reconnecting

Record the Mihomet and Android versions, mode, Wi-Fi/mobile network and failure time. The 1.3.10 notes do not claim to fix every Telegram/TUN reconnection. A later source commit does not prove that the installed APK is fixed.

## Send useful feedback

[Leave a short first-use result](https://github.com/mihomet/mihomet/issues/new?template=first_use.yml): **Mihomet version, Android version and what happened**. Successes, stopping at a step and deciding to stop using the app are all useful. Mode and format are optional. A GitHub account is required and the issue is public. Logs and source configurations are not needed for a first-use report.

For a detailed failure, use the [subscription/converter issue form](https://github.com/mihomet/mihomet/issues/new?template=subscription_conversion.yml). Include steps, expected/actual results and node/rule counts. Ordinary saved/shared reports omit the source configuration. The separate **Export anonymized source** action in 1.3.10 creates a structural diagnostic copy; review that file before sharing it too.

**Do not publish subscription URLs, UUIDs, passwords, private keys, HWIDs or source configurations.** Prefer a synthetic example using `example.com`, fictitious credentials and the same structure. Report vulnerabilities privately according to [SECURITY.md](../SECURITY.md).
