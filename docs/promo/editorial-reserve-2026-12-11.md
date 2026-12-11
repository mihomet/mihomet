# Редакционный запас Mihomet — семь выпусков

Основание: опубликованная стабильная **1.3.10**, проверка 11 декабря и повторная проверка 12 декабря 2026. Семь отдельных выпусков без назначенных дат; это локальные материалы, не публикации. Защищённая запись Buffer `6b1bd044c7ae215a67564a54` остаётся на **12 декабря 2026, 12:00 Asia/Yekaterinburg**.

Production root: `/home/misha/Видео/Mihomet/production/reserve/2026-12-11`. Общий редактируемый проект: `source/`, композиции `Reserve01`–`Reserve07`. Таблица статусов и hashes: `ledger.json`, индивидуальные `manifest.json`.

## Общие правила доказательств и звука

- Ни один ролик не обещает скорость, приватность, универсальную совместимость или рабочее соединение. Клиент требует свои серверы/подписку. Упоминания UI сверены по тегу `v1.3.10`; новые app/core-изменения не используются.
- Настоящие обезличенные экраны 1.3.9 показывают учебный профиль. Тестовые узлы не подключались; 2/2 и 0/0 относятся только к этому входу. Экран режимов взят из `docs/screenshots/settings.png` в теге v1.3.10; версия самого снимка независимо не установлена. Схемы явно обозначены как редакционные.
- Музыка синтезирована локально: четыре сменяющихся аккорда, мягкий бас, шестинотный мотив; для каждого выпуска свои тональность, seed и порядок нот. Без сторонних песен/семплов, без речи. Отдельные WAV: music/effects/score. Финальный mix целится в −16 LUFS, true peak ниже −1 dBTP; есть effects-only вариант.
- У каждого TikTok одна просьба: перейти в Telegram Mihomet_VPN. Ссылки в готовых TG-текстах ведут на уже существующие tagged GitHub-страницы; новый локальный HTML ещё не развёрнут.
- Даты и Buffer IDs для резерва пустые. Перед будущим планированием повторно сверить релиз, ссылки, полный дневной ledger и живую очередь, следовать `automation/README.md`; текущая задача не планирует резерв.

## Статусы

| № | Тема | Текст / исходники | Видео |
|---|---|---|---|
| 1 | Ссылка подписки или личный кабинет? | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |
| 2 | Какой формат выбрать у сервиса? | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |
| 3 | Что на самом деле значит 2 из 2? | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |
| 4 | Нужно ли выдавать root? | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |
| 5 | Какой APK скачать? | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |
| 6 | Отзыв без ссылки подписки | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |
| 7 | Импортировалось — значит работает? | готово: TG, caption, сценарий, TSX, звук | готово: master + effects-only, кадры/звук проверены |

[Сводная приёмка](evidence-2026-12-11/reserve-delivery.json) и [копия production ledger](reserve-2026-12-11/ledger.json) сохранены в репозитории. В каждом пакете: два 20-секундных MP4 (1080×1920, 30 fps), cover 1600 мс, тексты, сценарий, manifest и validation/review receipts. Для семи музыкальных masters измерены −16,00…−16,01 LUFS; максимальный true peak −2,83 dBTP. Сверены реальные AAC и исходные стемы; субъективного прослушивания на колонках/наушниках не было.

Редактируемый архив `mihomet-reserve-source.tar.gz` содержит 55 проверенных файлов, включая TSX/content JSON, pinned lockfile, исходные экраны, логотип, шрифты с лицензией и 21 оригинальный WAV. [Manifest исходников](reserve-2026-12-11/source-manifest.json) и [проверка архива](reserve-2026-12-11/source-archive-check.json) фиксируют точный состав и SHA-256; node_modules/caches/credentials исключены.

## 1. Ссылка подписки или личный кабинет?

**Отличие:** Объясняет выбор входного URL, а не форматы и не соединение.

**Папка:** `01-subscription-url/`; композиция `Reserve01`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

Ссылка на личный кабинет и URL подписки — разные вещи. В Mihomet нужен адрес, который ваш сервис выдаёт для импорта в клиент: «Подписки» → «Импорт из буфера», подтверждение и отчёт. Если вместо узлов пришла HTML-страница, проверьте endpoint у сервиса; не публикуйте полный URL.

Инструкция: https://github.com/mihomet/mihomet/blob/v1.3.10/docs/quick-start.ru.md
Нужна своя подписка или конфигурация.

**TikTok — готовый caption**

