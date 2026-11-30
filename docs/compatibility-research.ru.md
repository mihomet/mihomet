# Совместимость с экосистемой Happ / Incy / CMFA / FlClash

> Результат research (источники: FlClash `chen08209/FlClash`, CMFA `MetaCubeX/ClashMetaForAndroid`,
> Happ dev-docs `HappDev/happ_su`, Incy docs `INCY-DEV/incy-docs`, панельные реализации
> `MHSanaei/3x-ui internal/sub/happ.go|incy.go`, SRR-пресеты Remnawave).


## Дополнительный отчёт без исходника (2026-11-30)

В отчёте 1.3.8: 96 исходных узлов, 49 импортированных, 46 дублей и один
отклонённый. Исходной конфигурации в файле нет, поэтому проверить каждое
объединение и причину отклонения по нему невозможно. Старый счётчик 509 правил
включал альтернативные политики и не доказывает потерю 499 правил выбранной.

- `sockopt.tcpFastOpen` переносится в `tfo` закреплённого Mihomo. Логические
  значения и знак размера очереди сохраняют включение/отключение; ноль
  оставляет настройку сокета по умолчанию. Добавлены синтетические тесты,
  включая различение соединений и проверку встроенным ядром.
- `tcpKeepAliveIdle`/`tcpKeepAliveInterval` задаются отдельно каждому outbound
  Xray, а в закреплённом Mihomo — глобально. Применять значение одного узла
  ко всем соединениям нельзя; предупреждения сохранены.
- У TLS VLESS/VMess/Trojan закреплённого ядра нет настройки Xray
  `enableSessionResumption`; у его Reality-клиента нет краулера `spiderX`.
  Потери отражаются в отчёте и сами по себе не скрывают узел.
- `unmapped` скрывает имена неизвестных полей, которые могут содержать секреты.
  Для дальнейшей диагностики нужен отдельно подтверждаемый экспорт исходника.

Проверены `adapter/outbound/base.go`, `config/config.go`,
`component/tls/reality.go` Mihomo 1.19.33 и соответствующие исходники
`transport_sockopt.go`, TLS и Reality Xray 26.10.31.

## Исправления конвертера (30.11.2026)

Целевое ядро — закреплённый Mihomo v1.19.33. Сверка выполнена с документацией
Xray/Mihomo, парсером Xray v26.10.31 и примерами XTLS, Sub-Store, subconverter,
xray2mihomo. Полные ссылки и ограничения перечислены в
[английской версии](compatibility-research.md#converter-corrections-2026-11-30).

- Полные дубли соединений объединяются без групп-алиасов. Разные credentials,
  TLS и транспорты сохраняются; список серверов показывает узлы из всех групп.
- `domains` заменяет `domain`, `sourceIP` заменяет `source`; неразрешимый
  `outboundTag` не подменяется `balancerTag`. `domainMatcher: linear/hybrid`
  не является причиной отбрасывать правило.
- Отрицания custom CIDR и GeoIP собираются раздельно, как в исходниках Xray;
  для custom CIDR сохраняется ограничение семейства адресов.
- WireGuard использует массив `peers` даже с одним peer, сохраняя `allowedIPs`.
  Hex/Base64url-ключи приводятся к Base64; разные keepAlive у peers отражаются
  в предупреждениях, поскольку в Mihomo настройка общая.
- Вложенный fallback сохраняет запасного кандидата, но отличается от Xray
  observatory. Это явно отмечается как приближение, как и random/leastLoad.
- Перебор User-Agent используется только при ошибке загрузки или непригодном
  содержимом. Первый пригодный ответ сохраняется вместе с его метаданными и
  предупреждениями; число правил/групп не определяет предпочтительность формата.
- UA/HWID задаются в заголовках профиля. Прежние общие значения переносятся в
  существующие профили с сохранением индивидуальных значений. После успешной
  транзакции старые параметры очищаются. Пустой `x-hwid:` отключает ID устройства.
- Форма ключей Happ свёрнута в дополнительных настройках; поддержка шифрованного
  тела ответа сохранена и не влияет на выбор формата обычных подписок.

Пользовательская подписка — один регрессионный пример. Успешная проверка `-t`
подтверждает принятие YAML ядром, но сама по себе не доказывает сетевую совместимость.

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
