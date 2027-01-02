# Data handling and privacy — Mihomet v1.4.0

[Русский](data-handling.ru.md) · [Security policy](../SECURITY.md) · [Analytics details](analytics.md)

This technical notice describes the tagged Android client v1.4.0. It is not a statement that all possible configurations are safe, that no data is ever transmitted, or that a third-party provider satisfies any particular law. Mihomet is an experimental, open-source client, not a provider of VPN accounts, subscriptions or remote proxy servers. Use it only with configurations and networks you are entitled to use and in accordance with applicable law.

## Data stored on the device

- Profiles, converted configurations, settings, and saved conversion reports are stored locally. Subscription URLs and custom headers are encrypted using AndroidKeyStore; existing legacy values may be readable for migration. New secret writes fail rather than storing plaintext when encryption is unavailable. The converted YAML profile is a normal file in app-private storage and can contain connection credentials. App-private storage is not protection from a compromised or rooted device.
- The application disables normal Android cloud backup (`allowBackup=false`). Do not assume reinstalling or replacing a device will restore profiles. Use trusted recovery methods and never post credentials publicly.
- Normal conversion reports omit raw source data. The separate anonymized source export replaces private values while preserving structure as far as supported. Inspect exports and screenshots before sharing; no arbitrary anonymizer can be treated as a security guarantee.

## Connections to other services

| Purpose | Recipient and data |
| --- | --- |
| Subscription import/refresh | The URL chosen by the user; the configured server receives requests, IP/network metadata and user-agent, plus configured headers and credentials. By default v1.4.0 sends `x-hwid`, a stable derived identifier (hash of Android ID, manufacturer and model, truncated to 32 hex characters). It is not a raw hardware ID but is linkable. Turn off device ID sending in Settings → Subscriptions and remove any explicit profile `x-hwid` header if it is not required; a profile override takes priority. Some providers require device binding. |
| Tunneling / DNS | The proxy nodes, DNS services and destinations selected by the configuration; these services may see network metadata and, depending on protocols and configuration, traffic. Mihomet does not operate them. |
| Latency and health checks | Configured probe destinations (the default HTTP test URL is Google's `www.gstatic.com/generate_204`; Cloudflare is another option) and selected nodes may receive probe traffic. A low latency is not proof of speed, anonymity, connection safety or availability. |
| App/core updates | GitHub release endpoints; update operations request release metadata and binaries from the project repositories. GitHub and related hosts can observe normal network metadata. APK and root-core update checks are described in the security policy. |
| Optional analytics | Only in configured builds after explicit opt-in. The official v1.4.0 ABI APKs contain an EU-region Aptabase app identifier. This establishes build configuration, not that any particular user opted in or that a request reached the service. See below. |
| Voluntary feedback | GitHub issues/security advisories or another recipient chosen by the user; content is shared only when the user submits it. Public issues are public, so use synthetic/redacted examples. |

## Optional analytics in v1.4.0

Analytics is off by default. In a configured build the setting and consent disclosure are available; only opt-in activates events. App events concern launch and aggregate conversion format/result/warning counts. App custom analytics properties exclude subscription URLs, source payloads, configurations, passwords and other credentials. The Aptabase SDK adds OS/language/app/SDK versions, model, event time and session identifier; its service processes IP and user agent transiently to derive country/region and a rotating pseudonymous identifier. The [analytics documentation](analytics.md) describes the vendor retention policy and revocation boundary. Turning off the setting stops new SDK handoffs, not an already handed-off request. Do not equate pseudonymity with anonymity.

## Security and user controls

Use a separate test profile/device, and avoid root mode for ordinary testing. Do not implicitly trust a subscription provider or use banking/work data with experimental software that has no independent audit. Delete individual local profiles in the app when no longer needed; uninstalling removes ordinary local app data but cannot revoke provider accounts or delete information already sent to external services. For security defects use [private GitHub vulnerability reporting](https://github.com/mihomet/mihomet/security/advisories/new), not a public issue with secrets. Public GitHub feedback is subject to GitHub's own policies. External providers have their own data-processing practices; contact them directly about their records.

The full legal privacy policy, where legally required, must accurately reflect the actual operator, recipients, purposes, legal bases, retention and available rights contacts. This technical notice does not substitute for that assessment.
