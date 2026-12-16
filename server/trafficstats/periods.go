package trafficstats

import (
	"database/sql"
	"sort"
	"strings"
	"time"
)

// Периоды учёта (2.2.19): у каждого ключа свой текущий период. Сбрасывается
// вручную (один ключ или все) или 1-го числа в 00:00, если включён автосброс.
// Закрытые периоды остаются в архиве. Помесячная таблица traffic не зависит от
// сбросов — это календарный архив.

const periodsSchema = `
CREATE TABLE IF NOT EXISTS periods(
	config TEXT NOT NULL, start INTEGER NOT NULL, end INTEGER, reason TEXT NOT NULL DEFAULT '',
	PRIMARY KEY(config, start));
CREATE TABLE IF NOT EXISTS counters(
	config TEXT NOT NULL, start INTEGER NOT NULL, method TEXT NOT NULL, category TEXT NOT NULL,
	bytes_in INTEGER NOT NULL DEFAULT 0, bytes_out INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL,
	PRIMARY KEY(config, start, method, category));
`

// SettingAutoReset — «1»: периоды всех ключей начинаются заново 1-го числа.
const SettingAutoReset = "auto_reset"

// Причины начала нового периода.
const (
	ResetManual = "manual"
	ResetMonth  = "month"
)

// ConfigPeriod — период одного ключа со всеми способами.
type ConfigPeriod struct {
	Config  string
	Label   string
	Start   int64
	End     int64 // 0 — текущий
	Reason  string
	Methods [3]Split
	Updated int64
}

// AutoReset — включён ли автосброс (по умолчанию да).
func (s *Store) AutoReset() bool {
	v, _ := s.Setting(SettingAutoReset)
	return v != "0"
}

// SetAutoReset включает или выключает автосброс.
func (s *Store) SetAutoReset(on bool) error {
	v := "0"
	if on {
		v = "1"
	}
	return s.SetSetting(SettingAutoReset, v)
}

func (s *Store) location() *time.Location {
	tz, _ := s.Setting(SettingTimezone)
	return LoadLocation(tz)
}

// MonthStart — 00:00 1-го числа месяца момента t в поясе loc.
func MonthStart(t time.Time, loc *time.Location) time.Time {
	if loc == nil {
		loc = time.UTC
	}
	l := t.In(loc)
	return time.Date(l.Year(), l.Month(), 1, 0, 0, 0, 0, loc)
}

// openPeriod — начало текущего периода ключа; нет — открывает. Самый первый
// период ключа начинается с 1-го числа текущего месяца и забирает уже
// посчитанное за месяц (переход с 2.2.18).
func openPeriod(tx *sql.Tx, config string, at time.Time, loc *time.Location) (int64, error) {
	var start int64
	err := tx.QueryRow(`SELECT start FROM periods WHERE config = ? AND end IS NULL`, config).Scan(&start)
	if err == nil {
		return start, nil
	}
	if err != sql.ErrNoRows {
		return 0, err
	}
	var any int
	_ = tx.QueryRow(`SELECT COUNT(*) FROM periods WHERE config = ?`, config).Scan(&any)
	start = at.Unix()
	if any == 0 {
		start = MonthStart(at, loc).Unix()
	}
	if _, err := tx.Exec(`INSERT INTO periods(config, start) VALUES(?, ?)`, config, start); err != nil {
		return 0, err
	}
	if any == 0 {
		if _, err := tx.Exec(`INSERT OR IGNORE INTO counters(config, start, method, category, bytes_in, bytes_out, updated)
			SELECT config, ?, method, category, bytes_in, bytes_out, updated FROM traffic WHERE config = ? AND month = ?`,
			start, config, MonthKey(at, loc)); err != nil {
			return 0, err
		}
	}
	return start, nil
}

func addCounters(tx *sql.Tx, b map[BucketKey]Bytes, at time.Time, loc *time.Location) error {
	st, err := tx.Prepare(`INSERT INTO counters(config, start, method, category, bytes_in, bytes_out, updated) VALUES(?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(config, start, method, category) DO UPDATE SET
			bytes_in = bytes_in + excluded.bytes_in, bytes_out = bytes_out + excluded.bytes_out, updated = excluded.updated`)
	if err != nil {
		return err
	}
	defer st.Close()
	starts := map[string]int64{}
	for k, v := range b {
		start, ok := starts[k.Config]
		if !ok {
			if start, err = openPeriod(tx, k.Config, at, loc); err != nil {
				return err
			}
			starts[k.Config] = start
		}
		if _, err := st.Exec(k.Config, start, k.Method.String(), k.Category.String(), int64(v.In), int64(v.Out), at.Unix()); err != nil {
			return err
		}
	}
	return nil
}

// Reset начинает новый период у ключа (config) или у всех (config == "").
func (s *Store) Reset(config string, at time.Time, reason string) (int, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	var configs []string
	if config != "" {
		configs = []string{config}
	} else {
		rows, err := tx.Query(`SELECT DISTINCT config FROM periods WHERE end IS NULL
			UNION SELECT DISTINCT config FROM traffic`)
		if err != nil {
			return 0, err
		}
		for rows.Next() {
			var c string
			if rows.Scan(&c) == nil {
				configs = append(configs, c)
			}
		}
		rows.Close()
	}
	n := 0
	for _, c := range configs {
		if err := resetOne(tx, c, at.Unix(), reason); err != nil {
			return 0, err
		}
		n++
	}
	return n, tx.Commit()
}

