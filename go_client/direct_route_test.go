package main

import (
	"sync/atomic"
	"testing"
	"time"
)

func testSlot(id int, direct bool, now time.Time) *WorkerSlot {
	var pong atomic.Bool
	return &WorkerSlot{
		ID:     id,
		SendCh: make(chan []byte, 4),
		PrioCh: make(chan []byte, 4),
		Live:   newSessionLivenessShared(now, &pong),
		Direct: direct,
	}
}

func testRouteDispatcher() *Dispatcher {
	return &Dispatcher{ReturnCh: make(chan []byte, 4)}
}

func onlyHas(t *testing.T, ws []*WorkerSlot, want ...*WorkerSlot) {
	t.Helper()
	if len(ws) != len(want) {
		t.Fatalf("потоков %d, ожидалось %d", len(ws), len(want))
	}
	for i := range want {
		if ws[i] != want[i] {
			t.Fatalf("поток %d: #%d, ожидался #%d", i, ws[i].ID, want[i].ID)
		}
	}
}

func TestRouteRebuild(t *testing.T) {
	now := time.Now()
	d := testRouteDispatcher()
	vk := testSlot(1, false, now)
	dir := testSlot(901, true, now)
	d.Register(vk)
	d.Register(dir)
	onlyHas(t, d.workers, vk)
	if vk.Standby.Load() || !dir.Standby.Load() {
		t.Fatal("по умолчанию трафик через VK, прямой — в запасе")
	}
	if !d.SetRoute(true) {
		t.Fatal("маршрут не сменился")
	}
	onlyHas(t, d.workers, dir)
	if !vk.Standby.Load() || dir.Standby.Load() || !vk.kick.Load() || !dir.kick.Load() {
		t.Fatal("роли потоков не поменялись или нет немедленного keepalive")
	}
	d.Unregister(dir)
	onlyHas(t, d.workers, vk) // прямых нет — запасной VK
	if vk.Standby.Load() {
		t.Fatal("VK остался в запасе без прямых потоков")
	}
	d.Unregister(vk)
	d.Register(dir)
	d.SetRoute(false)
	onlyHas(t, d.workers, dir) // VK нет — лучше прямой, чем ничего
}

func TestRouteSlowCountFollowsActiveSet(t *testing.T) {
	now := time.Now()
	d := testRouteDispatcher()
	vk := testSlot(1, false, now)
	dir := testSlot(901, true, now)
	dir.Slow.Store(true)
	d.Register(vk)
	d.Register(dir)
	if d.slowCount.Load() != 0 {
		t.Fatal("карантин прямого потока посчитан, хотя трафик через VK")
	}
	d.SetRoute(true)
	if d.slowCount.Load() != 1 {
		t.Fatal("карантин прямого потока не учтён")
	}
}

func TestDirectSilent(t *testing.T) {
	now := time.Now()
	w := testSlot(901, true, now)
	if directSilent(w, now) {
		t.Fatal("новый поток не может молчать")
	}
	w.Live.noteTx(now.Add(-3 * time.Second))
	if !directSilent(w, now) {
		t.Fatal("3 с без ответа после отправки — молчит")
	}
	w.Live.noteRx(now)
	if directSilent(w, now) {
		t.Fatal("ответ пришёл — не молчит")
	}
	w.Live.noteKeepaliveSent(now.Add(-time.Second))
	if directSilent(w, now) {
		t.Fatal("1 с без ответа на keepalive — ещё рано")
	}
}

func TestDirectRouteSwitching(t *testing.T) {
	t0 := time.Now()
	d := testRouteDispatcher()
	vk := testSlot(1, false, t0)
	d.Register(vk)
	dirs := []*WorkerSlot{testSlot(901, true, t0), testSlot(902, true, t0)}
	for _, w := range dirs {
		w.Live.notePong(t0)
		d.Register(w)
	}
	r := newDirectRoute(d)

	r.step(t0)
	if d.activeDirect {
		t.Fatal("переход на прямой без проверки")
	}
	t1 := t0.Add(directFirstUp)
	for _, w := range dirs {
		w.Live.notePong(t1)
	}
	r.step(t1)
	if !d.activeDirect {
		t.Fatal("прямые потоки отвечают 3 с — должны идти напрямую")
	}

	// Белые списки: оба прямых потока молчат после отправки.
	t2 := t1.Add(10 * time.Second)
	for _, w := range dirs {
		w.Live.noteTx(t2.Add(-directSilentSwitch))
	}
	r.step(t2)
	if d.activeDirect || r.fails != 1 {
		t.Fatalf("прямой путь молчит — должны уйти на VK (direct=%v, fails=%d)", d.activeDirect, r.fails)
	}

	// Ожили, но удержание ещё идёт.
	t3 := t2.Add(10 * time.Second)
	for _, w := range dirs {
		w.Live.notePong(t3)
	}
	r.step(t3)
	if d.activeDirect {
		t.Fatal("вернулись на прямой раньше удержания")
	}
	t4 := t2.Add(directHold(1))
	for _, w := range dirs {
		w.Live.notePong(t4)
	}
	r.step(t4)
	if d.activeDirect {
		t.Fatal("после неудачи нужно 15 с стабильной работы")
	}
	t5 := t4.Add(15 * time.Second)
	for _, w := range dirs {
		w.Live.notePong(t5)
	}
	r.step(t5)
	if !d.activeDirect {
		t.Fatal("прямой путь стабилен — должны вернуться")
	}
}

