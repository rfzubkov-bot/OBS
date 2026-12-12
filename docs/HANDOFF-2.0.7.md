# Промт для передачи в другой чат — OBS 2.0.7

Скопируй весь текст ниже в новый чат.

---

Продолжаем работу над Android-приложением **OBS** — это VPN, форк WDTT, туннель
идёт через TURN-релеи звонков VK. Ниже контекст того, что уже сделано. Сначала
изучи код, потом делай задачу.

## Где что лежит
- Репозиторий: `C:\dev\qwdtt-obs` (git).
- **Текущая ветка: `obs-vkteams-206`**, HEAD `6f9e341` = версия **2.0.7**.
  Ветка создана от `obs-deploy` (93abae8 = 1.8.6), НЕ от main. Коммит `6f9e341`
  ещё НЕ запушен (пуш — по слову пользователя).
- `app/src/main/java/com/wdtt/client/` — Kotlin-код: Compose UI, tunnel, lite,
  servers, profiles, vk, vkauth, settings.
- `go_client/` — Go-клиент туннеля, собирается в
  `app/src/main/jniLibs/arm64-v8a/libclient.so` (в git игнорируется).
- `server/` — Go-сервер, ставится на VPS по SSH из приложения, уходит в
  `app/src/main/assets/server`.
- `version.txt` — версия (versionName). versionCode = минуты с 2020,
  считается автоматически.
- Репо проиндексирован CodeGraph (`.codegraph/`) — для поиска по коду. MCP-тул
  `codegraph_explore` может быть недоступен; shell всегда работает:
  `codegraph explore "<симво­лы или вопрос>"` (бинарь:
  `C:\Users\User\AppData\Roaming\npm\codegraph`).

## Правило версий
Каждая новая версия — на единицу больше: после 2.0.7 идёт 2.0.8, затем 2.0.9…
Меняется в `version.txt`, плюс создаётся `docs/releases/v<версия>.md` (его читает
задача `copyWhatsNew`, иначе в приложении пусто в «Что нового»). Никогда не
понижать и не переиспользовать версию (ломает проверку обновлений в приложении).

## Сборка (Windows, Git Bash). Тулчейн на месте, проверен.
1) **Go-клиент** (из `go_client`):
```
PATH=/c/dev/tools/go/bin:$PATH \
CC=/c/dev/tools/ndk-unz/android-ndk-r27c/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android21-clang.cmd \
GOOS=android GOARCH=arm64 CGO_ENABLED=1 GOFLAGS=-mod=mod \
go build -trimpath -ldflags="-s -w -checklinkname=0" -o ../app/src/main/jniLibs/arm64-v8a/libclient.so .
```
2) **APK** (из корня; Go должен быть в PATH — задача `buildServerAsset` собирает `server/`):
```
export JAVA_HOME='C:\dev\tools\jdk17' \
PATH=/c/dev/tools/go/bin:/c/dev/tools/jdk17/bin:$PATH \
GRADLE_USER_HOME='C:\dev\tools\gradle-home' \
ANDROID_NDK_HOME='C:/dev/tools/ndk-unz/android-ndk-r27c' \
&& /c/dev/tools/gradle-9.1.0/bin/gradle --no-daemon -PtargetAbis=arm64-v8a :app:assembleRelease
```
3) Скопировать `app/build/outputs/apk/release/app-arm64-v8a-release.apk` в
   `C:\Users\User\Downloads\OBS-<версия>.apk`.
4) Коммит: `git -c user.name="OBS" -c user.email="obs@localhost" commit`,
   сообщение вида «2.0.x: что сделано».
- Версии: Go 1.26.11, NDK r27c (27.2.12479018), JDK 17, Gradle 9.1.0,
  SDK в `C:/dev/tools/sdk` (local.properties: `sdk.dir=C:/dev/tools/sdk`).
- Python-скрипты и heredoc ломают обратные слэши — правки файлов делай через
  Edit/Write.
- `build-go-lib.sh` уже пропатчен под Windows (определяет HOST_TAG по `uname`).

## Что уже сделано (ветка obs-vkteams-206)

### 1. VK Teams как основной способ подключения (коммит 6f9e341)
С 02.12.2026 VK закрыл анонимный вход в обычные звонки (error 960/9005). Решение:
подключаться через **VK Teams** — движок сам регистрирует гостя VK Teams и создаёт
свой звонок в OK Calls, берёт оттуда TURN-креды. Ни аккаунт VK, ни ссылка на
звонок не нужны.

- `go_client/creds_teams.go` (новый) — источник TURN-кредов для режима `teams`
  под сигнатуру ядра 1.8.6 `fetchVkCreds(ctx, link, streamID) → (user, pass,
  []addrs, error)`. Цепочка mint: гость → сессия → токен звонков → анонимный вход
  в OK Calls → свой звонок (`vchat.startConversation`), из ответа берётся
  `turn_server`. Свой кэш кредов (`teamsCacheGet/Put` по link-ключу группы),
  потому что внешний кэш 1.8.6 обновляет TURN каждые ~9 мин, а креды Teams живут
  ~8 ч — иначе гость регистрировался бы каждые 9 мин (риск rate-limit). Креды
  используют tls-client (Chrome_146 fingerprint), fhttp, uuid — всё уже в go.mod.
