package main

import (
	"context"
	"sync"
	"sync/atomic"
)

// Экономия в простое (2.1.7): приложение командами IDLE_ON / IDLE_OFF усыпляет
// и будит все группы, кроме первой, — без перезапуска клиента. До 2.1.7 приложение
// для этого перезапускало клиент целиком, и при каждом включении экрана в шторке
// было «Переподключение», а все потоки на пару секунд пропадали.
type idleCtl struct {
	mu      sync.Mutex
	parked  bool
	gen     int // растёт при каждом усыплении
	cancels map[int]context.CancelFunc
	wake    chan struct{}
}

var idlePark = &idleCtl{cancels: map[int]context.CancelFunc{}}

// Сколько потоков всего и сколько остаётся в простое (первая группа); main
// заполняет после подсчёта групп. keep=0 — одна группа, усыплять нечего.
var idleAllWorkers, idleKeepWorkers atomic.Int32

// register — группа начинает работу. ok=false: сейчас простой, ждать waitWake.
func (c *idleCtl) register(group int, cancel context.CancelFunc) (gen int, ok bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.parked {
		return c.gen, false
	}
	c.cancels[group] = cancel
	return c.gen, true
}

func (c *idleCtl) unregister(group int) {
	c.mu.Lock()
	delete(c.cancels, group)
	c.mu.Unlock()
}

// park усыпляет зарегистрированные группы. false — уже спят.
func (c *idleCtl) park() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.parked {
		return false
	}
	c.parked = true
	c.gen++
	c.wake = make(chan struct{})
	for id, cancel := range c.cancels {
		cancel()
		delete(c.cancels, id)
	}
	return true
}

// unpark будит группы. false — и так не спали.
func (c *idleCtl) unpark() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.parked {
		return false
	}
	c.parked = false
	close(c.wake)
	return true
}

func (c *idleCtl) isParked() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.parked
}

// waitWake — группа закончила работу. true: её усыпили, и она уже разбужена —
// запускать заново. false: группа завершилась сама (как раньше) или клиент
// выходит.
func (c *idleCtl) waitWake(ctx context.Context, startGen int) bool {
	c.mu.Lock()
	if c.gen == startGen && !c.parked {
		c.mu.Unlock()
		return false
	}
	if !c.parked {
		c.mu.Unlock()
		return true
	}
	ch := c.wake
	c.mu.Unlock()
	select {
	case <-ch:
		return true
	case <-ctx.Done():
		return false
	}
}
