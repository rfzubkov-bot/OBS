package main

import (
	"context"
	"sync"
	"sync/atomic"
	"time"
)

// Экономия в простое (2.1.7): приложение командами IDLE_ON / IDLE_OFF усыпляет
// и будит все группы, кроме первой, — без перезапуска клиента. До 2.1.7 приложение
// для этого перезапускало клиент целиком, и при каждом включении экрана в шторке
// было «Переподключение», а все потоки на пару секунд пропадали.
// 2.2.33: та же пауза групп служит «Авто»: команда GROUPS n оставляет первые n групп.
type idleCtl struct {
	mu      sync.Mutex
	limit   int          // сколько первых групп работает; 0 — все
	stopped map[int]bool // группы, остановленные паузой (а не завершившиеся сами)
	cancels map[int]context.CancelFunc
	wake    chan struct{} // закрывается при каждом изменении limit
	// Плавное усыпление (2.2.35): группа сначала перестаёт получать трафик
	// (drain), и только через delay её сессии закрываются.
	delay time.Duration
	drain map[int]*atomic.Bool
}

const idleDrainDelay = 3 * time.Second

var idlePark = func() *idleCtl {
	c := newIdleCtl()
	c.delay = idleDrainDelay
	return c
}()

// drainKey — ключ контекста группы: сессии читают по нему, что пора отдать трафик.
type drainKey struct{}

func isDraining(ctx context.Context) bool {
	f, _ := ctx.Value(drainKey{}).(*atomic.Bool)
	return f != nil && f.Load()
}

func (c *idleCtl) drainFlag(group int) *atomic.Bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.flagLocked(group)
}

func (c *idleCtl) flagLocked(group int) *atomic.Bool {
	f := c.drain[group]
	if f == nil {
		f = &atomic.Bool{}
		c.drain[group] = f
	}
	return f
}

func (c *idleCtl) stopLocked(group int) {
	if cancel := c.cancels[group]; cancel != nil && !c.allowed(group) {
		c.stopped[group] = true
		cancel()
		delete(c.cancels, group)
	}
}

func newIdleCtl() *idleCtl {
	return &idleCtl{drain: map[int]*atomic.Bool{}, stopped: map[int]bool{}, cancels: map[int]context.CancelFunc{}, wake: make(chan struct{})}
}

// Сколько потоков всего и сколько остаётся в простое (первая группа); main
// заполняет после подсчёта групп. keep=0 — одна группа, усыплять нечего.
var idleAllWorkers, idleKeepWorkers atomic.Int32

// activeWorkers — сколько потоков должно работать с учётом паузы.
func (c *idleCtl) activeWorkers() int {
	c.mu.Lock()
	limit := c.limit
	c.mu.Unlock()
	all := int(idleAllWorkers.Load())
	if limit > 0 && limit*workersPerGroup < all {
		return limit * workersPerGroup
	}
	return all
}

func (c *idleCtl) allowed(group int) bool { return c.limit == 0 || group <= c.limit }

// register — группа начинает работу. false: сейчас на паузе, ждать waitWake.
func (c *idleCtl) register(group int, cancel context.CancelFunc) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.allowed(group) {
		c.stopped[group] = true
		return false
	}
	c.flagLocked(group).Store(false)
	c.cancels[group] = cancel
	return true
}

func (c *idleCtl) unregister(group int) {
	c.mu.Lock()
	delete(c.cancels, group)
	c.mu.Unlock()
}

// limitTo оставляет первые n групп (0 — все). false — так и было.
func (c *idleCtl) limitTo(n int) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.limit == n {
		return false
	}
	c.limit = n
	for id := range c.cancels {
		c.flagLocked(id).Store(!c.allowed(id))
		switch {
		case c.allowed(id):
		case c.delay == 0:
			c.stopLocked(id)
		default:
			time.AfterFunc(c.delay, func() {
				c.mu.Lock()
				c.stopLocked(id)
				c.mu.Unlock()
			})
		}
	}
	close(c.wake)
	c.wake = make(chan struct{})
	return true
}

// waitWake — группа закончила работу. true: её останавливали паузой и теперь
// можно запускать заново. false: завершилась сама или клиент выходит.
func (c *idleCtl) waitWake(ctx context.Context, group int) bool {
	c.mu.Lock()
	if !c.stopped[group] {
		c.mu.Unlock()
		return false
	}
	for !c.allowed(group) {
		ch := c.wake
		c.mu.Unlock()
		select {
		case <-ch:
		case <-ctx.Done():
			return false
		}
		c.mu.Lock()
	}
	delete(c.stopped, group)
	c.mu.Unlock()
	return true
}
