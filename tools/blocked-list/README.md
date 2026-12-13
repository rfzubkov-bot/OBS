# Список заблокированного для режима «Через туннель только заблокированное»

Источник: Re:filter (https://github.com/1andrevich/Re-filter-lists), лицензия MIT.
Файлы: `ipsum.lst`, `community_ips.lst`, `discord_ips.lst`.

Сборка `app/src/main/assets/blocked_ipv4.txt` (≈3200 сетей вместо ~30 000 адресов, иначе
Android не примет столько маршрутов): адреса сводятся к /24, затем соседние сети
объединяются вверх до /16, если в родительской сети их хотя бы две.

```
python tools/blocked-list/aggregate.py 2 ipsum.lst community_ips.lst discord_ips.lst > body.txt
```

Обновлять вместе с выпуском приложения (раз в 1–2 месяца).
