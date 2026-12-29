package main

// 2.2.41: суточные отчёты об ошибках с телефонов. Приём по ключу профиля
// (та же HMAC-проверка, что у статуса), выдача владельцу через admin API.

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	reportMaxBody  = 1 << 20 // форма с кириллицей раздувается в несколько раз
	reportKeep     = 14 * 24 * time.Hour
	reportDirLimit = 50 << 20
	reportReply    = 8 << 20
)

// limitAPIBody: 64 КБ на запрос, для отчёта — 1 МБ. До 2.2.42 общий предел
// обрезал и отчёт, форма не разбиралась, и сервер отвечал 401.
func limitAPIBody(next http.Handler) http.Handler {
	small, big := http.MaxBytesHandler(next, 64<<10), http.MaxBytesHandler(next, reportMaxBody)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/report" {
			big.ServeHTTP(w, r)
			return
		}
		small.ServeHTTP(w, r)
	})
}

func reportsDir() string { return filepath.Join(filepath.Dir(dbFile), "reports") }

func handleAPIReport(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, `{"error":"Method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}
	// Общие 10 с на запрос малы для отчёта по медленной сети.
	rc := http.NewResponseController(w)
	rc.SetReadDeadline(time.Now().Add(time.Minute))
	rc.SetWriteDeadline(time.Now().Add(70 * time.Second))
	if err := r.ParseForm(); err != nil {
		http.Error(w, `{"error":"Bad request"}`, http.StatusBadRequest)
		return
	}
	password, deviceID, valid := authenticateProfileRequest(r, "report")
	if !valid {
		http.Error(w, `{"error":"Unauthorized"}`, http.StatusUnauthorized)
		return
	}
	dbMutex.Lock()
	label := ""
	if e := db.Passwords[password]; e != nil {
		label = e.Label
	}
	dbMutex.Unlock()
	oneLine := strings.NewReplacer("\n", " ", "\r", " ")
	head := "===== " + time.Now().UTC().Format("2006-01-02 15:04 UTC") +
		" · ключ «" + oneLine.Replace(label) + "» · " + oneLine.Replace(r.FormValue("device_name")) +
		" · " + oneLine.Replace(r.FormValue("app_version")) + " =====\n"
	// Имя файла только из хешей: данные клиента в путь не попадают. Один файл в сутки на устройство.
	name := time.Now().UTC().Format("2006-01-02") + "_" + profileKeyID(password)[:8] + "_" + reportDeviceTag(deviceID) + ".txt"
	dir := reportsDir()
	err := os.MkdirAll(dir, 0o700)
	if err == nil {
		err = os.WriteFile(filepath.Join(dir, name), []byte(head+r.FormValue("report")+"\n"), 0o600)
	}
	if err != nil {
		http.Error(w, `{"error":"Internal error"}`, http.StatusInternalServerError)
		return
	}
	pruneReports(dir, time.Now(), reportDirLimit)
	w.Header().Set("Content-Type", "application/json")
	w.Write([]byte(`{"success":true}`))
}

type reportFile struct {
	path string
	size int64
	mod  time.Time
}

// reportFiles — новые первыми.
func reportFiles(dir string) []reportFile {
	entries, _ := os.ReadDir(dir)
	var files []reportFile
	for _, e := range entries {
		if info, err := e.Info(); err == nil && info.Mode().IsRegular() {
			files = append(files, reportFile{filepath.Join(dir, e.Name()), info.Size(), info.ModTime()})
		}
	}
	sort.Slice(files, func(i, j int) bool { return files[i].mod.After(files[j].mod) })
	return files
}

// pruneReports удаляет отчёты старше 14 дней и самые старые сверх общего объёма.
func pruneReports(dir string, now time.Time, limit int64) {
	var total int64
	for _, f := range reportFiles(dir) {
		total += f.size
		if total > limit || now.Sub(f.mod) > reportKeep {
			os.Remove(f.path)
		}
	}
}

func handleAdminReports(w http.ResponseWriter, r *http.Request) {
	if !adminPreamble(w, r, "GET") {
		return
	}
	var out strings.Builder
	out.WriteString(reportsOverview(time.Now()))
	for _, f := range reportFiles(reportsDir()) {
		if out.Len()+int(f.size) > reportReply {
			break
		}
		if data, err := os.ReadFile(f.path); err == nil {
			out.Write(data)
			out.WriteString("\n")
		}
	}
	writeAdminJSON(w, http.StatusOK, map[string]string{"reports": out.String()})
}

const reportSummaryMark = "[СВОДКА] " // пишет приложение, DailyReport.kt

// reportDeviceTag — метка устройства в имени файла отчёта: хеш, не сам id.
func reportDeviceTag(deviceID string) string {
	dev := sha256.Sum256([]byte(deviceID))
	return hex.EncodeToString(dev[:4])
}

type deviceSummary struct {
	text string
	at   int64
	// 2.2.71: последние сбои связи и ошибки из отчёта — причины обрывов в карточке ключа.
	issues []string
}

// reportSection — последние max непустых строк раздела «--- name» отчёта (до следующего «--- »).
func reportSection(lines []string, name string, max int) []string {
	var out []string
	in := false
	for _, l := range lines {
		l = strings.TrimRight(l, "\r")
		if strings.HasPrefix(l, "--- ") {
			in = strings.HasPrefix(l, "--- "+name)
			continue
		}
		if in && strings.TrimSpace(l) != "" && strings.TrimSpace(l) != "нет" {
			if r := []rune(l); len(r) > 180 {
				l = string(r[:180]) + "…"
			}
			out = append(out, l)
		}
	}
	if len(out) > max {
		out = out[len(out)-max:]
	}
	return out
}

var summaryCache struct {
	sync.Mutex
	at  time.Time
	val map[string]deviceSummary
}

// latestSummaries — последняя строка [СВОДКА] каждого устройства (по метке из имени
// файла). Список ключей приложение спрашивает каждые 10 с, поэтому кеш на 30 с.
func latestSummaries() map[string]deviceSummary {
	summaryCache.Lock()
	defer summaryCache.Unlock()
	if summaryCache.val != nil && time.Since(summaryCache.at) < 30*time.Second {
		return summaryCache.val
	}
	out := map[string]deviceSummary{}
	for _, f := range reportFiles(reportsDir()) {
		base := strings.TrimSuffix(filepath.Base(f.path), ".txt")
		tag := base[strings.LastIndexByte(base, '_')+1:]
		if _, seen := out[tag]; seen {
			continue
		}
		data, err := os.ReadFile(f.path)
		if err != nil {
			continue
		}
		lines := strings.Split(string(data), "\n")
		for _, l := range lines {
			if rest, ok := strings.CutPrefix(l, reportSummaryMark); ok {
				issues := append(reportSection(lines, "Сбои связи", 5), reportSection(lines, "Журнал", 3)...)
				out[tag] = deviceSummary{strings.TrimSpace(rest), f.mod.Unix(), issues}
				break
			}
		}
	}
	summaryCache.val, summaryCache.at = out, time.Now()
	return out
}

var reportIncidents = regexp.MustCompile(`сбоев связи: (\d+)`)

func agoText(d time.Duration) string {
	if d < time.Hour {
		return "меньше часа назад"
	}
	if d < 48*time.Hour {
		return fmt.Sprintf("%d ч назад", int(d.Hours()))
	}
	return fmt.Sprintf("%d дн. назад", int(d.Hours()/24))
}

// reportsOverview — начало файла «пользователи»: строка на телефон по его
// последнему отчёту (больше сбоев — выше), ключи без отчётов и отказы сервера.
func reportsOverview(now time.Time) string {
	type row struct {
		text  string
		count int
	}
	var rows []row
	seenDevice, seenKey := map[string]bool{}, map[string]bool{}
	for _, f := range reportFiles(reportsDir()) {
		parts := strings.SplitN(strings.TrimSuffix(filepath.Base(f.path), ".txt"), "_", 2)
		if len(parts) != 2 || seenDevice[parts[1]] {
			continue
		}
		data, err := os.ReadFile(f.path)
		if err != nil {
			continue
		}
		seenDevice[parts[1]] = true
		seenKey[strings.SplitN(parts[1], "_", 2)[0]] = true
		lines := strings.Split(string(data), "\n")
		r := row{text: strings.Trim(lines[0], "= ") + " (" + agoText(now.Sub(f.mod)) + ")\n"}
		summary := "сводки нет: на телефоне старая версия приложения"
		for _, l := range lines[1:] {
			if rest, ok := strings.CutPrefix(l, reportSummaryMark); ok {
				summary = rest
				if m := reportIncidents.FindStringSubmatch(l); m != nil {
					r.count, _ = strconv.Atoi(m[1])
				}
				break
			}
		}
		r.text += "    " + summary + "\n"
		rows = append(rows, r)
	}
	sort.SliceStable(rows, func(i, j int) bool { return rows[i].count > rows[j].count })

	var out strings.Builder
	out.WriteString("===== Сводка по пользователям =====\n")
	for _, r := range rows {
		out.WriteString(r.text)
	}
	var silent []string
	dbMutex.Lock()
	for password, e := range db.Passwords {
		if e == nil || seenKey[profileKeyID(password)[:8]] {
			continue
		}
		var last int64
		for _, id := range append([]string{e.DeviceID}, e.DeviceIDs...) {
			last = max(last, getDeviceInfo(id).LastSeen)
		}
		line := "ключ «" + cleanDeviceText(e.Label, 60) + "» · отчётов нет"
		if isPasswordExpired(e) {
			line += " · срок закончился"
		}
		if last > 0 {
			line += " · был на связи " + agoText(now.Sub(time.Unix(last, 0)))
		} else {
			line += " · не подключался"
		}
		silent = append(silent, line+"\n")
	}
	dbMutex.Unlock()
	sort.Strings(silent)
	out.WriteString(strings.Join(silent, ""))
	if lines := staleAppLines(now); len(lines) > 0 {
		out.WriteString("\n===== Не обновляются =====\n")
		out.WriteString(strings.Join(lines, ""))
	}

	out.WriteString("\n===== Отказы сервера =====\n")
	if data, err := os.ReadFile(rejectsFile()); err == nil && len(data) > 0 {
		out.Write(data)
	} else {
		out.WriteString("нет\n")
	}
	out.WriteString("\n")
	return out.String()
}