Для импорта в Mihomet нужен URL подписки от сервиса, а не адрес личного кабинета. Шаги — в Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Android #Подписки

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | Ссылка есть. / Но какая? / Кабинет и подписка — разные адреса. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Нужен URL / подписки. / Страница аккаунта; URL подписки сервиса / Копируй адрес, который сервис / выдаёт для импорта в клиент. | url editorial diagram, explicitly labeled |
| 9–15.6 с | Подписки → / Импорт из буфера / Подтверди импорт. / Затем проверь отчёт. | profiles-empty.png · Реальный экран 1.3.9 · учебный пример |
| 15–20 с | Начни с инструкции. / Telegram: Mihomet_VPN / Нужна своя подписка. | One Telegram call to action; own-subscription note |

**Проверяемое основание:** Stable v1.3.10 UI strings profiles_import_clipboard and SubscriptionRepository flow; existing synthetic 1.3.9 capture.

**Звук:** оригинальный ambient/plucks, seed `202612110`, transposition `0` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/01-subscription-url/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## 2. Какой формат выбрать у сервиса?

**Отличие:** Выбор исходного формата; не обещает эквивалентность Xray и Mihomo.

**Папка:** `02-native-format/`; композиция `Reserve02`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

Если сервис предлагает Clash/Mihomo YAML, попробуйте его первым: перенос между разными ядрами не нужен. Xray/Happ JSON, sing-box JSON и URI-списки тоже можно импортировать, но набор сохранённых параметров зависит от конфигурации и ядра. Поддержка формата не означает совместимость каждой настройки.

После импорта проверьте отчёт: узлы, правила и замечания. Разбор: https://github.com/mihomet/mihomet/blob/v1.3.10/docs/quick-start.ru.md
Серверы в комплект не входят.

**TikTok — готовый caption**

Если сервис выдаёт Clash/Mihomo, начни с нативного формата; после другого формата проверь отчёт. Разбор — Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Mihomo #Конвертер

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | JSON / или YAML? / Сначала посмотри, что выдаёт сервис. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Есть Mihomo? / Начни с него. / Clash / Mihomo YAML; Xray / Happ JSON; sing-box JSON / Нативный формат не требует / переноса между разными ядрами. | formats editorial diagram, explicitly labeled |
| 9–15.6 с | Другой формат? / Проверь перенос. / Отчёт показывает результат. / Возможности ядер различаются. | report.png · Отчёт 1.3.9 · учебный Xray-пример 2/2 · 0/0 |
| 15–20 с | Выбери формат / осознанно. / Telegram: Mihomet_VPN / Не каждый параметр переносится. | One Telegram call to action; own-subscription note |

**Проверяемое основание:** v1.3.10 UniversalConfigConverter, ClashYamlConverter and tagged compatibility notes.

**Звук:** оригинальный ambient/plucks, seed `202612111`, transposition `2` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/02-native-format/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## 3. Что на самом деле значит 2 из 2?

**Отличие:** Толкование счётчиков без обещаний всех поддержанных настроек или подключения.

**Папка:** `03-read-report/`; композиция `Reserve03`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

«2 из 2» в отчёте означает, что импортированы два узла из конкретного входа. Число правил относится к выбранной конфигурации; 0/0 может означать, что правил не было. Ни эти счётчики, ни отсутствие замечаний не подтверждают рабочее VPN-соединение.

Проверьте узлы, правила и предупреждения, а затем нужный сайт или приложение. В ролике — реальный отчёт 1.3.9 с двумя учебными узлами и без исходных правил.
Инструкция: https://github.com/mihomet/mihomet/blob/v1.3.10/docs/quick-start.ru.md
Нужна своя подписка или конфигурация.

**TikTok — готовый caption**

Счётчики в отчёте Mihomet описывают импорт, а работу соединения проверяют отдельно. Учебный пример 1.3.9; разбор — Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Конвертер #Android

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | 2 из 2. / Что дальше? / Отчёт отвечает на вопрос об импорте. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Узлы. Правила. / Замечания. / Число узлов; Правила выбранного конфига; Что не перенеслось / Счётчики описывают этот импорт. / Они не проверяют VPN-соединение. | report editorial diagram, explicitly labeled |
| 9–15.6 с | Читай отчёт, / а не только число. / В этом учебном примере: 2/2 узла. / Исходных правил нет: 0/0. | report.png · Реальный отчёт 1.3.9 · вымышленные узлы |
| 15–20 с | Проверь свой / результат импорта. / Telegram: Mihomet_VPN / Результат вашей подписки может отличаться. | One Telegram call to action; own-subscription note |

**Проверяемое основание:** ConversionReport.kt at v1.3.10; genuine 1.3.9 report and synthetic fixture provenance.

**Звук:** оригинальный ambient/plucks, seed `202612112`, transposition `-2` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/03-read-report/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## 4. Нужно ли выдавать root?

