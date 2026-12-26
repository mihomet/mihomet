# Совместимость с экосистемой Happ / Incy / CMFA / FlClash

## Импорт Xray с отдельным DNS в 1.4.1 (в разработке)

Служебный `dns` становится целью переводимого правила, но не сервером,
участником группы или адресатом проб. Если селектор, резервный маршрут
балансировщика или цепочка подключения требуют DNS как узел, импорт
отклоняется: исключить такой узел незаметно означало бы изменить маршрут.

При стандартных настройках или `nonIPQuery: skip` сохраняется **маршрут**.
Приложение предупреждает, что запросы обрабатывает его DNS-резолвер, поэтому
ответы для отдельных типов записей могут отличаться.

В текущей интеграции явные `nonIPQuery: reject` и `drop` сохраняются через
контракты DNS ядра-кандидата. Явное пустое значение или явно пустой список
`blockTypes` выбирают `reject`. Перехват DNS в Android разрешён только для
первого исходного правила, которое без дополнительных условий направляет
порт назначения 53 на этот DNS. Условные, перекрытые и повторные правила
с политикой отклоняются. Непустые правила DNS, непустой `blockTypes` и
подмена DNS-сервера пока не поддерживаются. Для перехвата выбранное ядро
должно объявить оба DNS-контракта ревизии 1. Ядро-кандидат ещё не включено
в релиз приложения.

Проверка массива из 18 конфигураций использует только синтетические данные.

## Предрелизная проверка парсера — 2026-12-06 (Unreleased)

Четыре точечных регрессионных теста падали до исправлений и теперь проходят:

- В отчёте Xray-балансировщика сохраняются известные имена полей схемы
  (`costs`, `baselines`, `expected`, `maxRTT`, `tolerance`), а произвольные имена
  заменяются на `unmapped`. Неизвестные ключи и значения cost-match в сохранённый
  отчёт не попадают.
- Флаги TLS, Reality и uTLS sing-box должны быть JSON boolean. Строка `"true"`
  больше не проходит проверку с последующим игнорированием при генерации TLS.
- Неизвестные активные параметры uTLS отклоняются для этого outbound с безопасным
  замечанием `tls.utls`, а не исчезают без отчёта.
- Явные размеры пакетов Gecko должны быть JSON integer и задавать полный
  корректный диапазон. Null, строки, массивы и объекты не подменяются значениями
  ядра по умолчанию.

В каждом случае совместимый соседний узел сохраняется. Полный локальный набор
JVM прошёл: **884 теста, без ошибок, падений и пропусков**. Эти проверки не меняют
ядро, не сертифицируют соединение с Gecko-серверами и не исправляют отдельно
заявленные реконнекты Telegram/TUN. Приведённые ниже native/loopback результаты
относятся только к указанным там конфигурациям и ревизиям.

