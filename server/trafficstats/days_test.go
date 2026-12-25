package trafficstats

import (
	"encoding/json"
	"testing"
	"time"
)

func TestDaysSplitByMidnightAndSurviveReset(t *testing.T) {
	st := openTestStore(t)
	late := time.Date(2026, 12, 25, 23, 50, 0, 0, msk)
	add(t, st, "k1", late, Bytes{In: 10, Out: 1}, Bytes{In: 20, Out: 2})
	add(t, st, "k1", late.Add(5*time.Minute), Bytes{In: 5}, Bytes{})
	if _, err := st.Reset("k1", late.Add(6*time.Minute), ResetManual); err != nil {
		t.Fatal(err)
	}
	add(t, st, "k1", late.Add(20*time.Minute), Bytes{}, Bytes{In: 7})
	add(t, st, "k2", late, Bytes{In: 999}, Bytes{})

	d, err := st.Days("k1", Combined, late.AddDate(0, 0, -29))
	if err != nil || len(d) != 2 {
		t.Fatalf("%+v %v", d, err)
	}
	if d[0].Day != "2026-12-25" || d[0].Russia() != 16 || d[0].Foreign() != 22 {
		t.Fatalf("первый день: %+v", d[0])
	}
	if d[1].Day != "2026-12-26" || d[1].Total() != 7 {
		t.Fatalf("второй день: %+v", d[1])
	}
	if d, _ = st.Days("k1", Combined, late.AddDate(0, 0, 1)); len(d) != 1 {
		t.Fatalf("граница: %+v", d)
	}
	raw, _ := json.Marshal(d[0])
	if string(raw) != `{"day":"2026-12-26","ru_in":0,"ru_out":0,"foreign_in":7,"foreign_out":0}` {
		t.Fatal(string(raw))
	}
}
