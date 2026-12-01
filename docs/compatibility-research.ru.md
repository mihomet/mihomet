# Совместимость с экосистемой Happ / Incy / CMFA / FlClash


## Доработка точности конвертера — 2026-12-01 (Unreleased)

Единый отчёт потерь применяется к URI, нативному Mihomo, sing-box, WireGuard/AWG,
Happ и Xray. Старый JSON отчётов и ключи `xray_loss` читаются. В обычные отчёты
попадают generated paths и коды, без реквизитов/произвольных имён полей/текстов
ошибок парсера. Отсутствующий старый отчёт больше не означает «потерь нет».

Для 33 неизменённых синтетических ответов локальных панелей закреплены полные
структуры узлов, групп и правил, их порядок и учёт потерь —
`app/src/test/resources/panels/expectations.json`; объяснения находятся рядом в
README. Корректный нативный YAML сохраняется; структурная проверка ссылок и
providers не заменяет полный валидатор ядра и проверку внешних ресурсов.

URI декодируются один раз с сохранением `+`, IPv6 и разных реквизитов/транспортов.
Одинаковые имена разных узлов получают стабильные суффиксы; точные дубли считаются
отдельно. Проверяются явные порты, Reality и SS2022; вложенные непереносимые TLS
требования VMess JSON больше не исчезают при разборе. TCP HTTP camouflage включает
native HTTP, HTTPUpgrade — WebSocket с опцией upgrade.

sing-box сохраняет совместимые aliases/default/final/detour, убирает циклы и
сломанные зависимости. В маршрутах остаются исходные OR/AND, invert, logical и
совместимые inline sets; неизвестное условие исключает всё правило с отчётом.
WireGuard/AWG сохраняет все представимые peers, AllowedIPs и PSK. Дополнительные
адреса и непереносимые интервалы keepalive отражаются в отчёте.

Ограничения, подтверждённые стендом:

- sing-box HTTP без TLS отличается от native h2. H2 с TLS работает в исходном
  sing-box 1.14.7, но зависает после преобразования на закреплённом Android core
  `.3`; эти транспорты явно отклоняются до исправления ядра и wire regression.
- `tls.certificate` в sing-box — доверенный сертификат, а `certificate` в Mihomo —
  клиентский сертификат. SPKI, ECH и custom CA не подменяются другими проверками
  или отключением TLS. Одиночный Xray DER-certificate pin проверяется отдельно.
- Через оба обычных WireGuard peers с PSK прошли реальные локальные запросы.
  Для AWG проверен native `-t`, но собственного AWG сервера в стенде нет. Полная
  сетевая совместимость всех QUIC-протоколов, панелей и устройств не заявляется.

Подробный порядок работ и критерии приёмки: [план конвертера](converter-plan.md).

## Trojan в Xray/Happ — 01.12.2026

Xray допускает Trojan без TLS, в том числе при отсутствии `streamSettings.security`.
Встроенный Mihomo устанавливает TLS для Trojan всегда. Конвертор больше не
считает такую несовместимую запись рабочим сервером: сохраняет остальные узлы,
показывает `UNSUPPORTED_TRANSPORT` в отчёте и исключает зависимые цепочки.
Если совместимых узлов нет, результат не проходит проверку профиля.

В сохранённом Xray-ответе Remnawave остаются два совместимых VLESS-узла;
Trojan WebSocket с `security: none` получает предупреждение. Отдельная матрица
из 12 хостов сохраняет 11 узлов: её Trojan-хосты используют TLS.
Сетевой стенд проверяет исходные соединения в Xray и совместимые варианты
Trojan TLS TCP/WS/gRPC/HTTPUpgrade после конвертации. Это проверка Xray/Happ JSON;
она не подтверждает эквивалентность URI- и sing-box-конвертации.

