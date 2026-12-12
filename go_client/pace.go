package main

import (
	"log"
	"sort"
	"time"
)

// Темп по потокам (2.2.3, идея из csqtt): у каждого потока «ведро» байт,
// которое пополняется со скоростью rate. Новый chunk начинается на потоке с
// наибольшим запасом. Досрочно chunk не обрывается (2.2.4): это дробило
// загрузку между relay с разным пингом, и TCP тормозил от перемешивания.
// Скорость подстраивается (AIMD): поток не успевает отправлять (очередь полна)
// — ×0,85; спокойно — +5 КБ/с каждые 100 мс до потолка.
//
// В отличие от csqtt (жёсткий потолок ~2 Мбит/с на relay) ведро здесь не
// задерживает и не выбрасывает пакеты: если запаса нет ни у кого, пакет идёт
// туда же, куда шёл бы раньше. Поэтому хуже прежнего кругового распределения
// не будет, а перегруженный relay получает меньше, пока не разгрузится.
const (
	paceStartRate  = 500_000   // байт/с на старте потока (~4 Мбит/с)
	paceMaxRate    = 1_250_000 // потолок (~10 Мбит/с)
	paceMinRate    = 150_000   // ниже не снижаем
	paceCapacity   = 16 * 1024 // запас: примерно один chunk крупных пакетов
	paceMaxDeficit = -4500     // сколько можно уйти «в долг»
	paceStepMS     = 100       // как часто растёт скорость
	paceStepBytes  = 5_000     // на сколько растёт за шаг
	paceDecrease   = 0.85      // во сколько раз падает при перегрузке
	paceLogEvery   = time.Minute
)

type paceBucket struct {
	rate      float64 // байт/с
	tokens    float64
	last      int64 // unix nano последнего пополнения
	lastStep  int64 // unix nano последнего шага подстройки
	congested bool  // была перегрузка с прошлого шага
}

func newPaceBucket(now int64) *paceBucket {
	return &paceBucket{rate: paceStartRate, tokens: paceCapacity, last: now, lastStep: now}
}

func (b *paceBucket) refill(now int64) {
	if dt := now - b.last; dt > 0 {
		b.tokens += b.rate * float64(dt) / 1e9
		if b.tokens > paceCapacity {
			b.tokens = paceCapacity
		}
		b.last = now
	}
	if steps := (now - b.lastStep) / int64(paceStepMS*time.Millisecond); steps > 0 {
		grow := steps
		if b.congested {
			grow-- // шаг с перегрузкой не растёт, следующие — растут
		}
		b.rate += float64(grow * paceStepBytes)
		if b.rate > paceMaxRate {
			b.rate = paceMaxRate
		}
		b.congested = false
		b.lastStep += steps * int64(paceStepMS*time.Millisecond)
	}
}

func (b *paceBucket) canSend(size int) bool { return b.tokens-float64(size) >= paceMaxDeficit }

func (b *paceBucket) take(size int) { b.tokens -= float64(size) }

// congest — поток не принял пакет (очередь полна): снижаем темп, не чаще раза за шаг.
func (b *paceBucket) congest() bool {
	if b.congested {
		return false
	}
	b.congested = true
	b.rate *= paceDecrease
	if b.rate < paceMinRate {
		b.rate = paceMinRate
	}
	return true
}

// paceOf — ведро потока (создаётся при первом пакете). Под d.mu.
func (d *Dispatcher) paceOf(w *WorkerSlot, now int64) *paceBucket {
	if w.pace == nil {
		w.pace = newPaceBucket(now)
	}
	w.pace.refill(now)
	return w.pace
}

// bestWorker — здоровый поток с наибольшим запасом, при равенстве — ближайший
// по кругу от start (сохраняет прежнее чередование). Под d.mu.
func (d *Dispatcher) bestWorker(start, nw int, skip bool, now int64) int {
	best, bestTokens := -1, 0.0
	for i := 0; i < nw; i++ {
		j := (start + i) % nw
		w := d.workers[j]
		if skip && w.Slow.Load() {
			continue
		}
		t := d.paceOf(w, now).tokens
		if best < 0 || t > bestTokens {
			best, bestTokens = j, t
		}
	}
	if best < 0 {
		return start % nw
	}
	return best
}

// maybeLogPace — раз в минуту сводка темпа потоков в журнал. Под d.mu.
func (d *Dispatcher) maybeLogPace(now int64) {
	if d.paceLogAt == 0 {
		d.paceLogAt = now
		return
	}
	if now-d.paceLogAt < int64(paceLogEvery) {
		return
	}
	d.paceLogAt = now
	rates := make([]float64, 0, len(d.workers))
	for _, w := range d.workers {
		if w.pace != nil {
			rates = append(rates, w.pace.rate)
		}
	}
	cuts := d.paceCuts
	d.paceCuts = 0
	if len(rates) == 0 || cuts == 0 {
		return // всё спокойно — журнал не засоряем
	}
	sort.Float64s(rates)
	kbit := func(r float64) int { return int(r * 8 / 1000) }
	log.Printf("[ДИСП] Темп потоков: мин %d / медиана %d / макс %d кбит/с, снижений за минуту: %d",
		kbit(rates[0]), kbit(rates[len(rates)/2]), kbit(rates[len(rates)-1]), cuts)
}
