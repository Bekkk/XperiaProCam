# Xperia Pro Cam — проект Android (Kotlin, Camera2, OpenGL ES, Compose)

Целевое устройство: Sony Xperia 1 V (XQ-DQ72), Android 15. minSdk 33, targetSdk/compileSdk 35.

## Как получить APK

### Вариант A — Android Studio (рекомендуется)
1. Android Studio Ladybug (2024.2) или новее → **File › Open** → папка проекта.
2. Дождаться Gradle Sync (скачает Gradle 8.11.1, AGP 8.7.3, Kotlin 2.0.21, Compose).
   Если Studio попросит Gradle wrapper — согласиться (в архиве нет бинарного `gradle-wrapper.jar`).
3. **Build › Build App Bundle(s) / APK(s) › Build APK(s)**.
4. APK: `app/build/outputs/apk/debug/app-debug.apk`.

### Вариант B — без Android Studio, через GitHub Actions
1. Создать репозиторий на GitHub и загрузить в него содержимое папки.
2. Вкладка **Actions** → workflow **Build APK** запустится сам (или *Run workflow*).
3. Скачать артефакт **XperiaProCam-debug-apk**.

### Вариант C — командная строка (установлены JDK 17, Android SDK, Gradle 8.11+)
```
gradle wrapper --gradle-version 8.11.1
./gradlew :app:assembleDebug
```

### Установка на телефон
`adb install -r app-debug.apk` или скопировать APK на телефон и разрешить установку из этого источника.

## Что работает в этой сборке
- Обнаружение модулей XQ-DQ72 (UW / Wide / Tele / Front), зум-кнопки 0.7× / 1× / 2× / 3.5× / 5.2× по данным HAL.
- Превью и видео через `iphone_look_shader.frag` (tone mapping, защита скинтонов, Rec.709 SDR, дизеринг).
- Видео: H.264 High, I-кадр раз в 1 с, 1080p/4K × 30/60 fps (20/30/45/60 Мбит/с), AAC 256 кбит/с,
  цветовые метки BT.709 / SDR / limited. Файлы: `Movies/XperiaProCam`.
- Видео 10-bit HLG с сенсора (если HAL позволяет) → тональное сжатие в шейдере → SDR.
- Гибридная стабилизация OIS + PREVIEW_STABILIZATION в видео.
- Форматы кадра 9:16 / 4:5 / 3:4 / 16:9 — одинаковый кроп превью и файла.
- Ползунки EV и баланса белого, Face/Eye AF с плавным сглаживанием, индикатор «Мало света».
- Фото: ZSL-серия (4 кадра) + брекетинг EV−2, EV−2, EV+1 → `PhotoMergeEngine`:
  тайловое выравнивание (`TileAligner`, CPU) → слияние на GPU (`merge.frag`, RGBA16F) →
  локальный tone mapping (`loglum.frag`, `photo_finish.frag`) → JPEG с кропом и EXIF (`Pictures/XperiaProCam`).
- Ночь: 6–9 кадров с выдержкой в пределах «ручного» лимита + кадр EV−1.5 для ламп; тот же движок с ночным пресетом.
- Если слияние не удалось (нет float-рендера, ошибка GL) — сохраняется один ZSL-кадр, снимок не теряется.

## Ограничения (честно)
- Слияние проверено на синтетической сцене (WebGL2/SwiftShader), не на Adreno 740 и не на реальных снимках XQ-DQ72.
  Параметры `DAY_LOOK` / `NIGHT_LOOK` в `PhotoMergeEngine.kt` нужно донастроить по реальным кадрам.
- Пакет `photo` прошёл полную проверку типов Kotlin против заглушек Android API; весь проект целиком
  (Camera2-контроллер, Compose UI, видео) — только синтаксис. Gradle-сборка APK не выполнялась (нет Android SDK).
- На границе очень яркой и тёмной области возможен лёгкий светлый ореол (локальный tone mapping).
- Время обработки на устройстве не измерено (ориентир: 1–3 с на 12 Мп).
- Ориентация фото задаётся только через EXIF по ориентации сенсора (телефон в портрете).
