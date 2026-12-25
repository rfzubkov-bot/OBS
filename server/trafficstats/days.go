package trafficstats

import (
	"database/sql"
	"time"
)

// Учёт по дням (2.2.51): для столбиков в приложении. От сбросов периода не
// зависит; день — в поясе статистики.
const daysSchema = `
CREATE TABLE IF NOT EXISTS days(
	config TEXT NOT NULL, day TEXT NOT NULL, method TEXT NOT NULL, category TEXT NOT NULL,
	bytes_in INTEGER NOT NULL DEFAULT 0, bytes_out INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY(config, day, method, category));
`

// DaySplit — один день ключа.
type DaySplit struct {
	Day string `json:"day"` // 2026-12-26
	Split
}

func addDays(tx *sql.Tx, b map[BucketKey]Bytes, at time.Time, loc *time.Location) error {
	st, err := tx.Prepare(`INSERT INTO days(config, day, method, category, bytes_in, bytes_out) VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(config, day, method, category) DO UPDATE SET
			bytes_in = bytes_in + excluded.bytes_in, bytes_out = bytes_out + excluded.bytes_out`)
	if err != nil {
		return err
	}
	defer st.Close()
	day := at.In(loc).Format(time.DateOnly)
	for k, v := range b {
		if _, err := st.Exec(k.Config, day, k.Method.String(), k.Category.String(), int64(v.In), int64(v.Out)); err != nil {
			return err
		}
	}
	return nil
}

// Days — дни ключа с трафиком начиная с from, по возрастанию.
func (s *Store) Days(config string, m Method, from time.Time) ([]DaySplit, error) {
	day := from.In(s.location()).Format(time.DateOnly)
	rows, err := s.db.Query(`SELECT day, category, bytes_in, bytes_out FROM days
		WHERE config = ? AND method = ? AND day >= ? ORDER BY day`, config, m.String(), day)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []DaySplit{}
	for rows.Next() {
		var d, cat string
		var in, up int64
		if err := rows.Scan(&d, &cat, &in, &up); err != nil {
			return nil, err
		}
		if len(out) == 0 || out[len(out)-1].Day != d {
			out = append(out, DaySplit{Day: d})
		}
		sp := &out[len(out)-1].Split
		if cat == Russia.String() {
			sp.RussiaIn, sp.RussiaOut = uint64(in), uint64(up)
		} else {
			sp.ForeignIn, sp.ForeignOut = uint64(in), uint64(up)
		}
	}
	return out, rows.Err()
}
