# Публичное присутствие Mihomet — 1 декабря 2026 года

Исследование и черновики. После проверки основным агентом 1 декабря отправлен
[один ответ сопровождающему Awesome VPN](https://github.com/lgg/awesome-vpn/pull/13#issuecomment-7320392690)
по тексту раздела 6. Он сообщает о двух опубликованных исправлениях и явно
отделяет их от стабильного APK v1.3.9. Остальные действия ниже остаются предложениями;
PR, GitHub description/topics и релизы в рамках продвижения не изменялись. Приоритет текущей работы — совместимость клиента и автопатчинг ядра;
продвижение не должно отвлекать от их проверки.

## 1. Основания и границы проверки

Прочитаны локальные `README.md`, `README.ru.md`, `docs/promo/2026-11-28.md`,
`docs/promo/drafts-2026-11-04.md`, соответствующие разделы `CHANGELOG.md` и
`SECURITY.md`. Публичное состояние проверено read-only командами `gh repo view`,
`gh pr view`, `gh run view`, GitHub REST/GraphQL API и первичными страницами GitHub.
Старый Codex-чат не открывался. Личные подписки и диагностические отчёты не
использовались.

Сведения ниже — снимок на **1 декабря 2026 года**, а не мониторинг. Время публикации
релизов в источнике указано в UTC; перед отправкой любого текста перепроверить
страницу Releases и состояние целевой записи. GitHub Search отставал от файлов
`lgg/awesome-vpn`: наличие записи проверено непосредственно через Contents API,
поэтому пустой поисковый ответ не принят за отсутствие Mihomet.

## 2. Что опубликовано, а что ещё тестируется

| Канал | Проверенное состояние | Как описывать публично |
|---|---|---|
| [Стабильный v1.3.9](https://github.com/mihomet/mihomet/releases/tag/v1.3.9) | Опубликован 30 ноября 2026 года, 18:13:45 UTC; `prerelease=false`. Тег указывает на `d83b8e771e80c032a7e91430af0aeacb38f0c399`. Есть отдельные APK ARM64, ARMv7, x86_64 и `version-info.json`. | Доступный стабильный релиз с исправлениями интерфейса и существующим импортом/отчётами. Не приписывать ему более поздние исправления. |
| [Исходники a8677df](https://github.com/mihomet/mihomet/commit/a8677dfcef460085d8649fc0a29d8c2c5f840164) | Коммит опубликован 1 декабря; изменения находятся в `CHANGELOG.md` под `Unreleased`. [CI](https://github.com/mihomet/mihomet/actions/runs/46696800372) и [Signed test APK](https://github.com/mihomet/mihomet/actions/runs/46696799527) завершились успешно для этого полного SHA. | Опубликованные исходники и тестовая сборка; эти изменения ещё не входят в стабильный APK v1.3.9. |
| [Ядро](https://github.com/mihomet/core/releases/latest) | При проверке latest опубликованным релизом был `core-v1.19.33-mihomet.3`; такой же pin находится в приложении на `a8677df`. | Работа над автоматизацией и успешная проверочная сборка не означают, что новое ядро уже доставлено пользователям. |

Ссылки на неизменяемые сведения:
[README стабильного тега](https://github.com/mihomet/mihomet/blob/v1.3.9/README.md),
[README тестируемого коммита](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/README.md),
[Unreleased changelog](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/CHANGELOG.md#unreleased),
[проверки и ограничения конвертера](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/docs/converter-plan.md).

В описании стабильного v1.3.9 честно зафиксированы провал одного API 35 probe-теста
в main CI после успешного предрелизного прогона, жалоба на реконнекты Telegram в TUN
и неполное покрытие физических VPN/root-сценариев. Зелёный CI нового коммита не
меняет историю проверок старого релиза. Не обещать, что Telegram уже исправлен на
всех устройствах. Номер версии тестовой сборки также остался 1.3.9: для неё всегда
указывать SHA и ссылку на конкретный Actions run. Артефакт Actions не заменяет
отдельный стабильный или beta-релиз.

## 3. Каталоги: подтверждённое состояние

| Площадка | Проверенное свидетельство | Практическое действие |
|---|---|---|
| `lgg/awesome-vpn` | [PR #13](https://github.com/lgg/awesome-vpn/pull/13) принят 1 декабря, merge `a552de8fe8b623d5d7e0bc7d9b454f2121e055fb`. На текущем `master` запись присутствует в [README](https://github.com/lgg/awesome-vpn/blob/195db020bc136fd4299c5628d716b2998a8fd73d/README.md#android-clients), [CLIENTS](https://github.com/lgg/awesome-vpn/blob/195db020bc136fd4299c5628d716b2998a8fd73d/CLIENTS.md) и [COMPATIBILITY](https://github.com/lgg/awesome-vpn/blob/195db020bc136fd4299c5628d716b2998a8fd73d/COMPATIBILITY.md). | Один содержательный ответ на замечания с точными ссылками на исправления. Черновик ниже. Запрос на новую запись не нужен. |
| `fiedri/awesome-android-apps` | Это подтверждённый Awesome Android Apps, о котором шла речь: [PR #37](https://github.com/fiedri/awesome-android-apps/pull/37) принят 29 ноября, merge `ce1c90f584746771fd4da0592f54f329cb66c0bf`. Mihomet есть в [Security and Privacy JSON](https://github.com/fiedri/awesome-android-apps/blob/ce1c90f584746771fd4da0592f54f329cb66c0bf/apps/security-and-privacy.json) и [ALL_APPS](https://github.com/fiedri/awesome-android-apps/blob/ce1c90f584746771fd4da0592f54f329cb66c0bf/content/ALL_APPS.md). | Описание версионно-нейтральное, ссылка на `releases/latest` правильная. Повторная заявка не нужна. Если обновлять описание, добавить экспериментальный статус и отсутствие аудита, а не расширять обещания совместимости. |
| `pcqpcq/open-source-android-apps` | [PR #600](https://github.com/pcqpcq/open-source-android-apps/pull/600) принят 30 ноября, merge `78af6c6db10b60f9d269a7cbedc0cd1a3ae7cb9a`. Запись видна в текущем [Tools](https://github.com/pcqpcq/open-source-android-apps/blob/master/categories/tools.md). | Небольшая реальная правка: badge `Download-Releases` у Mihomet ведёт на корень `mihomet/mihomet`, а не на APK. Предложить замену только назначения ссылки на `https://github.com/mihomet/mihomet/releases/latest`; не менять соседние записи. |
| `F3FFO/AndroidFossApps` | [PR #71](https://github.com/F3FFO/AndroidFossApps/pull/71) остаётся `OPEN`, `mergedAt=null`; проверенный ответ не содержит отзывов и check runs. | Не называть приложение уже включённым. Новую заявку не создавать; отсутствие checks не выдавать за провал сборки. Пока не дублировать обращение сопровождающим. |

В старом `docs/promo/2026-11-28.md` первые три PR ещё описаны как открытые. Это
историческая запись; для текущего статуса использовать таблицу выше. Название
Awesome Android Apps распространено у разных репозиториев: вывод о принятии
основан на конкретном PR #37 и наличии записи, а не на совпадении названия.

### Что означает отзыв автора Awesome VPN

В [комментарии к PR #13](https://github.com/lgg/awesome-vpn/pull/13#issuecomment-7315435019)
сопровождающий описал выборочный статический просмотр чувствительных путей и
сообщил, что не обнаружил в просмотренных местах очевидного вредоносного сбора
или вывода данных. Он отдельно ограничил вывод: это не сертификация бинарника
или безопасности во время исполнения. Два предложения — ограничить постоянный
переезд URL между origins и убрать plaintext fallback при отказе Keystore.

Не использовать формулировки «прошёл аудит», «проверен на безопасность»,
«сертифицирован» или «в APK нет утечек». Принятие в каталог и целевой просмотр
нескольких путей исходников этого не доказывают. Существующие отметки
AI-generated / experimental / no independent audit следует сохранить.

## 4. Профиль проекта и собственные материалы

Публичное описание [репозитория](https://github.com/mihomet/mihomet) сейчас:

> Android VPN client for the mihomo (Clash.Meta) core — universal subscription conversion, M3 Expressive UI, non-root + root modes

Homepage уже ведёт на `https://github.com/mihomet/mihomet/releases/latest` —
полезная ссылка для установки; менять её незачем. Topics уже содержат
`android`, `clash`, `jetpack-compose`, `kotlin`, `material3`, `mihomo`,
`proxy-client`, `vpn`, `clash-meta`, `vless`, `xray`, `happ`, `mihomo-android`,
`sing-box`, `subscription-converter`. Для этого этапа добавлять ключевые слова
не требуется.

Возможное более точное description, только после рассмотрения основным агентом:

> Android client for mihomo: subscription conversion with loss reports, non-root VPN and optional root TProxy, Material 3 Expressive UI.

Слово «universal» допустимо как название компонента, но не как обещание
безусловной и полной совместимости. В короткой публичной формулировке лучше
подчеркнуть объяснимые потери и ограничения поддерживаемых форматов.

[Discussion #2](https://github.com/mihomet/mihomet/discussions/2) всё ещё посвящён
v1.3.8; ответов на момент проверки нет. Следующий собственный анонс разумно
привязать к проверенному beta-релизу с отдельным тегом и APK, чтобы не отправлять
новых пользователей за исправлениями в старый стабильный APK. Старый анонс не
переписывать так, будто новые изменения уже были в v1.3.8.

Скриншоты из текущих README подписаны как v1.3.8. Перед новым анонсом заменить их
актуальными кадрами именно предлагаемой сборки, используя синтетический профиль.
Старые тексты про v1.3.5, «все форматы», живую проверку семи панелей и прежние
числа тестов не копировать как актуальные факты. Не заявлять доступность в
F-Droid/IzzyOnDroid/Google Play: подтверждённый канал APK здесь — GitHub Releases.
Старые заметки о правилах сторонних сообществ не являются разрешением на
сегодняшнюю публикацию; в рамках этой проверки такие публикации не готовились.

## 5. Короткое описание EN/RU для текущего стабильного продукта

Эти варианты описывают уже существующие возможности v1.3.9 без присвоения ему
исправлений из `a8677df`. Они не называют приложение VPN-провайдером и не
обещают бесплатные серверы или совместимость с любой подпиской.

### EN

Mihomet is an experimental, GPL-3.0 Android 8+ client for mihomo. It converts
supported subscription formats with conversion-loss reports, offers non-root
VPN and optional root TProxy modes, and uses Material 3 Expressive. The codebase
is AI-generated; no independent security audit has been completed. Signed APKs
are available on GitHub Releases.

- [Source and limitations](https://github.com/mihomet/mihomet)
- [Published stable v1.3.9 APKs](https://github.com/mihomet/mihomet/releases/tag/v1.3.9)

Этот EN-вариант укладывается в 15–60 слов, предусмотренные текущими
[правилами описания fiedri](https://github.com/fiedri/awesome-android-apps/blob/ce1c90f584746771fd4da0592f54f329cb66c0bf/CONTRIBUTING.md).
При будущей правке каталога следовать его JSON/build-script процессу; не
создавать вторую запись Mihomet.

### RU

Mihomet — экспериментальный Android-клиент для mihomo, Android 8+, GPL-3.0.
Конвертирует поддерживаемые форматы подписок с отчётом о потерях, работает в
VPN-режиме без root и опционально через root TProxy. Интерфейс — Material 3
Expressive. Код создан ИИ; независимого аудита безопасности не было.
Подписанные APK доступны на GitHub Releases.

- [Исходники и ограничения](https://github.com/mihomet/mihomet)
- [Опубликованные APK стабильного v1.3.9](https://github.com/mihomet/mihomet/releases/tag/v1.3.9)

### Дополнение только для разговора о тестовой сборке — EN

Development update: commit
[a8677df](https://github.com/mihomet/mihomet/commit/a8677dfcef460085d8649fc0a29d8c2c5f840164)
adds converter-fidelity fixes, same-origin subscription URL migration and refusal
of new plaintext secret writes when Keystore encryption is unavailable. Its CI
and signed test-build workflow passed. These changes are not included in the
published stable v1.3.9 APK. Unsupported conversion cases still have explicit
limits; the tests do not establish universal compatibility.

### Дополнение только для разговора о тестовой сборке — RU

В опубликованном коммите
[a8677df](https://github.com/mihomet/mihomet/commit/a8677dfcef460085d8649fc0a29d8c2c5f840164)
исправлена часть потерь конвертации, постоянный переезд URL подписки ограничен
одним origin, а при отказе Keystore новые секреты не записываются открытым
текстом. CI и сборка подписанного тестового APK прошли. В опубликованный
стабильный APK v1.3.9 эти изменения ещё не входят. Ограничения неподдерживаемых
преобразований сохраняются; тесты не доказывают совместимость с любой подпиской.

## 6. Отправленный ответ в lgg/awesome-vpn#13

После проверки исходников и Releases этот ответ отправлен 1 декабря 2026 года,
18:05:40 UTC. Ссылка на опубликованный комментарий приведена в начале документа.
Текст ниже сохранён как запись отправленного сообщения; повторно его не отправлять.

---

Thanks for merging the entry and for reviewing those specific source paths.
Both hardening suggestions are addressed in
[commit a8677df](https://github.com/mihomet/mihomet/commit/a8677dfcef460085d8649fc0a29d8c2c5f840164):

- Persistent `New-Url` / `Fallback-Url` migration now requires the same scheme,
  host and effective port. Cross-origin hints leave the saved URL unchanged;
  changing origin requires an explicit URL edit. The existing cross-origin
  HTTP-redirect header stripping remains in place.
  [Policy and regression tests](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/app/src/test/kotlin/org/mihomet/app/SubscriptionRedirectPolicyTest.kt).
- New secret writes now fail if the Keystore is unavailable or encryption fails,
  instead of persisting plaintext. Existing ciphertext is preserved, and legacy
  plaintext remains readable for migration.
  [Implementation](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/app/src/main/kotlin/org/mihomet/app/data/crypto/SecretsCipher.kt)
  and [Keystore-failure storage regression](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/app/src/androidTest/kotlin/org/mihomet/app/SecureStorageInstrumentedTest.kt).

These changes are published in source, and the exact commit passed
[CI, including API 26 and API 35 instrumentation](https://github.com/mihomet/mihomet/actions/runs/46696800372)
and the [signed test-build workflow](https://github.com/mihomet/mihomet/actions/runs/46696799527).
They are **not included in the currently published stable v1.3.9 APK**.
The [security notes](https://github.com/mihomet/mihomet/blob/a8677dfcef460085d8649fc0a29d8c2c5f840164/SECURITY.md#subscription-migration-and-secret-writes-unreleased)
mark them as unreleased.

The experimental / AI-generated / no independent audit caveats remain accurate.
Your targeted static review should not be described as an APK or runtime
security certification. Thanks for the concrete suggestions.

---

## 7. Рекомендованная последовательность

1. **Ближайшее внешнее действие после рассмотрения:** один ответ в принятом
   `lgg/awesome-vpn#13` по черновику выше. Он закрывает конкретные замечания
   сопровождающего доказуемыми ссылками и честно различает исходники/тестовую
   сборку и опубликованный релиз. В этом подзадании ответ не отправлен.
2. Отдельно, при удобном окне, предложить одну правку Download-ссылки в
   `pcqpcq/open-source-android-apps`; новая карточка приложения не нужна.
3. Закончить текущую проверку совместимости клиента с ядром. При выпуске beta
   сформировать анонс с точным тегом, SHA, версией ядра, известными ограничениями
   и APK; не переносить автоматически тестовые утверждения на другой бинарник.
4. После появления проверенного релиза при необходимости обновить существующие
   записи и собственный анонс. Не делать массовую рассылку одинаковых текстов и
   не просить сопровождающих снять раскрытие отсутствия независимого аудита.

Это конечный промо-пакет для рассмотрения, а не запущенная кампания. Автоматизации,
посты, PR и изменения GitHub metadata не создавались.
