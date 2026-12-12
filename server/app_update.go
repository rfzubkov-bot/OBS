package main

import (
	"net/http"
	"os"
	"path/filepath"
	"time"
)

// Раздача обновлений приложения OBS с собственного сервера: владелец при
// «Обновить сервер» кладёт сюда свой APK, приложения клиентов проверяют
// версию и скачивают его по кнопке. Файлы: <config-dir>/app/obs.json,
// obs.apk, SHA256SUMS.txt.

func appUpdateDir() string { return filepath.Join(filepath.Dir(dbFile), "app") }

func registerAppUpdateRoutes(mux *http.ServeMux) {
	serve := func(name, contentType string, long bool) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodGet && r.Method != http.MethodHead {
				http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
				return
			}
			path := filepath.Join(appUpdateDir(), name)
			if _, err := os.Stat(path); err != nil {
				http.NotFound(w, r)
				return
			}
			if long {
				// APK около 20 МБ: на медленной мобильной сети 10 секунд по умолчанию мало.
				rc := http.NewResponseController(w)
				_ = rc.SetWriteDeadline(time.Now().Add(15 * time.Minute))
			}
			w.Header().Set("Content-Type", contentType)
			w.Header().Set("Cache-Control", "no-store")
			http.ServeFile(w, r, path)
		}
	}
	mux.HandleFunc("/obs/version", serve("obs.json", "application/json", false))
	mux.HandleFunc("/obs/obs.apk", serve("obs.apk", "application/vnd.android.package-archive", true))
	mux.HandleFunc("/obs/SHA256SUMS.txt", serve("SHA256SUMS.txt", "text/plain; charset=utf-8", false))
}
