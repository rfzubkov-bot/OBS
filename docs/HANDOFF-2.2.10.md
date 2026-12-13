# OBS 2.2.10 — записка для продолжения в новом чате

Скажи новому чату: «Прочитай D:\dev\qwdtt-obs\docs\HANDOFF-2.2.10.md и docs\PLAN-obryvy.md и продолжай».
Здесь всё, что нужно: что за проект, правила, как собирать, что сделано и что осталось.

---

## 1. Проект

- **OBS** — Android-VPN, форк WDTT/qWDTT. Трафик идёт поверх TURN-релеев звонков VK (VK Teams-гость, без аккаунта).
- Репозиторий `D:\dev\qwdtt-obs`, ветка **`obs-vkteams-206`**. Последний коммит — 2.2.10 (`70ff017`).
  - Приложение: Kotlin + Compose, пакет `net.qwdttclient.app`, метка «OBS» (`app/`).
  - Go-клиент: `go_client/` → `app/src/main/jniLibs/arm64-v8a/libclient.so`.
  - Go-сервер: `server/` → кладётся в `app/src/main/assets/server` при сборке; на VPS обновляется из приложения.
- Серверы пользователя: «Нидерланды», «Финляндия» и др. Журналы сервера приходят файлами `OBS-server-<имя>-<дата>.txt`.
- Журналы телефона приходят из Telegram: `C:\Users\User\Downloads\Telegram Desktop\OBS-log-*.txt`, `OBS-energy-*.csv`. Время в журнале телефона — местное (UTC+6), на сервере — UTC.
- Основной режим — **rawtun** (без WireGuard): сервер слушает raw-порт 56003, принимает поток с любого адреса.

## 2. Правила пользователя (обязательно)

- Общаться **по-русски**.
- **Секреты** (пароли, PrivateKey, тексты подписок, пароли keystore) **не коммитить и не выводить в чат**. Подпись — через `local.properties` (KEYSTORE_FILE, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD), его не читать вслух и не коммитить.
- **Готовый APK** — всегда в `C:\Users\User\Downloads\OBS-<версия>.apk`.
- **Версия растёт на единицу** с каждым релизом: следующая — **2.2.11**. Версия в `version.txt`, заметки — `docs/releases/v<версия>.md`.
- Коммитить разрешено («делай, пока не отменю»): `git -c user.name="OBS" -c user.email="obs@localhost" commit`. Не пушить без просьбы.
- В план (`docs/PLAN-obryvy.md`) добавлять **только то, что пользователь выбрал** (на «всё в план» он потом уточнил «только то, что предлагал»).
- Перед большой работой показать план и дождаться «делай».

## 3. Сборка и проверка

Инструменты: Go `D:\dev\tools\go\bin`, GOPATH `D:\dev\gopath`, GOCACHE `D:\dev\gocache`, JDK17 `D:\dev\tools\jdk17`,
Gradle `D:\dev\tools\gradle-9.1.0*\bin`, `GRADLE_USER_HOME=D:\dev\tools\gradle-home`, NDK `D:\dev\tools\ndk-unz\android-ndk-r27c`.
Go должен быть в PATH и для gradle (задача `buildServerAsset` собирает сервер).

```bash
# .so (из go_client)
export PATH=/d/dev/tools/go/bin:$PATH GOPATH=D:/dev/gopath GOCACHE=D:/dev/gocache
CC=/d/dev/tools/ndk-unz/android-ndk-r27c/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android21-clang.cmd \
GOOS=android GOARCH=arm64 CGO_ENABLED=1 go build -trimpath -ldflags="-s -w -checklinkname=0" \
  -o ../app/src/main/jniLibs/arm64-v8a/libclient.so .
# go vet для android — те же переменные + go vet .

# сервер (тесты здесь не запускаются — только vet и компиляция тестов)
cd server; GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go vet . && GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go test -c -o /dev/null .

# APK + юнит-тесты приложения (из корня)
export JAVA_HOME=D:/dev/tools/jdk17 GRADLE_USER_HOME=D:/dev/tools/gradle-home PATH=<gradle>/bin:$PATH
gradle --no-daemon -q -PtargetAbis=arm64-v8a :app:testDebugUnitTest --tests 'com.wdtt.client.lite.*' \
  --tests 'com.wdtt.client.tunnel.AlwaysOnVpnTest' :app:assembleRelease
# проверка: aapt dump badging (find /d/dev/tools -name aapt.exe), затем
cp app/build/outputs/apk/release/app-arm64-v8a-release.apk /c/Users/User/Downloads/OBS-<версия>.apk
```

- **Полные тесты Go-клиента на Windows:** обычный `go test` падает на `listen.go`. Нужна отдельная папка: скопировать `go_client/*.go`, удалить `listen.go` и `tun_fd.go`, добавить заглушку `stub_win.go` (копия лежит в `docs/win-test/stub_win.go.txt` — переименовать в `.go`), затем `go vet .` и `go test -count=1 .` (~2 мин). Папку делать вне репозитория (например, во временной).
- Многие файлы с CRLF: правки делать с сохранением CRLF (python: заменить `\r\n`→`\n`, править, вернуть).
- `gofmt -l` показывает CRLF-файлы — это не ошибка.

