# AGENTS.md

## Проект
Оффлайн-навигатор на OSMDroid (Android, minSdk 23 / Android 6.0+).
Определение перемещения по данным встроенного шагомера/компаса телефона или внешних Bluetooth-устройств, работа полностью без GPS.

## Стек и архитектура
- **Язык и сборка:** Kotlin, AGP 9.5.3 (Kotlin встроен в AGP), Gradle 9.6, compileSdk/targetSdk 37, **minSdk 23 (Android 6.0)**.
- **UI:** [XML Layouts + ViewBinding / Jetpack Compose — указать нужное]. Карта — главный экран, приложение открывается сразу на карту.
- **Зависимости:** androidx appcompat/core-ktx, material, `org.osmdroid:osmdroid-android:6.1.20`.
- **Пакет:** `com.turmaps.navigator`
- **Разделение слоёв:** логику сенсоров (шагомер, магнитометр/акселерометр), расчёт координат (Dead Reckoning) и работу с BLE выносить в отдельные классы/менеджеры, не смешивать с кодом Activity/Fragment.
- **Движение по треку:**
    - [TrackGeometry.kt](app/src/main/java/com/turmaps/navigator/TrackGeometry.kt) — чистая геометрия трека (длина, `pointAt`, `nearestOnTrack`), константы `STEP_METERS = 0.70`, `WHEEL_CIRCUMFERENCE_METERS = 2.31` (29" колесо). Тестируется на JVM.
    - [TrackPositionTracker.kt](app/src/main/java/com/turmaps/navigator/TrackPositionTracker.kt) — состояние движения указателя (IDLE/RUNNING/PAUSED), пройденное расстояние; чистая логика.
    - [DistanceSensor.kt](app/src/main/java/com/turmaps/navigator/DistanceSensor.kt) — интерфейс источника приращений `DistanceSensor` + `SensorSource { STEP, BLE }`.
    - [StepSensorSource.kt](app/src/main/java/com/turmaps/navigator/StepSensorSource.kt) — `TYPE_STEP_COUNTER` → `TYPE_STEP_DETECTOR` → fallback по акселерометру (`AccelerometerStepDetector`, пиковый детектор) на устройствах без аппаратного шагомера (например, Galaxy A30); шаг по умолчанию 0.70 м (настраивается в настройках), `ACTIVITY_RECOGNITION` запрашивается только при наличии аппаратного шагомера.
    - [BleCscSensor.kt](app/src/main/java/com/turmaps/navigator/BleCscSensor.kt) — CSC Service (0x1816), CSC Measurement (0x2A5B), обороты × окружность колеса (по умолчанию 2.31 м); переподключение при обрыве.
    - Сканирование BLE (SCAN_MODE_LOW_LATENCY) показывает все найденные устройства; CSC-совместимые (0x1816 в serviceUuids или serviceData) помечаются меткой CSC и идут первыми. Последний успешно подключённый датчик сохраняется в SharedPreferences, при повторном выборе BLE — автопереподключение (с откатом к сканированию через 8 с).
    - На Android 6–11 (API < 31) для BLE-сканирования должна быть включена системная геолокация — иначе сканер не возвращает результатов; приложение проверяет это и предлагает открыть настройки, после возвращения сканирование продолжается автоматически.
    - Кнопка настроек (под Старт) открывает диалог настроек приложения: датчик движения («Датчик движения» — шагомер или BLE; для BLE показывается привязанный датчик с кнопкой «Отвязать датчик», при отвязке датчик по умолчанию возвращается к шагомеру), окружность колеса («Окружность колеса, мм») и длина шага («Длина шага, м»), хранятся в SharedPreferences (`default_source`, `wheel_mm`, `step_meters`).
    - Кнопка «Старт» (IDLE) сразу запускает датчик, выбранный в настройках (отдельного выбора при нажатии нет); для BLE без привязанного датчика открывается сканирование. «Продолжить» после паузы использует датчик из сохранённого прогресса.
    - [TrackPointerView.kt](app/src/main/java/com/turmaps/navigator/TrackPointerView.kt) — указатель поверх карты, перетаскивание (долгое нажатие + drag).
    - Кнопки Старт и Настройки — колонка под кнопкой GPX (видна только при загруженном треке); Старт объединённая: в IDLE — «Старт» (выбор датчика), в RUNNING — «Пауза», в PAUSED — «Продолжить». Сброса пройденного нет — при снятии трека измерение останавливается. Измерение работает и в фоне (Foreground Service), при `onPause` ставится только отвязка UI; состояние хранится в SharedPreferences (переживает поворот экрана и перезапуск).
    - BLE после поворота экрана переподключается заново (выбор датчика); шагомер восстанавливается автоматически.
    - [MeasurementService.kt](app/src/main/java/com/turmaps/navigator/MeasurementService.kt) — Foreground Service (уведомление + `foregroundServiceType="connectedDevice|health"`, тип в `startForeground` выбирается по источнику: шагомер/акселерометр — `FOREGROUND_SERVICE_TYPE_HEALTH` с `FOREGROUND_SERVICE_HEALTH` и `HIGH_SAMPLING_RATE_SENSORS` в манифесте, BLE — `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` с `FOREGROUND_SERVICE_CONNECTED_DEVICE`; канал API 26+, `POST_NOTIFICATIONS` на API 33+; на время RUNNING по шагомеру/акселерометру держит `PARTIAL_WAKE_LOCK` (`WAKE_LOCK`), чтобы при выключенном экране non-wake-up акселерометр продолжал присылать события и система не уходила в suspend; снимается на паузе/стопе/`onDestroy`, для BLE не берётся): измерение продолжается в фоне (свёрнутое приложение), держит датчик и `TrackPositionTracker`; Activity привязывается к сервису (`LocalBinder`) в `onResume` и отвязывается в `onPause`; `onPause` больше не ставит паузу. Уведомление показывает пройденное расстояние и кнопки Пауза/Продолжить/Сбросить (при паузе сервис останавливается, состояние сохраняется в SharedPreferences `turmaps_prefs` ключ `measurement` через [MeasurementProgress.kt](app/src/main/java/com/turmaps/navigator/MeasurementProgress.kt); после перезапуска процесса «RUNNING» восстанавливается как пауза).

## Язык
- Ответы пользователю в чате — на русском.
- Служебные рассуждения и ход работы (thinking, промежуточные шаги) — на английском.

## Главное правило: работа в интерактивном режиме
1. Делаем один логически завершённый шаг за раз — не «всё сразу».
2. Если сборка или юнит-тесты упали — исправляем ошибки в рамках текущего шага. Нерабочий код не коммитим.
3. После успешного шага: собираем `assembleDebug`, устанавливаем свежий APK на запущенный эмулятор/устройство (`adb install -r app/build/outputs/apk/debug/app-debug.apk`), коммитим и пушим изменения.
4. **Никаких самостоятельных проверок UI:** не делать скриншоты (`screencap`), не снимать дампы экрана (`uiautomator`), не кликать по интерфейсу через `adb` и не запускать сторонние UI-проверки. Визуальную и функциональную проверку в эмуляторе выполняет только пользователь — в этом главный смысл интерактивного режима.
5. Сообщаем пользователю, что именно проверить в эмуляторе (пошаговый сценарий проверки и ожидаемый результат).
6. Останавливаемся и ждём обратной связи пользователя. Без подтверждения «работает» дальше не идём и не начинаем следующий шаг.

## Сборка и окружение
- **ОС:** [Linux / macOS / Windows].
- **Java:** `java` в PATH нет — задавать `JAVA_HOME` на каталог `jbr` внутри установки Android Studio (рядом с `bin/studio.sh`, например `[~/android-studio/jbr]`).
- **Android SDK:** путь прописан в `local.properties` (`sdk.dir`), файл создаёт Android Studio и он не коммитится.
- **Команда сборки:** `./gradlew --no-daemon assembleDebug`
- **Выходной APK:** `app/build/outputs/apk/debug/app-debug.apk`
- **ADB и деплой:** запускать из `$SDK_DIR/platform-tools/adb` (в PATH может отсутствовать). Использовать `adb` только для обновления сборки командой `$SDK_DIR/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk` (если эмулятор не запущен — предупредить пользователя).
- **Зависимости:** новые библиотеки добавлять строго через `gradle/libs.versions.toml`; версии предварительно проверять в Maven Central, не выдумывать.

## Правила кода и специфика Android
- **Совместимость с Android 6.0+ (minSdk 23):**
    - Весь код и подключаемые зависимости обязаны поддерживать `minSdk 23` без крашей на старых устройствах (не повышать `minSdk`).
    - Любые вызовы API старше API 23 оборачивать в проверку `Build.VERSION.SDK_INT >= Build.VERSION_CODES.X` с корректным fallback для Android 6–9 (включая каналы уведомлений API 26+, разрешения и сенсоры).
    - Учитывать, что на старых устройствах может отсутствовать аппаратный шагомер (`TYPE_STEP_DETECTOR` / `TYPE_STEP_COUNTER`) или нужный профиль BLE — корректно проверять наличие сенсоров (`getDefaultSensor(...) != null`) и сообщать пользователю, а не падать.
    - Использовать compat-обёртки (`ContextCompat`, `AppCompatResources` и т. д.) для ресурсов, цветов и системных вызовов.
- **Минимальное вмешательство:** делать только то, что нужно для текущего шага; не рефакторить и не трогать файлы, не относящиеся к шагу.
- **Ресурсы:** все строки интерфейса выносить в `res/values/strings.xml`, не хардкодить в Kotlin.
- **Карта (OSMDroid):**
    - Конфиг osmdroid (`userAgentValue`, каталоги кэша) хранить в `TurmapsApp`; использовать `getExternalFilesDir(null)` (Android 6+), чтобы не запрашивать лишние разрешения на хранилище.
    - Обязательно пробрасывать жизненный цикл (`mapView.onResume()` / `mapView.onPause()`), чтобы избегать утечек памяти и зависания отрисовки.
    - Для работы без интернета явно управлять режимом сети через `mapView.setUseDataConnection(...)` и учитывать локальные форматы тайлов ([MBTiles / SQLite / ZIP]).
- **Разрешения и работа без GPS:**
    - Никаких разрешений на геолокацию (`ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`), если это не требуется системным API на старых версиях Android (например, для BLE-сканирования на Android 6–11).
    - Разрешения запрашивать только в момент реальной необходимости, с понятным объяснением пользователю:
        - Встроенный шагомер: `ACTIVITY_RECOGNITION` (только для Android 10 / API 29+; на Android 6–9 разрешение не требуется).
        - Внешние BLE-датчики: `BLUETOOTH_SCAN` (с флагом `neverForLocation`) и `BLUETOOTH_CONNECT` для Android 12 / API 31+; для Android 6–11 — `BLUETOOTH` / `BLUETOOTH_ADMIN` (и `ACCESS_FINE_LOCATION` с `maxSdkVersion="30"`, если требуется системным сканером BLE).
- **Фоновая работа:** при добавлении подсчёта шагов с выключенным экраном использовать `Foreground Service` с постоянным уведомлением (с созданием `NotificationChannel` на API 26+) и корректным `foregroundServiceType` для targetSdk 37 (`health` / `connectedDevice`).

## Git
- Ветка `main`, remote `origin` = `git@github.com:eugene-jokerov/turmaps-navigator.git` (SSH; HTTPS без токена не работает).
- Коммиты — только после успешной сборки шага, на русском, короткой строкой в прошедшем времени («Добавил…», «Исправил…»), затем `git push`.
- При изменении архитектуры, стека или правил сборки — обновлять `AGENTS.md` в рамках того же шага.
- `.idea/`, `local.properties`, `build/`, ключи — не коммитить (уже в `.gitignore`).

