package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"text/tabwriter"
	"time"

	_ "time/tzdata"

	ts "wg-turn-client/trafficstats"
)

// Консоль владельца (2.2.18):
//
//	wdtt-server stats                    текущие периоды всех ключей, все способы
//	wdtt-server stats YYYY-MM            календарный месяц (не зависит от сбросов)
//	wdtt-server stats months             месяцы в архиве
//	wdtt-server stats history            закрытые периоды
//	wdtt-server stats reset <ключ>|all   сбросить вручную (новый период, старый — в архив)
//	wdtt-server stats-rules auto-reset on|off   автосброс 1-го числа для всех
//	wdtt-server stats-rules show         основной способ, пояс, диапазоны, списки
//	wdtt-server stats-rules mode ip|domain|combined
//	wdtt-server stats-rules tz Europe/Moscow
//	wdtt-server stats-rules add-ru домен…  / add-foreign домен… / del домен…
//	wdtt-server stats-rules update-ripe  обновить диапазоны РФ сейчас
//
// Флаг -config-dir (по умолчанию /etc/wdtt, у obs-server — /etc/obs).
// Изменения правил сервер подхватывает за минуту, без перезапуска.

func defaultStatsConfigDir() string {
	if strings.HasPrefix(filepath.Base(os.Args[0]), "obs") {
		return "/etc/obs"
	}
	return "/etc/wdtt"
}

func runStatsCLI(cmd string, args []string) int {
	fs := flag.NewFlagSet(cmd, flag.ContinueOnError)
	dir := fs.String("config-dir", defaultStatsConfigDir(), "директория конфигурации сервера")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	store, err := ts.OpenStore(statsDBPath(*dir))
	if err != nil {
		fmt.Fprintf(os.Stderr, "База статистики не открылась: %v\n", err)
		return 1
	}
	defer store.Close()
	rest := fs.Args()
	if cmd == "stats" {
		return statsTable(store, rest)
	}
	return statsRules(store, rest)
}

func gb(b uint64) string {
	return strings.Replace(fmt.Sprintf("%.2f ГБ", float64(b)/(1<<30)), ".", ",", 1)
}

func pct(part, total uint64) string {
	if total == 0 {
		return "—"
	}
	return fmt.Sprintf("%d%%", (part*100+total/2)/total)
}

func statsTable(store *ts.Store, args []string) int {
	rules, err := store.LoadRules()
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		return 1
	}
	if len(args) > 0 && args[0] == "months" {
		months, _ := store.Months()
		for _, m := range months {
			fmt.Println(m)
		}
		return 0
	}
	if len(args) > 0 && args[0] == "reset" {
		if len(args) < 2 {
			fmt.Fprintln(os.Stderr, "stats reset <ключ>|all")
			return 2
		}
		target := args[1]
		if target == "all" {
			target = ""
		}
		n, err := store.Reset(target, time.Now(), ts.ResetManual)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		fmt.Printf("Новый период начат у %d ключей. Прошлый — в архиве (stats history).\n", n)
		return 0
	}
	var list []ts.ConfigMonth
	var title string
	switch {
	case len(args) == 0:
		cur, err := store.CurrentPeriods()
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		for _, p := range cur {
			list = append(list, ts.ConfigMonth{Config: p.Config, Label: p.Label + " с " + time.Unix(p.Start, 0).In(rules.Loc).Format("02.01 15:04"), Methods: p.Methods, Updated: p.Updated})
		}
		auto := "выключен"
		if store.AutoReset() {
			auto = "1-го числа"
		}
		title = "текущие периоды, автосброс " + auto
	case args[0] == "history":
		hist, err := store.History("", 100)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		for _, p := range hist {
			list = append(list, ts.ConfigMonth{Config: p.Config, Label: fmt.Sprintf("%s %s–%s", p.Label,
				time.Unix(p.Start, 0).In(rules.Loc).Format("02.01.06"), time.Unix(p.End, 0).In(rules.Loc).Format("02.01.06 15:04")),
				Methods: p.Methods, Updated: p.Updated})
		}
		title = "закрытые периоды"
	default:
		if !monthRe.MatchString(args[0]) {
			fmt.Fprintln(os.Stderr, "Месяц в виде ГГГГ-ММ, например 2026-12")
			return 2
		}
		var err error
		if list, err = store.Month(args[0]); err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		title = "календарный месяц " + args[0]
	}
	fmt.Printf("Мобильный интернет через VPN: %s (пояс %s). Основной способ: %s.\n\n", title, rules.Loc, rules.Primary)
	if len(list) == 0 {
		fmt.Println("Данных нет.")
		return 0
	}
	w := tabwriter.NewWriter(os.Stdout, 2, 4, 2, ' ', 0)
	fmt.Fprintln(w, "Ключ\tСпособ\tВсего\tРоссия\t\t↓\t↑\tЗарубеж\t\t↓\t↑\tОбновлено\t")
	for _, cm := range list {
		name := cm.Label
		if name == "" {
			name = cm.Config
		}
		for i, m := range ts.Methods {
			s := cm.Methods[m]
			label, upd := "", ""
			if i == 0 {
				label = name
				if cm.Updated > 0 {
					upd = time.Unix(cm.Updated, 0).In(rules.Loc).Format("02.01 15:04")
				}
			}
			mark := ""
			if m == rules.Primary {
				mark = " *"
			}
			fmt.Fprintf(w, "%s\t%s%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t\n", label, m, mark, gb(s.Total()),
				gb(s.Russia()), pct(s.Russia(), s.Total()), gb(s.RussiaIn), gb(s.RussiaOut),
				gb(s.Foreign()), pct(s.Foreign(), s.Total()), gb(s.ForeignIn), gb(s.ForeignOut), upd)
		}
	}
	w.Flush()
	fmt.Println("\n* — основной способ (его видят клиенты в приложении). ↓ — скачано клиентом, ↑ — отдано.")
	return 0
}

