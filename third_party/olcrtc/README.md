# olcRTC для канала «МТС Линк»

Источник: https://github.com/ghostlane-project/olcrtc (Apache-2.0), коммит a2131d9.
Правка `obs-allow-target.patch`: сервер пускает ровно один адрес из `OLCRTC_ALLOW_TARGET` (мост OBS-сервера).

    git apply obs-allow-target.patch
    go build ./cmd/olcrtc