func TestDirectRouteOneSilentStays(t *testing.T) {
	t0 := time.Now()
	d := testRouteDispatcher()
	a, b := testSlot(901, true, t0), testSlot(902, true, t0)
	for _, w := range []*WorkerSlot{a, b} {
		w.Live.notePong(t0)
		d.Register(w)
	}
	d.Register(testSlot(1, false, t0))
	d.SetRoute(true)
	r := newDirectRoute(d)
	r.directSince = t0
	a.Live.noteTx(t0.Add(-5 * time.Second))
	r.step(t0)
	if !d.activeDirect {
		t.Fatal("замолк один прямой поток из двух — это карантин потока, не смена маршрута")
	}
}

func setRTT(now time.Time, ms int64, ws ...*WorkerSlot) {
	for _, w := range ws {
		w.Live.notePong(now)
		w.Live.rttUs.Store(ms * 1000)
		w.Live.rttAt.Store(now.UnixMilli())
	}
}

// 2.2.10: журнал vivo 12.12 — на Wi‑Fi прямой путь 700 мс, VK 130 мс.
func TestDirectRouteSkipsSlowDirect(t *testing.T) {
	t0 := time.Now()
	d := testRouteDispatcher()
	vk := testSlot(1, false, t0)
	dirs := []*WorkerSlot{testSlot(901, true, t0), testSlot(902, true, t0)}
	d.Register(vk)
	for _, w := range dirs {
		d.Register(w)
	}
	r := newDirectRoute(d)
	for i := 0; i <= 20; i++ {
		now := t0.Add(time.Duration(i) * time.Second)
		setRTT(now, 130, vk)
		setRTT(now, 700, dirs...)
		r.step(now)
	}
	if d.activeDirect {
		t.Fatal("прямой путь на 570 мс медленнее VK — должны остаться на VK")
	}
}

// 2.2.62: отставание прямого пути видно за секунды, а общий скачок сети и
// старый замер VK путь не меняют.
func TestDirectRouteLeavesFast(t *testing.T) {
	for _, c := range []struct {
		name    string
		vkMs    int64
		vkFresh bool
		leave   bool
	}{
		{"VK быстрый", 130, true, true},
		{"скачок у всей сети", 720, true, false},
		{"VK не ответил на проверку", 130, false, false},
	} {
		t0 := time.Now()
		d := testRouteDispatcher()
		vk := testSlot(1, false, t0)
		dirs := []*WorkerSlot{testSlot(901, true, t0), testSlot(902, true, t0)}
		d.Register(vk)
		for _, w := range dirs {
			d.Register(w)
		}
		d.SetRoute(true)
		r := newDirectRoute(d)
		r.directSince = t0
		setRTT(t0, 130, vk)
		setRTT(t0, 140, dirs...)
		r.step(t0)
		vk.kick.Store(false)
		for i := 1; i <= 8; i++ {
			now := t0.Add(time.Duration(i) * 500 * time.Millisecond)
			setRTT(now, 700, dirs...)
			if vk.kick.Swap(false) && c.vkFresh {
				setRTT(now, c.vkMs, vk)
			}
			r.step(now)
		}
		if d.activeDirect == c.leave {
			t.Errorf("%s: activeDirect=%v", c.name, d.activeDirect)
		}
	}
}

func TestDirectRouteLeavesWhenSlower(t *testing.T) {
	t0 := time.Now()
	d := testRouteDispatcher()
	vk := testSlot(1, false, t0)
	dirs := []*WorkerSlot{testSlot(901, true, t0), testSlot(902, true, t0)}
	d.Register(vk)
	for _, w := range dirs {
		d.Register(w)
	}
	var down int64
	r := newDirectRoute(d)
	r.down = func() int64 { return down }
	now := t0
	for i := 0; i < 8 && !d.activeDirect; i++ {
		setRTT(now, 130, vk)
		setRTT(now, 140, dirs...)
		r.step(now)
		now = now.Add(time.Second)
	}
	if !d.activeDirect {
		t.Fatal("прямой путь не хуже VK — должны перейти")
	}
	// Под большой нагрузкой пинг вырос от очереди — путь хороший, остаёмся.
	for i := 0; i < 40; i++ {
		down += 4_000_000 // 32 Мбит/с
		setRTT(now, 130, vk)
		setRTT(now, 450, dirs...)
		r.step(now)
		now = now.Add(time.Second)
	}
	if !d.activeDirect {
		t.Fatal("ушли с прямого пути, который качал 32 Мбит/с")
	}
	// Без нагрузки пинг 700 мс против 130 — провайдер тормозит прямой путь.
	for i := 0; i < 40 && d.activeDirect; i++ {
		setRTT(now, 130, vk)
		setRTT(now, 700, dirs...)
		r.step(now)
		now = now.Add(time.Second)
	}
	if d.activeDirect || r.fails != 1 {
		t.Fatalf("медленный прямой путь не сменён на VK (fails=%d)", r.fails)
	}
}