**Отличие:** Режим работы; не рекламирует скорость/батарею или новое ядро.

**Папка:** `04-no-root/`; композиция `Reserve04`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

Выдавать Mihomet root для обычного подключения не нужно. В настройках есть «Без Root (VPN)»: он использует системное разрешение Android. Root (TProxy) — отдельный режим для устройств с root-доступом и совместимой прошивкой.

Само разрешение VPN ещё не доказывает рабочий трафик. Выберите профиль и сервер, затем проверьте нужный сайт или приложение.
Шаги: https://github.com/mihomet/mihomet/blob/v1.3.10/docs/quick-start.ru.md
Нужна своя подписка.

**TikTok — готовый caption**

Для обычного подключения Mihomet выбери «Без Root (VPN)»; TProxy — отдельный root-режим. Инструкция — Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Android #Mihomo

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | Root? / Не обязателен. / Для обычного запуска есть VPN-режим. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Два режима. / Разные условия. / Без Root (VPN); Root (TProxy) / Обычный VPN — запрос Android. / TProxy — root и совместимая прошивка. | modes editorial diagram, explicitly labeled |
| 9–15.6 с | Для первого запуска — / Без Root (VPN). / Запрос Android разрешает VPN. / Проверь соединение отдельно. | modes.png · Экран из репозитория v1.3.10 · дата снимка не указана |
| 15–20 с | Начни / без root. / Telegram: Mihomet_VPN / Нужны свои серверы или подписка. | One Telegram call to action; own-subscription note |

**Проверяемое основание:** settings_mode_vpn_title/settings_mode_root_title in the stable v1.3.10 source; source-tag screenshot.

**Звук:** оригинальный ambient/plucks, seed `202612113`, transposition `5` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/04-no-root/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## 5. Какой APK скачать?

**Отличие:** Загрузка и обновление, без демонстрации новой функции приложения.

**Папка:** `05-apk-abi/`; композиция `Reserve05`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

В официальном релизе Mihomet 1.3.10 три APK: arm64-v8a для большинства современных телефонов, armeabi-v7a для старых 32-битных устройств и x86_64 для соответствующих Intel-устройств/эмуляторов. Если ABI неизвестен, уточните характеристики устройства.

Скачивание: https://github.com/mihomet/mihomet/releases/tag/v1.3.10
Обновление устанавливайте поверх приложения. При ошибке подписи сначала проверьте источник APK — не удаляйте приложение и данные ради обновления.
Нужна своя подписка или конфигурация.

**TikTok — готовый caption**

Выбери APK Mihomet под архитектуру устройства и сохрани данные при обновлении. Официальный релиз и инструкция — Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Android #APK

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | Три APK. / Какой твой? / Выбирай архитектуру, а не наугад. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Для большинства / телефонов — ARM64. / ARM64 · arm64-v8a; ARMv7 · armeabi-v7a; Intel · x86_64 / Архитектуру неизвестного устройства / уточни у производителя. | abi editorial diagram, explicitly labeled |
| 9–15.6 с | При обновлении / сохрани данные. / Ошибка подписи? Проверь источник. / Не удаляй рабочую установку. | Editorial update guidance; no fake application screen · Схема выбора · APK релиза 1.3.10 |
| 15–20 с | Открой / официальный релиз. / Telegram: Mihomet_VPN / Android 8+ · своя подписка | One Telegram call to action; own-subscription note |

**Проверяемое основание:** Live GitHub release v1.3.10 assets, three ABIs, sizes and digests; official signing/source guidance.

**Звук:** оригинальный ambient/plucks, seed `202612114`, transposition `-5` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/05-apk-abi/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## 6. Отзыв без ссылки подписки

**Отличие:** Безопасная обратная связь, без имитации настоящего обращения.

**Папка:** `06-safe-feedback/`; композиция `Reserve06`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

Для первого отзыва достаточно версии Mihomet, версии Android и результата: установил, импортировал, подключился или остановился на конкретном шаге. Успех и отказ от дальнейшего использования одинаково полезны. Журнал и исходный конфиг для такого отзыва не нужны.

Форма публичная, нужен аккаунт GitHub: https://github.com/mihomet/mihomet/issues/new?template=first_use.yml
Не прикладывайте URL подписки, UUID, пароли, ключи и HWID. Отчёты и снимки всё равно проверьте перед отправкой.
Нужна своя подписка или конфигурация.

**TikTok — готовый caption**