func resetOne(tx *sql.Tx, config string, at int64, reason string) error {
	var start int64
	err := tx.QueryRow(`SELECT start FROM periods WHERE config = ? AND end IS NULL`, config).Scan(&start)
	switch {
	case err == nil && start >= at:
		return nil // период и так начался не раньше
	case err == nil:
		if _, err := tx.Exec(`UPDATE periods SET end = ? WHERE config = ? AND start = ?`, at, config, start); err != nil {
			return err
		}
	case err != sql.ErrNoRows:
		return err
	}
	_, err = tx.Exec(`INSERT OR IGNORE INTO periods(config, start, reason) VALUES(?, ?, ?)`, config, at, reason)
	return err
}

// Rollover — автосброс: периоды, начатые до начала текущего месяца, закрываются
// на 00:00 1-го числа. Вызывать после записи накопленного до полуночи; безопасно
// вызывать сколько угодно раз (сервер мог быть выключен в полночь).
func (s *Store) Rollover(now time.Time) (int, error) {
	if !s.AutoReset() {
		return 0, nil
	}
	edge := MonthStart(now, s.location()).Unix()
	rows, err := s.db.Query(`SELECT config FROM periods WHERE end IS NULL AND start < ?`, edge)
	if err != nil {
		return 0, err
	}
	var configs []string
	for rows.Next() {
		var c string
		if rows.Scan(&c) == nil {
			configs = append(configs, c)
		}
	}
	rows.Close()
	if len(configs) == 0 {
		return 0, nil
	}
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	for _, c := range configs {
		if err := resetOne(tx, c, edge, ResetMonth); err != nil {
			return 0, err
		}
	}
	return len(configs), tx.Commit()
}

func (s *Store) periodQuery(q string, args ...any) ([]ConfigPeriod, error) {
	rows, err := s.db.Query(q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	type key struct {
		c string
		s int64
	}
	by := map[key]*ConfigPeriod{}
	var order []key
	for rows.Next() {
		var cfg, label, reason string
		var start int64
		var end, in, out, upd sql.NullInt64
		var method, cat sql.NullString
		if err := rows.Scan(&cfg, &label, &start, &end, &reason, &method, &cat, &in, &out, &upd); err != nil {
			return nil, err
		}
		k := key{cfg, start}
		p := by[k]
		if p == nil {
			p = &ConfigPeriod{Config: cfg, Label: label, Start: start, End: end.Int64, Reason: reason}
			by[k] = p
			order = append(order, k)
		}
		if !method.Valid {
			continue
		}
		m, ok := ParseMethod(method.String)
		if !ok {
			continue
		}
		sp := &p.Methods[m]
		if cat.String == Russia.String() {
			sp.RussiaIn += uint64(in.Int64)
			sp.RussiaOut += uint64(out.Int64)
		} else {
			sp.ForeignIn += uint64(in.Int64)
			sp.ForeignOut += uint64(out.Int64)
		}
		if upd.Int64 > p.Updated {
			p.Updated = upd.Int64
		}
	}
	out := make([]ConfigPeriod, 0, len(order))
	for _, k := range order {
		out = append(out, *by[k])
	}
	return out, rows.Err()
}

const periodSelect = `SELECT p.config, COALESCE(c.label, ''), p.start, p.end, p.reason,
	n.method, n.category, n.bytes_in, n.bytes_out, n.updated
	FROM periods p LEFT JOIN configs c ON c.config = p.config
	LEFT JOIN counters n ON n.config = p.config AND n.start = p.start `

// CurrentPeriod — текущий период ключа (нет — пустой с началом 0).
func (s *Store) CurrentPeriod(config string) (ConfigPeriod, error) {
	list, err := s.periodQuery(periodSelect+`WHERE p.config = ? AND p.end IS NULL`, config)
	if err != nil || len(list) == 0 {
		return ConfigPeriod{Config: config}, err
	}
	return list[0], nil
}

// CurrentPeriods — текущие периоды всех ключей (по имени).
func (s *Store) CurrentPeriods() ([]ConfigPeriod, error) {
	list, err := s.periodQuery(periodSelect + `WHERE p.end IS NULL`)
	if err != nil {
		return nil, err
	}
	sort.Slice(list, func(i, j int) bool {
		return strings.ToLower(list[i].Label+list[i].Config) < strings.ToLower(list[j].Label+list[j].Config)
	})
	return list, nil
}

// History — закрытые периоды (config == "" — всех ключей), новые первыми.
func (s *Store) History(config string, limit int) ([]ConfigPeriod, error) {
	if limit <= 0 {
		limit = 100
	}
	q := periodSelect + `WHERE p.end IS NOT NULL AND p.rowid IN (SELECT rowid FROM periods WHERE end IS NOT NULL`
	var args []any
	if config != "" {
		q += ` AND config = ?`
		args = append(args, config)
	}
	q += ` ORDER BY end DESC LIMIT ?) ORDER BY p.end DESC, p.config`
	args = append(args, limit)
	return s.periodQuery(q, args...)
}