- `go_client/creds.go` — в `fetchVkCreds` добавлена ветка `teams` → `fetchTeamsVkCreds`.
- `go_client/vk_account.go` — `setVkAuthMode` теперь принимает `teams` (раньше
  схлопывал всё не-anonymous в account).
- `go_client/main.go` — в режиме teams при пустом `-vk` подставляется плейсхолдер
  `vkteams` (хеш лишь различает группы потоков).
- Kotlin:
  - `settings/SettingsStore.kt` — константы `VK_AUTH_TEAMS/ACCOUNT/ANONYMOUS`,
    `normalizeVkAuthMode()` (по умолчанию teams), `vkAuthMode` flow и
    `saveVkAuthMode` через нормализацию.
  - `tunnel/TunnelManager.kt` — `TunnelParams.vkAuthMode` по умолчанию teams;
    `-vk-auth <mode>` нормализованный; teams идёт ГРУППОВОЙ логикой потоков (как
    anonymous), а НЕ лимитом аккаунта в 4 потока (accountMode теперь только для
    настоящего account); account-авторизация через WebView только для account;
    обработчик `VK_TEAMS_UNAVAILABLE` → `handleTeamsUnavailable()` (вход в VK есть
    → переключение на account + рестарт; нет → понятная ошибка); флаг
    `teamsUnavailableHandled` сбрасывается при старте.
  - `ui/home/SettingsScreen.kt` — пикер «Способ подключения: VK Teams / Аккаунт VK»
    (анонимный режим и ссылки на звонок убраны из UI).

### 2. Клиенты без хеша звонка (тот же коммит)
В режиме VK Teams звонок не нужен, поэтому клиента/ключ можно создавать без хеша.
- `server/admin_api.go` — `vk_hash` при создании ключа больше НЕ обязателен
  (убран ответ `vk_hash is required` / HTTP 400); пустой → плейсхолдер `vkteams`,
  чтобы раздаваемые ссылки `wdtt://…:hash` оставались валидными.
- `servers/ServerActions.kt` — `createClient` больше не требует звонка
  (убран `Сначала добавьте звонок VK`).
- `servers/AdminApi.kt` — `createKey` шлёт `vkteams` при пустом хеше (совместимо
  и со старым сервером, где vk_hash обязателен).
- `tunnel/TunnelManager.kt` — в режиме teams без хеша подставляет `vkteams`
  вместо ошибки «Хеш не указан».
- `lite/TunnelActions.kt` — в режиме teams `prepareActive` не создаёт ссылку и
  не возвращает `NoCallLink` при пустом хеше (обе ветки — прямая и мост VLESS↔WDTT).
- `ui/server/ServerScreen.kt` — подсказка «звонок VK не нужен».

## Проверено на устройстве (vivo, Android 17) по журналам OBS-log-*.txt
- VK Teams подключается: `VK auth mode: teams`, `[VK Teams] Креды получены … живут
  ещё 7h49m`, кэш переиспользуется (`Переиспользую креды`), 9–20 воркеров READY,
  трафик идёт. Деплой сервера 2.0.7 проходит (`WDTT_DEPLOY_OK`).
- Переключение на `account` работает.
- **Известное ограничение (не баг кода):** при запуске со 162 потоками один
  звонок VK Teams упирается в `error 486: Allocation Quota Reached` (VK ограничивает
  TURN-слоты на звонок). На 9–18 потоках всё работает. Если нужно больше потоков —
  надо раскладывать их по нескольким звонкам Teams (сейчас на группу создаётся один
  звонок; можно увеличить число групп/звонков в `teamsWorkerPlan`-логике, которой в
  порте 1.8.6 нет — группировкой занимается ядро через `streamsPerCache`).

## Сохранённые фишки базы 1.8.x (ВАЖНО — не потерять при правках)
Деплой сервера по SSH; ключи и подписки VLESS/VMess/Trojan/Shadowsocks через
Xray-core + tun2socks; мост VLESS↔WDTT; режим «Авто» в профилях; пинг и сортировка
профилей; пауза на слабой сети (EDGE/2G); перенос сервера без смены клиентов;
маскировка под аудио/видеозвонок; WARP health-check с откатом. Всё это есть в
ветке — она от чистого 1.8.6. НЕ делать полный merge main (он тянет редизайн
1.4.0 ценой потери деплоя и этих фишек — так уже ошибались, откатывали).

## Сервер
- VPS Ubuntu 26.04, домен `<имя>.duckdns.org`, инстанс «obs» на портах 57000+
  (основной сервер — 56000). Лог сервера: `journalctl -u wdtt -f` (или `-u obs-wdtt`).
- Серверная правка (vk_hash необязателен) вступит в силу только после
  ПЕРЕУСТАНОВКИ сервера из APK 2.0.7+ (несёт новый `assets/server`). Приложение и
  так шлёт плейсхолдер, так что клиентов без хеша можно создавать и на старом сервере.

## Стиль работы
- Общаемся по-русски. Пользователь присылает логи `OBS-log-*.txt` из
  `Downloads\Telegram Desktop`.
- Готовый APK всегда кладём в `Downloads` как `OBS-<версия>.apk`.
- Секреты (пароли, PrivateKey, тексты подписок, токены) не коммитить и не выводить.
- Коммит — по слову пользователя; пуш в GitHub — тоже (внешнее действие).

## Что делать дальше
<здесь напиши свою задачу>