func statsRules(store *ts.Store, args []string) int {
	if len(args) == 0 {
		args = []string{"show"}
	}
	done := func(err error) int {
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		fmt.Println("Готово. Сервер применит изменения в течение минуты.")
		return 0
	}
	switch args[0] {
	case "show", "list":
		r, err := store.LoadRules()
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		at, _ := store.Setting(ts.SettingRIPEAt)
		sec, _ := strconv.ParseInt(at, 10, 64)
		when := "ещё не загружались"
		if sec > 0 {
			when = time.Unix(sec, 0).In(r.Loc).Format("02.01.2006 15:04")
		}
		ru, foreign, _ := store.Domains()
		fmt.Printf("Основной способ: %s (ip — по IP, domain — по домену, combined — комбинированный)\n", r.Primary)
		fmt.Printf("Часовой пояс месяца: %s\n", r.Loc)
		fmt.Printf("Диапазоны РФ (RIPE): %d, обновлены %s\n", store.RUNetCount(), when)
		fmt.Printf("Российские домены (%d): %s\n", len(ru), strings.Join(ru, ", "))
		fmt.Printf("Зарубежные домены (%d): %s\n", len(foreign), strings.Join(foreign, ", "))
		fmt.Println("Зоны .ru, .su, .рф — Россия без списка; иные зоны — зарубеж.")
		if store.AutoReset() {
			fmt.Println("Автосброс: 1-го числа в 00:00 у всех ключей.")
		} else {
			fmt.Println("Автосброс: выключен (только вручную: stats reset).")
		}
		return 0
	case "mode":
		if len(args) < 2 {
			fmt.Fprintln(os.Stderr, "mode ip|domain|combined")
			return 2
		}
		m, ok := ts.ParseMethod(args[1])
		if !ok {
			fmt.Fprintln(os.Stderr, "Способ: ip, domain или combined")
			return 2
		}
		return done(store.SetSetting(ts.SettingPrimary, m.String()))
	case "tz":
		if len(args) < 2 {
			fmt.Fprintln(os.Stderr, "tz Europe/Moscow")
			return 2
		}
		if _, err := time.LoadLocation(args[1]); err != nil {
			fmt.Fprintf(os.Stderr, "Неизвестный пояс %q\n", args[1])
			return 2
		}
		return done(store.SetSetting(ts.SettingTimezone, args[1]))
	case "add-ru", "add-foreign":
		c := ts.Russia
		if args[0] == "add-foreign" {
			c = ts.Foreign
		}
		for _, d := range args[1:] {
			if err := store.SetDomain(d, c); err != nil {
				fmt.Fprintf(os.Stderr, "%s: %v\n", d, err)
				return 1
			}
		}
		return done(nil)
	case "del":
		for _, d := range args[1:] {
			if ok, err := store.DeleteDomain(d); err != nil {
				return done(err)
			} else if !ok {
				fmt.Printf("%s: в списках нет\n", d)
			}
		}
		return done(nil)
	case "auto-reset":
		if len(args) < 2 || (args[1] != "on" && args[1] != "off") {
			fmt.Fprintln(os.Stderr, "auto-reset on|off")
			return 2
		}
		return done(store.SetAutoReset(args[1] == "on"))
	case "update-ripe":
		n, err := updateRussianNets(context.Background(), store)
		if err != nil {
			return done(err)
		}
		fmt.Printf("Диапазонов РФ: %d\n", n)
		return done(nil)
	}
	fmt.Fprintln(os.Stderr, "Команды: show, mode, tz, add-ru, add-foreign, del, auto-reset, update-ripe")
	return 2
}