В отзыве о Mihomet достаточно версии, Android и результата; URL подписки и ключи не нужны. Форма — через Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Android #ОбратнаяСвязь

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | Нужен отзыв. / Не твои ключи. / Три коротких факта уже полезны. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Версия. Android. / Результат. / Mihomet 1.3.10; Android 15; Импорт: есть · подключение: нет / Это вымышленный пример отзыва. / Можно сообщить и об успехе. | feedback editorial diagram, explicitly labeled |
| 9–15.6 с | Открой отчёт. / Проверь файл. / Обычный отчёт — без исходника. / Снимки проверь перед отправкой. | profile-menu.png · Реальный экран 1.3.9 · учебный профиль |
| 15–20 с | Расскажи, / что получилось. / Telegram: Mihomet_VPN / GitHub-форма публичная · нужен аккаунт | One Telegram call to action; own-subscription note |

**Проверяемое основание:** Published first_use.yml form requirements at v1.3.10 and ConversionReport privacy contract.

**Звук:** оригинальный ambient/plucks, seed `202612115`, transposition `3` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/06-safe-feedback/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## 7. Импортировалось — значит работает?

**Отличие:** Диагностика результата, а не обучение импорту или интерпретации счётчика.

**Папка:** `07-three-checks/`; композиция `Reserve07`, 1080×1920, 30 fps, 20 секунд.

**Telegram — готовый текст**

Импорт профиля, запуск VPN и работа нужного соединения — три разных результата. Сначала посмотрите отчёт конвертации, выберите профиль и сервер, затем подтвердите VPN Android и откройте нужный сайт или приложение. Если настроили исключения, проверьте их отдельно.

Ping показывает результат конкретной проверки узла, а значок VPN — состояние Android. Они не подтверждают работу всех сервисов.
Порядок проверки: https://github.com/mihomet/mihomet/blob/v1.3.10/docs/quick-start.ru.md
Нужна своя подписка.

**TikTok — готовый caption**

Импорт, запуск VPN и работа нужного сайта — три разных проверки в Mihomet. Порядок — Telegram Mihomet_VPN; нужна своя подписка.
#Mihomet #Android #Mihomo

**Сценарий**

| Время | Текст и действие | Экран / доказательство |
|---|---|---|
| 0–3.6 с | Импорт есть. / А трафик? / Проверь три отдельных результата. | Whole canonical logo spring, large headline, dark flower |
| 3–9.6 с | Профиль → VPN / → нужный сервис / Профиль импортирован; VPN запущен; Нужный сайт работает / Каждый шаг проверяется отдельно. / Ping и значок VPN не заменяют тест. | checks editorial diagram, explicitly labeled |
| 9–15.6 с | Этот экран — / про импорт. / После выбора профиля и сервера / проверь нужное приложение. | report.png · Отчёт 1.3.9 · учебные узлы · VPN не включался |
| 15–20 с | Проверь / по шагам. / Telegram: Mihomet_VPN / Серверы не входят · нужна своя подписка | One Telegram call to action; own-subscription note |

**Проверяемое основание:** Stable conversion report semantics; quick-start connection flow; no runtime connectivity claim made.

**Звук:** оригинальный ambient/plucks, seed `202612116`, transposition `7` полутонов; акценты на переходах 3, 9 и 15 секунд. Стемы: `source/public/audio/07-three-checks/`.

**Статус: готово локально.** Финальные `video.mp4`, `video-effects-only.mp4` и `cover.jpg` проверены по реальному payload; полный decode, геометрия, звук, contact/transition sheets и полный кадр UI прошли проверку. SHA-256 и receipts — в индивидуальном manifest. Дата не назначена, запись Buffer не создавалась.

## Источники и ограничения

- [Стабильная 1.3.10](https://github.com/mihomet/mihomet/releases/tag/v1.3.10) и [машинная запись релиза](evidence-2026-12-11/release-evidence.json).
- [`strings.xml` RU](https://github.com/mihomet/mihomet/blob/v1.3.10/app/src/main/res/values-ru/strings.xml), [EN](https://github.com/mihomet/mihomet/blob/v1.3.10/app/src/main/res/values/strings.xml).
- [Конвертер и отчёт](https://github.com/mihomet/mihomet/tree/v1.3.10/app/src/main/kotlin/org/mihomet/app/core/config), [ограничения совместимости](https://github.com/mihomet/mihomet/blob/v1.3.10/docs/compatibility-research.md), [first-use form](https://github.com/mihomet/mihomet/blob/v1.3.10/.github/ISSUE_TEMPLATE/first_use.yml).
- `source/edit/asset-provenance.json`: исходные пути, SHA-256 и координаты crop реальных экранов. `source/public/audio/*/audio-provenance.json`: seed, RMS и происхождение звука.
- [Read-only Buffer receipt](evidence-2026-12-11/buffer-read-only.json): scheduled не означает sent или проверенную публичную видимость.
