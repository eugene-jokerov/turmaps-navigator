# AGENTS.md

## Проект
Оффлайн-навигатор на OSMDroid (Android, minSdk 23 / Android 6+).
Данные шагомера телефона или внешних Bluetooth-устройств, работа без GPS.
Сейчас реализован только показ карты (онлайн-тайлы OSM MAPNIK).

## Стек
- Kotlin, AGP 9.5.3 (Kotlin встроен в AGP), Gradle 9.6, compileSdk/targetSdk 37
- Зависимости: androidx appcompat/core-ktx, material, org.osmdroid:osmdroid-android 6.1.20
- Пакет: com.turmaps.navigator

## Язык
- Ответы пользователю в чате — на русском.
- Служебные рассуждения и ход работы (thinking, промежуточные шаги) — на английском.

## Главное правило: работа в интерактивном режиме
1. Делаем один логически завершённый шаг за раз — не «всё сразу».
2. После шага: собираем `assembleDebug` (и тесты, если есть), коммитим и сообщаем, что именно проверить на эмуляторе/устройстве (сценарий проверки, что должно быть видно).
3. Останавливаемся и ждём обратной связи пользователя. Без подтверждения «работает» дальше не идём и не начинаем следующий шаг.

## Сборка
- `java` в PATH нет — задавать `JAVA_HOME` на каталог `jbr` внутри установки Android Studio (рядом с `bin/studio.sh`).
- Android SDK: путь прописан в `local.properties` (`sdk.dir`), файл создаёт Android Studio и он не коммитится.
- Команда: `./gradlew --no-daemon assembleDebug`
- APK: `app/build/outputs/apk/debug/app-debug.apk`
- `adb` — из `platform-tools` внутри Android SDK (в PATH может отсутствовать).
- Новые зависимости — через `gradle/libs.versions.toml`; версии проверять в Maven Central, не выдумывать.

## Правила кода
- Делать только то, что нужно для текущего шага: не рефакторить и не трогать файлы, не относящиеся к шагу.
- Строки интерфейса — в `res/values/strings.xml`, а не в коде.
- Разрешения добавлять только когда реально нужны, с объяснением пользователю.
- Конфиг osmdroid (`userAgentValue`, каталоги кэша) — в `TurmapsApp`; без разрешений на запись, где можно (Android 6+: `getExternalFilesDir(null)`).
- Карта — главный экран: приложение открывается сразу на карту.

## Git
- Ветка `main`, remote `origin` = `git@github.com:eugene-jokerov/turmaps-navigator.git` (SSH; HTTPS без токена не работает).
- Коммиты — по завершении шага, на русском, короткой строкой («Добавил…», «Исправил…»), затем `git push`.
- `.idea/`, `local.properties`, `build/`, ключи — не коммитить (уже в `.gitignore`).
