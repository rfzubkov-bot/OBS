package trafficstats

import (
	"path/filepath"
	"testing"
	"time"
)

func openTestStore(t *testing.T) *Store {
	t.Helper()
	st, err := OpenStore(filepath.Join(t.TempDir(), "stats.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	return st
}

var msk = LoadLocation("Europe/Moscow")

func add(t *testing.T, st *Store, cfg string, at time.Time, ru, fo Bytes) {
	t.Helper()
	month := MonthKey(at, msk)
	b := map[BucketKey]Bytes{}
	for _, m := range Methods {
		b[BucketKey{cfg, month, m, Russia}] = ru
		b[BucketKey{cfg, month, m, Foreign}] = fo
	}
	if err := st.AddBuckets(b, at); err != nil {
		t.Fatal(err)
	}
}

func TestPeriodStartsAtMonthAndTakesMonthData(t *testing.T) {
	st := openTestStore(t)
	// Данные 2.2.18 уже лежат в помесячной таблице, периодов ещё нет.
	if _, err := st.db.Exec(`INSERT INTO traffic(config, month, method, category, bytes_in, bytes_out, updated)
		VALUES('k1', '2026-12', 'combined', 'ru', 500, 50, 1)`); err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 12, 16, 12, 0, 0, 0, msk)
	add(t, st, "k1", at, Bytes{In: 10, Out: 1}, Bytes{In: 20, Out: 2})
	p, err := st.CurrentPeriod("k1")
	if err != nil {
		t.Fatal(err)
	}
	if p.Start != time.Date(2026, 12, 1, 0, 0, 0, 0, msk).Unix() {
		t.Fatalf("начало %v", time.Unix(p.Start, 0).In(msk))
	}
	c := p.Methods[Combined]
	if c.RussiaIn != 510 || c.RussiaOut != 51 || c.ForeignIn != 20 || c.ForeignOut != 2 {
		t.Fatalf("%+v", c)
	}
}

func TestManualResetOneAndAll(t *testing.T) {
	st := openTestStore(t)
	t0 := time.Date(2026, 12, 10, 12, 0, 0, 0, msk)
	add(t, st, "k1", t0, Bytes{In: 100}, Bytes{In: 50})
	add(t, st, "k2", t0, Bytes{In: 7}, Bytes{})

	t1 := t0.Add(time.Hour)
	if n, err := st.Reset("k1", t1, ResetManual); err != nil || n != 1 {
		t.Fatalf("%d %v", n, err)
	}
	p1, _ := st.CurrentPeriod("k1")
	if p1.Start != t1.Unix() || p1.Methods[ByIP].Total() != 0 {
		t.Fatalf("после сброса: %+v", p1)
	}
	if p2, _ := st.CurrentPeriod("k2"); p2.Methods[ByIP].Russia() != 7 {
		t.Fatalf("чужой ключ сбросился: %+v", p2)
	}
	add(t, st, "k1", t1.Add(time.Minute), Bytes{In: 3}, Bytes{})
	if p1, _ = st.CurrentPeriod("k1"); p1.Methods[ByIP].Russia() != 3 {
		t.Fatalf("новый период: %+v", p1)
	}
	h, _ := st.History("k1", 10)
	if len(h) != 1 || h[0].End != t1.Unix() || h[0].Reason != "" || h[0].Methods[ByIP].Total() != 150 {
		t.Fatalf("архив: %+v", h)
	}

	t2 := t1.Add(time.Hour)
	if n, err := st.Reset("", t2, ResetManual); err != nil || n != 2 {
		t.Fatalf("все: %d %v", n, err)
	}
	cur, _ := st.CurrentPeriods()
	for _, p := range cur {
		if p.Start != t2.Unix() || p.Methods[ByIP].Total() != 0 {
			t.Fatalf("%+v", p)
		}
	}
	if h, _ := st.History("", 10); len(h) != 3 || h[0].Reason != ResetManual {
		t.Fatalf("архив всех: %+v", h)
	}
	// Повторный сброс в ту же секунду ничего не делает.
	if _, err := st.Reset("k1", t2, ResetManual); err != nil {
		t.Fatal(err)
	}
	if h, _ := st.History("k1", 10); len(h) != 2 {
		t.Fatalf("лишний период: %d", len(h))
	}
}

func TestAutoResetRollover(t *testing.T) {
	st := openTestStore(t)
	nov := time.Date(2026, 11, 20, 12, 0, 0, 0, msk)
	add(t, st, "k1", nov, Bytes{In: 100}, Bytes{})
	// 30 ноября 21:30 UTC — уже 1 декабря 00:30 по Москве.
	at := time.Date(2026, 11, 30, 21, 30, 0, 0, time.UTC)
	if n, err := st.Rollover(at); err != nil || n != 1 {
		t.Fatalf("%d %v", n, err)
	}
	p, _ := st.CurrentPeriod("k1")
	if want := time.Date(2026, 12, 1, 0, 0, 0, 0, msk).Unix(); p.Start != want || p.Methods[ByIP].Total() != 0 {
		t.Fatalf("начало %v, %+v", time.Unix(p.Start, 0).In(msk), p)
	}
	if h, _ := st.History("k1", 5); len(h) != 1 || h[0].Reason != "" || h[0].Methods[ByIP].Russia() != 100 {
		t.Fatalf("%+v", h)
	}
	if n, _ := st.Rollover(at.Add(time.Hour)); n != 0 {
		t.Fatal("повторный автосброс")
	}

	// В поясе UTC в тот же момент ещё ноябрь — сброса нет.
	st2 := openTestStore(t)
	_ = st2.SetSetting(SettingTimezone, "UTC")
	add(t, st2, "k1", time.Date(2026, 11, 20, 12, 0, 0, 0, time.UTC), Bytes{In: 1}, Bytes{})
	if n, _ := st2.Rollover(at); n != 0 {
		t.Fatal("UTC: рано")
	}

	// Автосброс выключен — период тянется дальше.
	st3 := openTestStore(t)
	add(t, st3, "k1", nov, Bytes{In: 1}, Bytes{})
	if err := st3.SetAutoReset(false); err != nil {
		t.Fatal(err)
	}
	if st3.AutoReset() {
		t.Fatal("не выключился")
	}
	if n, _ := st3.Rollover(at.AddDate(0, 1, 0)); n != 0 {
		t.Fatal("сбросил при выключенном")
	}
	add(t, st3, "k1", at.AddDate(0, 0, 5), Bytes{In: 2}, Bytes{})
	if p, _ := st3.CurrentPeriod("k1"); p.Methods[ByIP].Russia() != 3 {
		t.Fatalf("%+v", p)
	}
	// Помесячный архив от сбросов не зависит.
	m, _ := st3.Month("2026-11")
	if len(m) != 1 || m[0].Methods[ByIP].Russia() != 1 {
		t.Fatalf("месяц: %+v", m)
	}
}
