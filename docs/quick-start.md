# Mihomet: your first connection

[Русский](quick-start.ru.md) · [Download APK](https://github.com/mihomet/mihomet/releases/latest) · [Project updates](https://t.me/Mihomet_VPN)

Mihomet is an Android client for Mihomo. **Bring your own subscription or configuration**: no servers are included. Normal VPN mode does not require root. Android 8.0 or newer is required.

## 1. Install the APK

1. Open the official [latest stable release](https://github.com/mihomet/mihomet/releases/latest).
2. Under **Assets**, choose your APK:
   - `arm64-v8a` — most modern phones;
   - `armeabi-v7a` — older 32-bit devices;
   - `x86_64` — emulators and Intel devices.
3. Open the APK. If Android prompts you, allow installation for the browser or file manager opening the file. You can revoke that permission after installation.

Install updates over your existing installation. **Do not delete your data to work around a signature error**: first check that the APK comes from the official release. Debug builds may use a different signing certificate.

Release notes include checksums and the signing-certificate fingerprint. This is an experimental, AI-generated project without an independent security audit. Read the [threat model](../README.md#-trust--threat-model-read-before-installing); do not use the test client for banking or work data on your primary phone.

## 2. Import your subscription

1. Copy your subscription URL from your provider's account page. Do not share it publicly: it may grant access to your subscription.
2. In Mihomet, open **Profiles → Import from clipboard**. With existing profiles, use the clipboard icon beside the heading.
3. Confirm the import. If your service requires HTTP headers, use its documented values; do not copy someone else's token or HWID.
4. Review the **conversion report**: imported nodes, rules and warnings. Format support does not mean every setting can transfer unchanged.
5. Select the imported profile.

Supported formats include Clash/Mihomo YAML, Xray JSON, sing-box JSON and URI/Base64 lists. Compatibility depends on the configuration. For a local file, use **Add profile** and the local import option. If your service offers native Clash/Mihomo format, try it first: conversion between different cores is unnecessary.

[Watch a 24-second clipboard import](https://mihomet.github.io/mihomet/en/#import-demo): actual stable 1.3.9, two fictitious nodes and the report. Russian UI with English captions; this is a demonstration without a VPN connection.

## 3. Connect

1. For your first connection, select **Non-Root (VPN)** in settings. Root/TProxy is a separate advanced mode; ordinary VPN mode does not need root access.
2. Open **Servers** and choose a node or an automatic group supplied by your subscription.
3. On the **dashboard**, tap connect and accept Android's VPN prompt.
4. Open a normal webpage and check the app you need. A successful latency test or VPN icon alone does not prove that all intended traffic is working.

## Troubleshooting

| Problem | What to check |
|---|---|
| APK will not install | Android version, APK architecture, free space and signing-certificate compatibility. Preserve your existing data before considering removal. |
| Subscription returns a webpage or an authorization error | Use the subscription endpoint, not the account webpage. Check expiry and provider-specific headers. |
| Fewer nodes than in another client | Review duplicate counts, unsupported nodes and alternative configurations. If expected nodes are missing, report the counts and a sanitized example. |
| Missing automatic server/group | Check whether the provider includes a balancer in that format. Built-in AUTO is not equivalent to restoring an original Xray balancing strategy. |
| VPN will not start | Another active VPN may conflict. Check the selected profile, VPN permission and startup logs. |
| VPN is on but connections fail | Try another node; check subscription access, conversion notes and your provider's DNS/routing requirements. Do not disable TLS verification as a general workaround. |
| Telegram reconnects in TUN mode | This has been reported for stable 1.3.9 and remains under investigation. Record the app version, device, network and reconnect time. A later source commit does not prove your APK is fixed. |

**As checked on December 5, 2026, stable is 1.3.9.** Changes in `main` or Actions test builds are not automatically part of that APK. Check versions and limitations on [Releases](https://github.com/mihomet/mihomet/releases).

## Send useful feedback

Connected successfully, still using Mihomet, or decided to stop?
[Leave a short first-use result](https://github.com/mihomet/mihomet/issues/new?template=first_use.yml):
app version, Android version and a few words about your result. Mode and format
are optional. This is a public GitHub form and requires an account; no logs or
source configuration are needed.

For a detailed bug report, use the [subscription/converter issue form](https://github.com/mihomet/mihomet/issues/new?template=subscription_conversion.yml) or [general bug report](https://github.com/mihomet/mihomet/issues/new/choose). Include:

- Mihomet version, Android version and device model;
- VPN/root mode and source format, if known;
- expected and actual results, including the step that failed;
- node/group counts before and after import, and sanitized conversion notes.

Review reports and screenshots before posting. **Do not publish subscription URLs, UUIDs, passwords, private keys, HWIDs or source configurations.** An export that includes the original source can contain credentials. Prefer a synthetic reproduction using `example.com`, dummy credentials and the same structure. Report security issues privately according to [SECURITY.md](../SECURITY.md).