Подробности и первичные источники: [английский отчёт](compatibility-research.md#trojan-security-in-xrayhapp--2026-12-01).

## Проверка вендорных оболочек — 01.12.2026

- **[Android Device Streaming](https://developer.android.com/studio/run/android-device-streaming)**:
  реальные Samsung, Xiaomi, OPPO, OnePlus и vivo через Android Studio/ADB.
  Требуются учётная запись, проект и доступная квота; конкретную прошивку выбирают
  из доступного каталога.
- **[Samsung Remote Test Lab](https://developer.samsung.com/remote-test-lab)**:
  отдельный вариант с настоящими Galaxy, установкой APK и удалённым ADB.
- **[HyperOS-AVD](https://github.com/NEORUAA/HyperOS-AVD)** и
  **[ColorOS-AVD](https://github.com/YuKongA/ColorOS-AVD)**: неофициальные ARM64-порты
  для Apple Silicon, заявлен KernelSU. На нашем Linux x86_64 ARM-гость
  [не получает аппаратного ускорения эмулятора](https://developer.android.com/studio/run/emulator-acceleration).
  Образы не скачивались и не запускались.

Скин Samsung не содержит One UI; это [прямо указано Samsung](https://developer.samsung.com/galaxy-emulator-skin/guide.html).
BrowserStack App Live [не подходит для VPN-приложений](https://www.browserstack.com/support/faq/app-live/features-app-live/why-do-vpn-applications-not-work-on-app-live)
из-за обязательного VPN лаборатории.

Практический порядок: сначала удалённый Galaxy, затем Xiaomi/OPPO. Перед полным
прогоном проверить разрешение VPN, реальный трафик, остановку TUN и работу после
блокировки экрана. Для роуминга Wi-Fi/LTE и TProxy нужно отдельное физическое
устройство; для TProxy — с root. Доступ к VPN в названных облаках ещё не проверен.
Локальный Android CLI уже поддерживает `device remote`, но облачные устройства
не резервировались. Подробности: [английский отчёт](compatibility-research.md#oem-firmware-testing-options--checked-2026-12-01).

> Результат research (источники: FlClash `chen08209/FlClash`, CMFA `MetaCubeX/ClashMetaForAndroid`,
> Happ dev-docs `HappDev/happ_su`, Incy docs `INCY-DEV/incy-docs`, панельные реализации
> `MHSanaei/3x-ui internal/sub/happ.go|incy.go`, SRR-пресеты Remnawave).

## Deep-link схемы (поддержка в mihomet: `core/DeepLinkParser.kt`)

| Схема | Формат | Статус |
|---|---|---|
| `clash://install-config?url=&name=&type=url&update-interval=` | CMFA/FlClash, host строго install-config | ✅ |
| `clashmeta://…`, `flclash://…` | аналогично clash | ✅ |
| `v2rayng://install-sub?url=` | v2rayNG | ✅ |
| `sing-box://import-remote?url=` | SFA | ✅ |
| `happ://add/<base64-payload>` | однотап добавление узла | ✅ |
| `happ://routing/add|onadd/{base64-JSON}` | роутинг-профиль (GlobalProxy, DirectSites…) | ✅ (onadd = импорт + активировать) |
| `happ://crypt4/`, `crypt5/` | зашифрованная ссылка, скрывающая URL подписки | передаётся как есть; ссылка не расшифровывается, а ключница ответов к ней не относится |
| `incy://add/<url>`, `incy://import/{data}` | Incy | ✅ |
| `incy://crypt1/<payload>` | base64url(iv‖ct‖tag) | passthrough (warning) |
| `incy://connect|disconnect|toggle`, `mihomet://start|stop` | управление VPN по ссылке | ✅ (MainActivity.handleControlLink) |

## Cats VPN (<redacted-remnawave-host> — Remnawave + Happ HWID gating), 01.11.2026

Панель маршрутизирует содержимое по **двум заголовкам сразу** — воспроизведено curl'ом:

| Условие запроса | Что отдаёт панель |
|---|---|
| `User-Agent: Mihomet/*` **без** `x-hwid` | 732 B — подставные узлы-заглушки: `vless://…@0.0.0.0:1#❌ Данное приложение не поддерживается` / `#✅ Включите HWID в настройках Happ` |
| `Mihomet/*` + валидный `x-hwid` | ~11 KB — **base64 URI-список** (реальные vless-узлы). Групп не бывает по формату → приложение строит запасную группу PROXY |
| `ClashMetaForAndroid/*` / `clash-verge/*` + `x-hwid` | ~11 KB — **Clash YAML** с единственной группой `→ Remnawave` (select, все узлы) |
| `Happ/*` + `x-hwid` | ~180 KB — Happ-формат |

Выводы: (1) hwid обязателен — без него любой UA получает заглушки; (2) UA определяет
**формат** отдачи: неизвестным клиентам — URI-список, Clash-клиентам — YAML;
(3) url-test/load-balance групп в шаблонах панели сейчас нет вообще («автобалансер»
исчез на стороне панели, не в клиенте). Рекомендация пользователям таких панелей:
Настройки → Подписки → User-Agent = `ClashMetaForAndroid/2.11.5.Meta` (или
пер-подписочный заголовок `User-Agent`), чтобы получать YAML с группой.

## Заголовки, которые шлют/читают Happ и Incy

- **UA**: Happ шлёт `Happ/<ver>`, Incy — `INCY/<ver>/<platform>`. SRR-панели (Remnawave
  Subscription Response Rules) матчат UA и отдают `XRAY_JSON` / `MIHOMO` / `SINGBOX` /
  `XRAY_BASE64` / HTML. mihomet шлёт честный `Mihomet/<ver>` первым (попадает в MIHOMO-тир),
  далее UA-фолбэки Happ/sing-box/ClashMeta/v2rayNG.
- **`x-hwid`** (alnum 10–64) — device-binding при лимитах подключений (SHA-256 от ANDROID_ID).
- Happ-заголовки: `profile-title`, `profile-update-interval`, `subscription-userinfo`,
  `New-Url` / `Fallback-Url` (авто-переезд подписки), `ProviderID`, `Sub-Info-Color`,
  `Subscription-Always-Hwid-Enable`, `Tun-Mode`, `Per-App-Proxy-Mode/List`, `encrypt-tag`.
- Incy добавляет: `support-url`, `announce-url`, `banner-*`, `sort-order` (`base64:<…>`),
  `fragmentation-*`, `noises-*`.
- Отдельное шифрование тела HTTP-ответа: обрабатывается, только если ответ содержит `encrypt-tag`, URL — ID ключа, а провайдер отдельно выдал соответствующий ключ. Это редкая настройка для конкретного провайдера, не связанная с `happ://crypt4/` / `crypt5/`; обычным подпискам она не нужна.

## Borrowed patterns (FlClash / CMFA) — что уже в mihomet

- own-uid exclusion в VPN builder (`addDisallowedApplication(packageName)`) ✅
- Кнопка Stop в уведомлении ✅
- `setUnderlyingNetworks` + NetworkCallback при смене сети ✅

## Дорожная карта (из TOP-8 research)

1. ✅ Deep-link импорт (см. таблицу)
2. ✅ Watchdog ядра (авторестарт с backoff, 3 попытки)
   Attribution: non-root TUN core patch taken from Tropa (nvsbunny/tropa,
   tools/mihomo-android-nonroot.patch @ v0.2.5) — репозиторий mihomet/core,
   GPL-3.0 совместим. VERIFIED on API 35 emulator (non-root): TUN adapter up
   (no packages.xml error), real app traffic routed via the selected proxy node
   (mihomo.log: [TCP] … match Match using → Remnawave[🇫🇷]).
   API-LEVEL MATRIX (emulator): API 26 minSdk ✅ (TUN up + routed traffic + deep-link
   import), API 29 ✅ (TUN up), API 35 ✅. Found+fixed by the matrix: the first patched
   build targeted NDK API 34 and silently exited on Android 8-13 — rebuilt targeting
   android-26 (core-v1.19.33-mihomet.2). Audit tails closed:
   readiness-gate before 'connected', watchdog stability reset, mode-switch
   serialization + root-firewall cleanup on VPN start, updater rollback guard,
   empty-whitelist semantics + own-package loop guard, YAML highlighting.
3. ✅ Honest UA `Mihomet/<ver>` + `x-hwid` + profile-title / New-Url
4. ✅ Builder: `setBlocking(false)`, `setMetered(false)`, `setConfigureIntent`
5. ✅ `FOREGROUND_SERVICE_IMMEDIATE` + core watchdog (auto-restart ×3) + Always-on (null-intent restart, onRevoke) + root-daemon watchdog (10s monitor, backoff ×3) + автообновление подписок по update-interval (WorkManager)
6. ✅ Смена сети → реконнект core-соединений (UnderlyingNetworkTracker: setUnderlyingNetworks + closeAllConnections), screen-on обновление скорости (VpnNotificationController screenStateReceiver)
7. ✅ Always-on VPN + `onRevoke` graceful (MihometVpnService: onStartCommand null-intent restart + onRevoke cleanup)
7.5 ✅ Реализовано дополнительно (утренняя сессия + волны по повторному аудиту):
   - Исправлено: whitelist-инверсия iptables, IPv6 mark 20/25 по family, fail-closed
     на невалидном профиле + last-known-good, mixed-port убран, Keystore lifecycle,
     readiness-гейт (/configs tun.enable), OEM chain save/restore, updater rollback.
   - В работе (волна A): firewall DNS-hijack для TCP:53 + unified empty-whitelist,
     VPN exit-ownership/cleanup, root readiness + rollback, watchdog stability window.
   - Волна A (сделано): firewall DNS-hijack для TCP:53 + unified empty-whitelist,
     VPN exit-ownership/cleanup, root readiness + rollback, watchdog stability window.
   - Волна H (в работе): сервисы (отсутствующий файл выбранного профиля = fail-closed,
     семантическая валидация до запуска, per-app фактически добавленные пакеты,
     сериализация root start/stop, VPN last-good регенерация), OEM-снапшот атомарный
     (tmp+mv, flush гейтом), Keystore gate консервативный (enc1: в DataStore/Room/keyring),
     encrypt бросает вместо тихого plaintext.
   - Остаток (P2): DoH UI-дисклеймер, updater scope disclosure готов (частично),
     subconverter, JS-override — в TODO.
 виджет рабочего стола (status+toggle),
    автостарт на загрузке (последний успешный режим), TUN stack/MTU/bypass-LAN (CMFA
    additive-паттерн), QR-код подписки, стриминг-лимит тела 20 МБ, экспорт/шеринг логов,
    memory/connections на дашборде. N3 в работе: battery-промпты, allowBypass, HTTP-proxy
    через VPN.
8. ◐ Override-слой поверх профиля: базовая typed-версия готова (unified-delay / tcp-concurrent / log-level / sniffer в Настройки→Продвинутые, приоритет над профилем); per-profile override-патч готов (Room v4 `overridePatch`, YAML-фрагмент в меню профиля, глубокий merge в runtime-конфиг ДО обязательных настроек — allow-lan/порты/DNS приложения всегда приоритетны). Остаток (L): полный блок dns (nameserver-policy, fake-ip-filter-mode), sniffer per-protocol, JS-скрипты как в FlClash.

## Ночная синхронизация бенча (02.11.2026) — покрытие форматов и починенные пробелы

Пересняты фикстуры со всех 7 панелей (свежие контейнеры), добавлен
`PanelConversionCoverageTest`: 32 фикстуры × (узлы/группы/warnings) — таблица в тесте.

Починено в `XrayJsonConverter`:
1. **Плоская форма vless/vmess от 3x-ui** (`settings = {address, port, id, flow}` без
   `vnext[]`) — раньше терялась молча (4 outbound'а → 2 узла, 0 warnings). Теперь
   разбираются обе формы; узел `id` берётся из `vnext[i].users[0]` (двухуровневая
   структура — не схлопывать!).
2. **Hysteria v1 больше не маскируется под hysteria2** — отдельная ветка с
   `up`/`down`/`password`/alpn h3 (mihomo поддерживает v1 нативно).
3. **Тихие потери запрещены**: неразобранный outbound → `ProxyParseError` warning;
   служебные протоколы (freedom/blackhole/dns/dokodemo-door/api) скипаются без шума.

Проверено и оставлено как есть:
- sing-box: ssh/naive/mieru outbounds не маппятся в mihomo (типов нет) — уходят в
  warnings (Hiddify sing-box: 42/50 узлов + 8 warnings — корректно).
- URI-схемы Hiddify: snell/ssh/wg/hysteria/hy2/tuic — парсер поддерживает snell и wg;
  mierus/snell-дубли и ssh уходят в warnings.
- Sub-Store отдаёт `raw-uris` без групп для всех targets — ожидаемо (пул без групп).

Контентно-осознанный UA-фолбэк (`SubscriptionContentChoice` + цепочка
`[Mihomet, mihomo/v1.19.33, Happ, sing-box, ClashMeta, v2rayNG]`): первый ответ
с узлами+группами останавливает цепочку; group-less ответ хранится как fallback,
пока идут попытки. Решение вынесено в чистый объект (`SubscriptionContentChoiceTest`,
7 тестов) — репозиторий нельзя конструировать на JVM.