Проверка доставки: подписанная тестовая **1.3.10-beta2 / versionCode 22**
собрана из `bca9f60ef08b736888b424b32fca816a080b1ce7`.
[CI 47559019498](https://github.com/mihomet/mihomet/actions/runs/47559019498)
прошёл JVM/статику/debug и по 58 инструментальных тестов на API 26/35.
Для [подписанной сборки 47559019490](https://github.com/mihomet/mihomet/actions/runs/47559019490)
проверены подпись APK, версия, minSdk, SHA-256/размер закреплённого ядра
и совпадение сертификата с прежним проверенным APK. SHA-256 arm64 APK:
`0a8effb1a209584fb4be1cea1431c192b8132da8d0e13ebf01ab08e3f3c54506`.
Это тестовый Actions-артефакт, публичного релиза нет; стабильная загрузка 1.3.9
на сайте не заменена. Установка на телефон и физическая проверка VPN/TProxy
при этой доставке не выполнялись.

## Краевые случаи sing-box — 2026-12-05 (Unreleased)

Добавлена обработка повреждённых блоков и порт-хоппинга с явным учётом потерь:

- В Hysteria2 `server_ports` принимаются только строка или список строк с корректными портами и упорядоченными диапазонами `1..65535`. Если `server_port` отсутствует, но диапазон корректен, первый порт диапазона становится обязательным базовым `port`, а весь диапазон остаётся в `ports`. Неверный тип, границы и обратный диапазон отклоняют только этот outbound с путём ошибки `server_ports`.
- Заголовки WebSocket и HTTPUpgrade с единственным строковым значением переводятся в Mihomo. Массивы с несколькими значениями отклоняются: целевой формат не может сохранить их без выбора или склейки.
- Повреждённые типы объектов TLS, Reality, uTLS и transport отклоняются для отдельного outbound. Повреждённый блок безопасности больше не превращается молча в узел без запрошенного TLS.
- Для Hysteria v1 из Xray `auth` и `auth_str` сохраняются в разные поля Mihomo; старый алиас `password` используется как `auth-str`, только если явных полей нет.

Диапазоны Hysteria2 проверяются на корректных и повреждённых входах, включая числовые и смешанные массивы. Эти проверки парсера не подтверждают соединение с реальным сервером Hysteria2. Первоисточники: [документация sing-box Hysteria2](https://sing-box.sagernet.org/configuration/outbound/hysteria2/), [адаптер Mihomo v1.19.34](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/hysteria2.go) и [outbound options sing-box v1.14.7](https://github.com/SagerNet/sing-box/blob/v1.14.7/option/hysteria2.go).

## Балансировщики Xray, tier и cost — 05.12.2026 (Unreleased)

В схеме балансировщика Xray нет полей `tier` или `fake-node`. `selector`
сопоставляет outbound-теги по префиксу, поэтому имена вроде `TIER1-11`,
`TIER1-12` и `TIER1-13` становятся обычными outbound-кандидатами, если совпали
с селектором и прошли фильтры observatory. По имени Xray не понимает, что это
заглушки; конвертер не должен удалять их только из-за названия. В переданном
отчёте `TIER1-11` попадает под селектор и представлен как outbound типа VLESS.

`costs` относится к `leastLoad`: упорядоченные правила сопоставляются с
outbound-тегами (по подстроке либо регулярным выражением при `regexp: true`),
работает только первое совпавшее правило. Положительный `value` задаёт вес;
иначе Xray извлекает число из совпавшего текста или использует 1. Если есть
статистика health ping, квадратный корень веса умножает отклонение RTT; без неё
вес применяется к измеренной задержке. Чем больше вес, тем ниже кандидат в
ранжировании. Xray исключает мёртвые узлы, узлы выше `maxRTT` и, если настроено,
узлы с долей ошибок выше `tolerance`. Затем он сортирует кандидатов, применяет
`baselines` и `expected` для определения верхней группы и случайно выбирает узел
из неё. Поэтому `costs` — это вес выбора, а не объявление тега маркером и не
строгое правило «tier 1 всегда побеждает» или измерение CPU/трафика.

В Mihomo нет эквивалента таблице `leastLoad.costs`, базовым значениям, выбору
заданного числа кандидатов и таким же фильтрам `maxRTT`/доли ошибок. Конвертер
сохраняет выбранные по префиксу узлы, представляет `leastLoad` через `url-test`
и показывает каждое неперенесённое поле `strategy.settings` отдельно, включая
`costs`. Значения весов для фиктивных/служебных outbound в Mihomo не
воспроизводятся; пригодность выбранной заглушки зависит от её параметров и
проверок доступности целевым ядром. `settings.tolerance` в Xray —
порог доли ошибок observatory; `url-test.tolerance` в Mihomo — разница задержек
в миллисекундах, поэтому переносить значение напрямую нельзя. Для `leastPing`
используется нулевой Mihomo tolerance, чтобы не добавлять прежний фиксированный
гистерезис 50 мс. Xray `roundRobin` теперь переводится в Mihomo
`load-balance` / `round-robin`; `random` остаётся явно отмеченным приближением,
поскольку целевой формат не предлагает стратегию Xray random.

Регрессионные тесты проверяют выбранные по префиксу tier-подобные теги, отчёт
потерь для `costs` и других настроек `leastLoad`, преобразование `roundRobin`
и tolerance для `leastPing`.
Это проверки конвертации, а не живой балансировки или failover. Источники:
[документация маршрутизации Xray](https://xtls.github.io/en/config/routing.html),
[схема балансировщика Xray](https://github.com/XTLS/Xray-core/blob/main/infra/conf/router.go),
[стратегия leastLoad Xray](https://github.com/XTLS/Xray-core/blob/main/app/router/strategy_leastload.go),
[взвешивание cost в Xray](https://github.com/XTLS/Xray-core/blob/main/app/router/weight.go),
[документация групп Mihomo](https://wiki.metacubex.one/en/config/proxies/groups/) и
[выбор url-test в закреплённом Mihomo](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outboundgroup/urltest.go).


## Проверка публичных экспортёров — 2026-12-02 (Unreleased)

Сопоставлены официальная документация Xray, реализация **закреплённого Mihomo
v1.19.34** и публичные экспортёры Remnawave, 3x-ui и Hiddify. Новые примеры в
`app/src/test/resources/exporters/` получены из шаблонов и обезличены; это не
пользовательские подписки. README корпуса фиксирует версии источников и ссылки
на протокольные реализации. Исходные 33 ответа локальных панелей не менялись.

- URI Remnawave теперь сохраняет VLESS `encryption`, как уже делают путь Xray
  JSON и конвертер ядра. Шифрование, отличное от `none`, участвует в сравнении
  соединений. Полную грамматику криптографических параметров проверяет native
  validator; замена несовместимого шифрования обычным VLESS недопустима.
  Общая структурная проверка отсекает неверные algorithm/mode/RTT, кодировку/размер
  ключей и padding в URI, JSON и нативном YAML, сохраняя совместимых соседей.
  Перед сохранением проверяется структура; native `-t` выполняется отдельно
  при проверке совместимости, а не автоматически при каждом импорте профиля.
- Для REALITY параметр `pqv` в ссылке VLESS и `mldsa65Verify` в JSON Xray
  задают одну и ту же проверку. Конвертер сохраняет корректный ключ. Для запуска
  выбранное ядро должно подтвердить поддержку `mihomet.reality.mldsa65-verify`.
  Закреплённое ядро `core-v1.19.34-mihomet.1` эту проверку не поддерживает, а
  его встроенный провайдер теряет `pqv`. Для обеих версий ядра есть отдельные
  [режимы локальной проверки](../CONTRIBUTING.md).
- Если у узла неверно задан ключ проверки REALITY, приложение сообщает
  `INVALID_NODE` и указывает путь к полю, например `lines[1].pqv`. В обычных
  списках URI, списках в base64 и JSON Xray остальные исправные узлы сохраняют
  свои параметры проверки. Конвертер не пытается подключить отклонённый узел
  без ключа. Если правило Xray явно указывает на этот узел, конвертер сохраняет
  условие и место правила, меняет цель на `REJECT` и сообщает `BLOCKED_RULE`.
  Если условие сохранить нельзя, приложение отклоняет импорт.
- Параметры Gecko от 3x-ui `minPacketSize` / `maxPacketSize` переносятся в
  `obfs-min-packet-size` / `obfs-max-packet-size`. Неполный, испорченный или
  выходящий за пределы явный диапазон отклоняется, а не заменяется значениями
  по умолчанию. Предел экспортёра: `1 <= min <= max <= 2048`. Явный отказ от TLS
  для Hysteria2 отклоняется; обычный salamander не меняется.
- Для Snell 6 без идентификатора пользователя снят устаревший запрет версии;
  сохраняются режимы `default` / `unshaped` / `unsafe-raw`. Проверяются пределы
  PSK в байтах UTF-8 (12–255), ограничения simple-obfs v6 и связь режима с
  версией. Отсутствующая версия Snell означает в ядре v1, поэтому для неё URI
  больше не включает неподдерживаемый UDP.
- Hiddify Snell 6 передаёт отдельный ClientID пользователя в userinfo. В текущей
  документации уже есть `userkey`, но в закреплённом адаптере такого поля нет.
  Такие узлы по-прежнему явно отклоняются: простое разрешение v6 потеряло бы
  аутентификацию. Нативные конфигурации с `userkey` отклоняются по той же причине.
  В двух старых Hiddify отчётах уточнилась только причина отказа; все digest
  узлов/групп/правил, source hashes и значения учёта остались прежними.

Встроенный `common/convert` **не является переносом без потерь**: он сохраняет
VLESS Encryption, но игнорирует PQV и размеры пакетов Gecko, а ветки Snell URI
у него нет. Android wire-стенд теперь вызывает именно этот конвертер через
локальный HTTP proxy-provider отдельно от URI/JSON конвертера приложения.
Перед запросом проверяется членство узла в provider-группе, чтобы её пустой
DIRECT fallback не дал ложный успех. Для нативных Reality controls явно указан
тот же флаг гибридного ключа, который использует приложение: проверка PQV
не смешивается с различиями handshake по умолчанию.

Для Gecko и Snell проверяются поля, отрицательные случаи и нативный синтаксис;
сетевую совместимость с их серверами этот этап не сертифицирует. Для
обязательных PQV и Hiddify ClientID нужна проверенная доработка ядра, а не
ослабление проверки в приложении. Ранее отклонявшийся sing-box H2 остаётся
закрыт до отдельного успешного native wire regression.

### Завершённые проверки — 2026-12-02

- JDK 21: прошли `compileDebugKotlin`, все **872 JVM-теста** (в том числе 14 новых
  регрессий экспортёров), `assembleDebug`, `assembleDebugAndroidTest`,
  `assembleRelease`, `detekt` и `lintDebug`. В lint остаются 49 warnings и 3 hints,
  включая два уведомления baseline; ошибок lint нет. Release APK — локальные
  неподписанные результаты сборки.
- На API 26 и API 35 полный инструментальный runner завершился с
  `OK (58 tests)`; опциональные wire-примеры передавались отдельными запусками ниже.
  Тест конвертера/ядра включает **44 входа × converted/runtime = 88 native `-t`
  проверок на каждой API**: 33 неизменённых ответа панелей, 4 примера экспортёров
  и 7 контролей Snell/WireGuard/AWG/native.
- Xray 26.10.31 loopback: API 26 — 62 успешных запроса, 8 ожидаемых отказов и один
  явно недоступный случай TFO; API 35 — 63 успеха и 8 ожидаемых отказов. В каждом
  прогоне также прошли 18 положительных контролей исходного ядра. VLESS Encryption
  проверен с X25519 и ML-KEM-768 аутентификацией, тремя appearance и обоими RTT
  через URI/JSON приложения и фактический provider-конвертер ядра. Нативный
  Reality control и вариант с заведомо неверным обязательным PQV подключились:
  закреплённое ядро игнорирует PQV, тогда как импорт приложения его отклоняет.
- sing-box 1.14.7 loopback на каждой API: 14 успешных Android-запросов, 2 ожидаемых
  TLS-отказа, 1 явный отказ импорта H2 и 17 контролей исходного клиента.
- Во всех шести debug/release APK для трёх ABI совпали SHA-256 и размер
  закреплённого ядра. Pin, исходники и бинарник ядра этим этапом не менялись.

Первоначальный параллельный прогон сборок и эмулятора прерван OOM на компьютере
и не используется как результат проверки. Итоговые проверки повторены по очереди:
один Gradle с `--no-daemon --max-workers=1`, heap 2 GiB и metaspace 512 MiB;
после его завершения — по одному эмулятору. Оба собственных эмулятора остановлены.
Физический телефон, отключённый root smoke-харнесс, публикация релиза и смена
версии в этом этапе не использовались.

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
