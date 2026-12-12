# Home-screen widget and launcher icon / Виджет и иконка

## English

Add **Mihomet** from your launcher's widget picker. Resize it horizontally or vertically: the content uses five breakpoints, from a 1×1 control to a horizontal strip, portrait card, standard card and expanded card. The launcher controls the exact cell grid and available bounds. Russian and English text and large accessibility fonts are supported; the compact horizontal strip gives extra room to the status when fonts are large.

Tap the widget to connect or disconnect. The label and control show the actual VPN or Root TProxy mode. Connecting and disconnecting use an animated progress indicator; taps during an active transition are ignored. Connected means the service passed its readiness check. A watchdog recovery returns to connecting until the core becomes ready again. VPN permission must first be granted through the app when Android requires it.

The action stored in a placed widget keeps its intended mode across app-process recreation. An old stop action for one mode cannot stop a newer session in the other mode. The service also coalesces repeated start requests. Quick Settings uses the actual running mode when stopping, even if the preferred mode has since changed.

Android 12 and later use system wallpaper tones in light and dark mode. Android 8–11 use readable light/dark fallback colors. Widget artwork loads the launcher activity's icon resource; the startup splash uses the same adaptive launcher icon. Its foreground and monochrome artwork are kept within the adaptive safe area.

The integrated development build `cc40688` was verified on fresh task-owned API26 and API35 emulators. Each API covered 640 bound-host size/locale/font/orientation/phase cases, actual process recreation, four enabled-scale compositor animation pairs and a separate-UID controlled VPN request through real widget start/stop. API35 also covered 160 cases after changing actual wallpapers in day and night mode. The evidence ledger is [widget-quality-progress.md](widget-quality-progress.md). A ROOT state/handler test does not certify physical root access, firewall traffic, OEM launchers or Xposed hooks. This work does not publish a release or install on a physical phone.

## Русский

Добавьте **Mihomet** через список виджетов вашего лаунчера. Меняйте ширину и высоту: предусмотрены пять вариантов содержимого — элемент 1×1, горизонтальная полоска, вертикальная карточка, обычная и расширенная карточки. Точную сетку ячеек и доступное место задаёт лаунчер. Поддерживаются русский, английский и крупный системный шрифт; при крупном шрифте горизонтальная полоска отдаёт больше места состоянию.

Нажатие подключает или отключает соединение. Подпись и кнопка показывают фактический режим VPN или Root TProxy. При подключении и отключении отображается анимированный индикатор; повторные нажатия во время перехода игнорируются. Состояние «Вкл» появляется после проверки готовности службы. Восстановление watchdog снова показывает подключение до готовности ядра. Если Android требует разрешение VPN, сначала предоставьте его в приложении.

Сохранённое действие виджета сохраняет целевой режим после пересоздания процесса приложения. Старое действие остановки одного режима не останавливает новую сессию другого. Повторные команды запуска объединяются. Плитка быстрых настроек останавливает фактический режим, даже если предпочитаемый режим уже изменён.

На Android 12 и новее используются системные цвета обоев в дневной и ночной теме. На Android 8–11 применяются отдельные читаемые светлая и тёмная палитры. Виджет загружает ресурс иконки launcher activity; стартовый экран использует ту же адаптивную иконку. Основной и монохромный рисунки находятся внутри её безопасной области.

Интегрированная версия для разработки `cc40688` проверена на новых task-owned эмуляторах API26 и API35. На каждом API пройдены640 сочетаний размера, языка, шрифта, ориентации и состояния в настоящем AppWidgetHost, пересоздание процесса, четыре пары кадров анимации при включённых animation scales и контролируемый VPN-запрос из отдельного UID с реальными нажатиями запуска/остановки виджета. На API35 дополнительно проверены 160 сочетаний после смены настоящих обоев в дневной и ночной теме. Журнал — [widget-quality-progress.md](widget-quality-progress.md). Проверки модели и обработчиков ROOT не подтверждают физический root, трафик firewall, все OEM-лаунчеры или хуки Xposed. В этой работе нет публикации релиза или установки на физический телефон.
