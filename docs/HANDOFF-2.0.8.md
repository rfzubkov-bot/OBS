# OBS 2.0.8 — промт для продолжения в другом чате

Скопируй этот файл целиком в новый чат как стартовый контекст. Он описывает,
что такое проект, что сделано в 2.0.8, где что лежит и что осталось.

---

## 1. Что за проект

- **OBS** — Android-VPN (форк WDTT). Туннель идёт поверх TURN-релеев звонков VK.
- Репозиторий: `D:\dev\qwdtt-obs`.
  - Приложение: Kotlin + Jetpack Compose, пакет `net.qwdttclient.app`, метка «OBS».
  - Go-клиент: `go_client/` → собирается в `libclient.so` (arm64).
  - Go-сервер: `server/` → деплой на VPS по SSH.
- **Рабочая ветка:** `obs-vkteams-206` (базой был чистый `obs-deploy` = 1.8.6, где есть
  деплой и все фичи 1.8.x; в неё портирован ТОЛЬКО VK Teams, методы anonymous/call-link убраны).
- **Язык общения с пользователем — русский.**

### Жёсткие правила
- **Секреты** (пароли, PrivateKey, тексты подписок) НЕ коммитить и НЕ выводить в чат.
- **Готовый APK всегда** класть в `C:\Users\User\Downloads\` как `OBS-<версия>.apk`.
- **Версия растёт на единицу** с каждым релизом: 2.0.6 → 2.0.7 → 2.0.8 → 2.0.9…

### Как работает подключение (важно для понимания кода)
- Режим по умолчанию — **VK Teams**: Go-движок сам регистрирует VK-Teams-гостя и создаёт
  собственный звонок в OK Calls, берёт `turn_server` из ответа. Аккаунт VK и ссылка на
  звонок НЕ нужны. Креды живут ~8 ч, кэшируются (10 стримов на кэш, группа = свой звонок).
- Если VK Teams недоступен (`VK_TEAMS_UNAVAILABLE`) и выполнен вход в аккаунт VK — переход
  на аккаунт-режим. Иначе фатальная ошибка.
- Обфускация: каждый UDP-пакет завёрнут в RTP-заголовок. PT 111 = audio/OPUS, 96 = video/H264.
  PT НЕ входит в nonce AEAD и покрыт как AAD — поэтому сервер уже принимает оба типа,
  микс PT правок сервера НЕ требует.

---

## 2. Что сделано в 2.0.8 (три фичи)

### (a) Маскировка «Аудио+видео» (микс)
Пакеты идут вперемешку как аудио и видео одного звонка — ближе к настоящему WebRTC, устойчивее к DPI.

- `go_client/obfs.go`:
  - константы `obfsPTAudio=111`, `obfsPTVideo=96`; поле `ObfsConfig.Mix bool`.
  - `NewObfsConfig` для «mix»: pad=60, mix=true. `normalizeObfsMode` знает «mix».
  - в `obfsWrapPacket` перед записью заголовка:
    ```go
    pt := cfg.PayloadType
    if cfg.Mix {
        if c%4 == 0 { pt = obfsPTAudio } else { pt = obfsPTVideo }
    }
    out[1] = pt & 0x7F
    ```
- `app/.../settings/SettingsStore.kt`: `normalizeObfsMode` знает «mix», `obfsModeDisplay` → «Аудио+видео (микс)».
- `app/.../ui/home/SettingsScreen.kt`: в пикере пункт `ArdttChoice("mix", "Аудио+видео")` + подсказка.
- Сервер НЕ менялся (см. выше).

### (b) Кнопка «кофе» + QR СБП
Маленькая кнопка в шапке главного экрана справа; по нажатию — диалог с QR-кодом СБП.

- `app/.../ui/home/HomeScreen.kt`:
  - `var donateOpen by remember { mutableStateOf(false) }`.
  - импорт `import androidx.compose.material.icons.outlined.LocalCafe` (⚠ extended-иконкам
    нужен ЯВНЫЙ per-icon import, иначе `Unresolved reference` — одного `Icons.Outlined.X` мало).
  - кнопка `icon = Icons.Outlined.LocalCafe`, `onClick = { donateOpen = true }`.
  - диалог `ArdttDialog` с `Image(R.drawable.sbp_donate_qr)` 240.dp на белом фоне.
- `app/src/main/res/drawable-nodpi/sbp_donate_qr.png` — картинка QR (от пользователя).

### (c) Фикс залипания паузы на слабой сети
Раньше при переходе со слабой сети на 4G/5G телефон мог остаться на паузе: фоллбэк на
`linkDownstreamBandwidthKbps` залипал низким, пока на паузе, и VPN не возобновлялся.

- `app/.../tunnel/TunnelService.kt`, `underlyingNetworkIsWeak()` переписан на достоверный тип:
  ```kotlin
  val gen = cellularGeneration() ?: return false
  return gen <= 2
  ```
  Пауза только на достоверно медленной сети (2G/EDGE); на 4G/5G — сразу возобновление.
  `cellularGeneration()` использует `TelephonyManager.dataNetworkType` (нужен `READ_PHONE_STATE`).

---

## 3. Где что лежит

| Что | Путь |
|---|---|
| Готовый APK 2.0.8 | `C:\Users\User\Downloads\OBS-2.0.8.apk` (26.4 МБ, versionName 2.0.8) |
| Версия | `version.txt` → `2.0.8` |
| Релиз-ноты (нужны для gradle-таски copyWhatsNew) | `docs/releases/v2.0.8.md` |
| Go-обфускация | `go_client/obfs.go` |
| VK Teams креды | `go_client/creds_teams.go`, ветка в `go_client/creds.go` |
| Режим авторизации | `go_client/vk_account.go`, `go_client/main.go` |
| Настройки (режимы) | `app/.../settings/SettingsStore.kt` |
| Туннель/пауза | `app/.../tunnel/TunnelService.kt`, `TunnelManager.kt` |
| Главный экран (кофе) | `app/.../ui/home/HomeScreen.kt` |
| Пикер маскировки | `app/.../ui/home/SettingsScreen.kt` |
| Сервер (создание клиента без хеша) | `server/admin_api.go` |

(Префикс пути приложения: `app/src/main/java/com/wdtt/client/`.)

---

## 4. Как собрать (Windows, Git Bash)

Тулчейн: Go 1.26.11, NDK r27c, JDK 17, Gradle 9.1.0, SDK в `D:/dev/tools/sdk`.

```bash
cd /d/dev/qwdtt-obs
export JAVA_HOME='D:\dev\tools\jdk17'
export PATH="/d/dev/tools/go/bin:/d/dev/tools/jdk17/bin:$PATH"
export GRADLE_USER_HOME='D:\dev\tools\gradle-home'
export ANDROID_NDK_HOME="D:/dev/tools/ndk-unz/android-ndk-r27c"
/d/dev/tools/gradle-9.1.0/bin/gradle --no-daemon -PtargetAbis=arm64-v8a :app:assembleRelease
# APK: app/build/outputs/apk/release/app-arm64-v8a-release.apk
# затем скопировать в Downloads как OBS-2.0.8.apk
```

Проверить versionName:
```bash
"D:/dev/tools/sdk/build-tools/35.0.0/aapt.exe" dump badging <apk> | grep versionName
```

---

## 5. Проверка на реальном устройстве (журнал 08.12.2026, vivo, 18 потоков)

Работает штатно:
- `VK auth mode: teams`; креды получены (TURN-адреса, живут ~7h49m), кэш переиспользуется.
- `WRAP: ON (password HKDF + RTP AEAD)` — обфускация активна.
- Деплой: `WDTT_DEPLOY_OK`, воркеры `[READY]`, трафик идёт (к 01:50 — 64.95 МБ, пинг ~130 мс).
- Отдельные `поток не отвечает 15с/60с` — обычная ротация воркеров, переподключаются.

Что НЕ подтверждено этим журналом:
- **Пауза/возобновление** — за сессию телефон был на хорошей сети, логика паузы не триггерилась.
  Регрессий нет, но фикс (c) надо проверить отдельно: слабая сеть → 4G, убедиться что возобновляется.
- **Режим «микс»** в журнале отдельной строкой не логируется (видно только общий RTP AEAD).
  Проверять — включить в Настройках и смотреть, что трафик идёт.

Известное ограничение (НЕ баг): на ~162 потоках один VK-Teams-звонок упирается в
`error 486: Allocation Quota Reached` (лимит слотов VK TURN на звонок). На 9–18 потоках ок.

---

## 6. Что осталось (оба заблокированы, ждут решения пользователя)

1. **Новый release-ключ подписи.** Пользователь выбрал «Новый release-ключ», но генерация
   keystore так и не прошла (классификатор был недоступен). APK сейчас подписан старым/debug-ключом.
   Нужно: сгенерировать keystore, прописать в `app/build.gradle(.kts)` signingConfig, пересобрать.
   ⚠ Пароли keystore НЕ коммитить и НЕ выводить в чат.

2. **Пуш ветки `obs-vkteams-206` на GitHub.** Упирается в 403:
   `Permission to 2kristalls36-hue/qWDTT-Client.git denied to rfzubkov-bot`.
   Варианты: пользователь даёт PAT с правом записи / добавляет бота в коллабораторы / пуш в форк.

---

## 7. Первый шаг в новом чате

1. `cd D:\dev\qwdtt-obs`, убедиться что на ветке `obs-vkteams-206`.
2. Уточнить у пользователя, что доделываем: подпись новым ключом, GitHub, или новая фича (тогда версия 2.0.9).
3. Любая правка кода → пересборка по разделу 4 → APK в Downloads как `OBS-<версия>.apk`.