## 4. Что сделано в этой серии (12.12)

- **2.2.7** — «Ускорять видео»: в rawtun QUIC (UDP 443) отклоняется ICMP «порт недоступен» (`go_client/quic_block.go`), приложения идут по TCP через «разрыв TCP» на сервере. Переключатель на вкладке «Обход», env `OBS_BLOCK_QUIC=1`.
- **2.2.8** — при белых списках Android не подтверждает сеть (проверка идёт в Google): VPN теперь возобновляется после паузы, если сеть есть, но не подтверждена за 10 с (`TunnelService.awaitUsableNetwork`). Сообщение о заморозке пишет, менялось ли состояние экрана.
- **2.2.9** — **прямой маршрут** (`go_client/direct_route.go`): 4 прямых потока (#901–#904) к серверу по UDP без VK, тот же RTP-obfs AEAD. Потоки VK в запасе (только keepalive с меткой 0xFE, сервер не шлёт по ним данные). Прямой путь замолк на 2,5 с — трафик в VK; возврат через 30 с / 2 / 5 / 10 мин. Сервер (`server/raw.go`) не шлёт в поток, по которому клиент молчит дольше 8 с при живых других. Переключатель «Напрямую, когда можно» (env `OBS_DIRECT_ROUTE=1`, по умолчанию вкл).
- **2.2.10** — по журналу vivo V2419A 12.12: на домашнем Wi‑Fi прямой путь 640–860 мс против 130 мс через VK, сторис в Instagram тормозили. Теперь маршрут выбирается **по пингу** (минимум за 20 с медианы потоков): на прямой — если не хуже VK + 60 мс; обратно на VK — если хуже VK на 150 мс 10 с подряд и прямой качает меньше 4 Мбит/с. Сервер: проверка WARP раз в 10 с вместо 30 (WARP 12.12 в 06:26–06:27 UTC минуту не пропускал трафик).

## 5. Что проверить у пользователя (ещё не проверено на телефоне)

- 2.2.10 поставлен? Сервер обновлён из приложения (иначе нет пропуска замолкших потоков и быстрой проверки WARP)?
- На домашнем Wi‑Fi в журнале должно быть «[МАРШРУТ] … через VK …» и сторис без тормозов; на мобильной сети — «Напрямую до сервера (…, пинг …, через VK …)».
- При включении белых списков: строка «Через VK: прямой путь до сервера не отвечает 2.5 с» и сколько секунд стоял трафик.
- На vivo V2509A были два принудительных закрытия OBS подряд (23:54) — спрашивал, не вручную ли.

## 6. Что осталось в плане (`docs/PLAN-obryvy.md`, раздел «Отложено и новые идеи (12.12)»)

- **Режим «через туннель только заблокированное»** (идея из ghostlane): списки Re:filter, addRoute на диапазоны, только без белых списков.
- **Запасной канал через Яндекс Телемост** (из olcrtc): сначала пробный замер TURN Яндекса.
- **Запасной канал через DNS-туннель** (DNSTT / Slipstream) — отдельная большая версия.
- **Очередь отдачи** — отложено пользователем: ограничить очередь потока ~150–200 мс, чтобы отдача не душила скачивание.

## 7. Полезное о коде

- Распределение пакетов: `go_client/dispatcher.go` (WorkerSlot: `Direct`, `Standby`, `kick`; списки `vkSlots`/`directSlots`, `rebuildLocked`).
- Живость потоков и карантин: `go_client/liveness.go` (keepalive 5 с при вкл. экране, 20 с при выкл.; `rttUs` — последний пинг потока).
- Сессия потока: `go_client/session.go` (`RunSession`, `openTURNRelay`; при `tp.Direct` TURN не используется).
- Сервер: `server/raw.go` (`pickDownlinkConn`, `freshestTwo`, `downlinkUsable`), `server/warp_health.go`.
- Белые списки: `WhitelistProbe` (приложение) — только журнал, AutoSwitch и энергостатистика; маршрут не меняет.

## 8. После 2.2.10 (12.12, конец чата)

- **Публикация на GitHub:** remote `origin` = https://github.com/rfzubkov-bot/OBS.git, старый — `old`. Ветка `public` — один коммит без истории (код 2.2.10, адреса серверов в тестах заменены на примерные, секретов нет). Отправляет пользователь сам: `git push -u origin public:main`. Агент не пушит. Рабочая ветка `obs-vkteams-206` остаётся локальной (в истории есть старые адреса серверов — её не публиковать).
- **Telegram-бот выдачи ключей** уже есть на сервере (`server/database_bot.go`: `/new`, `/list`, `/diag`; ссылка `qwdtt://config?…` из `server/bot_links.go`). Включается флагами `-admin <ID> -bot-token-file /etc/wdtt/bot.token`. Установщик из приложения (`SshDeployer.kt:175`) передаёт пустой токен — бот выключен, ручная настройка стирается при обновлении сервера. Добавить поля «Токен бота»/«Telegram ID» в установку — пользователь сказал «пока не надо».
- Документ для друга: `docs/OBS-фишки.md`.
