package trafficstats

import (
	"database/sql"
	"fmt"
	"net/netip"
	"sort"
	"strconv"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

// Store — статистика и правила в SQLite. Домены соединений сюда не попадают:
// только списки доменов, которые задаёт владелец.
type Store struct {
	db *sql.DB
}

const schema = `
CREATE TABLE IF NOT EXISTS traffic(
	config TEXT NOT NULL, month TEXT NOT NULL, method TEXT NOT NULL, category TEXT NOT NULL,
	bytes_in INTEGER NOT NULL DEFAULT 0, bytes_out INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL,
	PRIMARY KEY(config, month, method, category));
CREATE TABLE IF NOT EXISTS ru_nets(prefix TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS domains(domain TEXT PRIMARY KEY, category TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS configs(config TEXT PRIMARY KEY, label TEXT NOT NULL);
`

// Ключи settings.
const (
	SettingPrimary  = "primary_method"
	SettingTimezone = "timezone"
	SettingRIPEAt   = "ripe_updated"
	SettingVersion  = "rules_version"
	settingSeeded   = "seeded"
)

// OpenStore открывает (создаёт) базу и при первом запуске кладёт стартовые списки.
func OpenStore(path string) (*Store, error) {
	db, err := sql.Open("sqlite", "file:"+path+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(schema + periodsSchema + daysSchema); err != nil {
		db.Close()
		return nil, err
	}
	s := &Store{db: db}
	if v, _ := s.Setting(settingSeeded); v == "" {
		if err := s.seed(); err != nil {
			db.Close()
			return nil, err
		}
	}
	return s, nil
}

func (s *Store) Close() error { return s.db.Close() }

func (s *Store) seed() error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, d := range DefaultRussianDomains {
		if _, err := tx.Exec(`INSERT OR IGNORE INTO domains(domain, category) VALUES(?, 'ru')`, NormalizeDomain(d)); err != nil {
			return err
		}
	}
	for _, d := range DefaultForeignDomains {
		if _, err := tx.Exec(`INSERT OR IGNORE INTO domains(domain, category) VALUES(?, 'foreign')`, NormalizeDomain(d)); err != nil {
			return err
		}
	}
	for k, v := range map[string]string{SettingPrimary: Combined.String(), SettingTimezone: DefaultTimezone, settingSeeded: "1", SettingVersion: "1"} {
		if _, err := tx.Exec(`INSERT OR IGNORE INTO settings(key, value) VALUES(?, ?)`, k, v); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// Setting — значение настройки ("" — нет).
func (s *Store) Setting(key string) (string, error) {
	var v string
	err := s.db.QueryRow(`SELECT value FROM settings WHERE key = ?`, key).Scan(&v)
	if err == sql.ErrNoRows {
		return "", nil
	}
	return v, err
}

// SetSetting меняет настройку и номер версии правил (демон перечитает их).
func (s *Store) SetSetting(key, value string) error {
	if _, err := s.db.Exec(`INSERT INTO settings(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value`, key, value); err != nil {
		return err
	}
	return s.bumpVersion()
}

func (s *Store) bumpVersion() error {
	_, err := s.db.Exec(`INSERT INTO settings(key, value) VALUES(?, '1')
		ON CONFLICT(key) DO UPDATE SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT)`, SettingVersion)
	return err
}

// RulesVersion — растёт при каждом изменении правил.
func (s *Store) RulesVersion() int64 {
	v, _ := s.Setting(SettingVersion)
	n, _ := strconv.ParseInt(v, 10, 64)
	return n
}

// LoadRules собирает правила из базы.
func (s *Store) LoadRules() (*Rules, error) {
	var nets []netip.Prefix
	rows, err := s.db.Query(`SELECT prefix FROM ru_nets`)
	if err != nil {
		return nil, err
	}
	for rows.Next() {
		var p string
		if rows.Scan(&p) == nil {
			if pp, err := netip.ParsePrefix(p); err == nil {
				nets = append(nets, pp)
			}
		}
	}
	rows.Close()
	ru, foreign, err := s.Domains()
	if err != nil {
		return nil, err
	}
	pm, _ := s.Setting(SettingPrimary)
	primary, ok := ParseMethod(pm)
	if !ok {
		primary = Combined
	}
	tz, _ := s.Setting(SettingTimezone)
	return NewRules(nets, ru, foreign, primary, LoadLocation(tz)), nil
}

// RUNetCount — сколько диапазонов РФ в базе.
func (s *Store) RUNetCount() int {
	var n int
	_ = s.db.QueryRow(`SELECT COUNT(*) FROM ru_nets`).Scan(&n)
	return n
}

// ReplaceRUNets заменяет диапазоны РФ целиком.
func (s *Store) ReplaceRUNets(nets []netip.Prefix, at time.Time) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.Exec(`DELETE FROM ru_nets`); err != nil {
		return err
	}
	st, err := tx.Prepare(`INSERT OR IGNORE INTO ru_nets(prefix) VALUES(?)`)
	if err != nil {
		return err
	}
	for _, p := range nets {
		if _, err := st.Exec(p.String()); err != nil {
			st.Close()
			return err
		}
	}
	st.Close()
	if _, err := tx.Exec(`INSERT INTO settings(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value`,
		SettingRIPEAt, strconv.FormatInt(at.Unix(), 10)); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	return s.bumpVersion()
}

// Domains — списки российских и зарубежных доменов.
func (s *Store) Domains() (ru, foreign []string, err error) {
	rows, err := s.db.Query(`SELECT domain, category FROM domains ORDER BY domain`)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var d, c string
		if err := rows.Scan(&d, &c); err != nil {
			return nil, nil, err
		}
		if c == Russia.String() {
			ru = append(ru, d)
		} else {
			foreign = append(foreign, d)
		}
	}
	return ru, foreign, rows.Err()
}

// SetDomain относит домен к категории (Russia / Foreign).
func (s *Store) SetDomain(domain string, c Category) error {
	d := NormalizeDomain(domain)
	if d == "" || (c != Russia && c != Foreign) {
		return fmt.Errorf("пустой домен или неизвестная категория")
	}
	if _, err := s.db.Exec(`INSERT INTO domains(domain, category) VALUES(?, ?) ON CONFLICT(domain) DO UPDATE SET category = excluded.category`, d, c.String()); err != nil {
		return err
	}
	return s.bumpVersion()
}

// DeleteDomain убирает домен из списков.
func (s *Store) DeleteDomain(domain string) (bool, error) {
	r, err := s.db.Exec(`DELETE FROM domains WHERE domain = ?`, NormalizeDomain(domain))
	if err != nil {
		return false, err
	}
	n, _ := r.RowsAffected()
	if n > 0 {
		return true, s.bumpVersion()
	}
	return false, nil
}

// SetConfigLabels — понятные имена конфигов для таблицы владельца.
func (s *Store) SetConfigLabels(labels map[string]string) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for c, l := range labels {
		if _, err := tx.Exec(`INSERT INTO configs(config, label) VALUES(?, ?) ON CONFLICT(config) DO UPDATE SET label = excluded.label`, c, l); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// AddBuckets прибавляет приращения одной транзакцией.
func (s *Store) AddBuckets(b map[BucketKey]Bytes, at time.Time) error {
	if len(b) == 0 {
		return nil
	}
	loc := s.location() // до транзакции: соединение с базой одно
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// 2.2.19: тот же прирост — в текущий период ключа (сбрасывается вручную и 1-го
	// числа). До помесячной таблицы: первый период забирает из неё уже посчитанное.
	if err := addCounters(tx, b, at, loc); err != nil {
		return err
	}
	if err := addDays(tx, b, at, loc); err != nil {
		return err
	}
	st, err := tx.Prepare(`INSERT INTO traffic(config, month, method, category, bytes_in, bytes_out, updated) VALUES(?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(config, month, method, category) DO UPDATE SET
			bytes_in = bytes_in + excluded.bytes_in, bytes_out = bytes_out + excluded.bytes_out, updated = excluded.updated`)
	if err != nil {
		return err
	}
	defer st.Close()
	for k, v := range b {
		if _, err := st.Exec(k.Config, k.Month, k.Method.String(), k.Category.String(), int64(v.In), int64(v.Out), at.Unix()); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// Split — Россия / зарубеж, вход и исход.
type Split struct {
	RussiaIn   uint64 `json:"ru_in"`
	RussiaOut  uint64 `json:"ru_out"`
	ForeignIn  uint64 `json:"foreign_in"`
	ForeignOut uint64 `json:"foreign_out"`
}

func (x Split) Russia() uint64  { return x.RussiaIn + x.RussiaOut }
func (x Split) Foreign() uint64 { return x.ForeignIn + x.ForeignOut }
func (x Split) Total() uint64   { return x.Russia() + x.Foreign() }

// ConfigMonth — все способы одного конфига за месяц.
type ConfigMonth struct {
	Config  string
	Label   string
	Methods [3]Split
	Updated int64
}

// Month — все конфиги за месяц (по возрастанию имени).
func (s *Store) Month(month string) ([]ConfigMonth, error) {
	return s.query(`SELECT t.config, COALESCE(c.label, ''), t.method, t.category, t.bytes_in, t.bytes_out, t.updated
		FROM traffic t LEFT JOIN configs c ON c.config = t.config WHERE t.month = ?`, month)
}

// ConfigOne — один конфиг за месяц (нет данных — пустые нули).
func (s *Store) ConfigOne(config, month string) (ConfigMonth, error) {
	list, err := s.query(`SELECT t.config, COALESCE(c.label, ''), t.method, t.category, t.bytes_in, t.bytes_out, t.updated
		FROM traffic t LEFT JOIN configs c ON c.config = t.config WHERE t.month = ? AND t.config = ?`, month, config)
	if err != nil || len(list) == 0 {
		return ConfigMonth{Config: config}, err
	}
	return list[0], nil
}

func (s *Store) query(q string, args ...any) ([]ConfigMonth, error) {
	rows, err := s.db.Query(q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	by := map[string]*ConfigMonth{}
	for rows.Next() {
		var cfg, label, method, cat string
		var in, out, upd int64
		if err := rows.Scan(&cfg, &label, &method, &cat, &in, &out, &upd); err != nil {
			return nil, err
		}
		m, ok := ParseMethod(method)
		if !ok {
			continue
		}
		cm := by[cfg]
		if cm == nil {
			cm = &ConfigMonth{Config: cfg, Label: label}
			by[cfg] = cm
		}
		sp := &cm.Methods[m]
		if cat == Russia.String() {
			sp.RussiaIn += uint64(in)
			sp.RussiaOut += uint64(out)
		} else {
			sp.ForeignIn += uint64(in)
			sp.ForeignOut += uint64(out)
		}
		if upd > cm.Updated {
			cm.Updated = upd
		}
	}
	out := make([]ConfigMonth, 0, len(by))
	for _, cm := range by {
		out = append(out, *cm)
	}
	sort.Slice(out, func(i, j int) bool {
		a, b := strings.ToLower(out[i].Label+out[i].Config), strings.ToLower(out[j].Label+out[j].Config)
		return a < b
	})
	return out, rows.Err()
}

// Months — месяцы, по которым есть данные (новые первыми).
func (s *Store) Months() ([]string, error) {
	rows, err := s.db.Query(`SELECT DISTINCT month FROM traffic ORDER BY month DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var m string
		if rows.Scan(&m) == nil {
			out = append(out, m)
		}
	}
	return out, rows.Err()
}
