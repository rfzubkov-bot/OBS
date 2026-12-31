package main

// 3.0.8: лимит трафика и скорости на ключ.

import (
	"net"
	"sync"
	"sync/atomic"
	"time"
)

// quotaExceeded — израсходован лимит трафика (приём и отдача вместе) с последнего сброса.
func quotaExceeded(e *PasswordEntry) bool {
	return e != nil && e.QuotaBytes > 0 && quotaUsed(e) >= e.QuotaBytes
}

func quotaUsed(e *PasswordEntry) int64 {
	return max(e.DownBytes+e.UpBytes-e.QuotaBase, 0)
}

// keyBlocked — ключ отключён владельцем или израсходовал лимит.
func keyBlocked(e *PasswordEntry) bool { return e.IsDeactivated || quotaExceeded(e) }

// enforceQuotasLocked разрывает соединения ключей, израсходовавших лимит (под dbMutex).
func enforceQuotasLocked() {
	for pass, e := range db.Passwords {
		if quotaExceeded(e) {
			disconnectCredentialConnections(pass)
		}
	}
}

// pacer выдаёт паузы, чтобы отправлять не быстрее заданной скорости, с запасом pacerBurst.
type pacer struct {
	mu   sync.Mutex
	next time.Time
}

const pacerBurst = 250 * time.Millisecond

// delay — сколько подождать перед n байтами при скорости rate байт/с.
func (p *pacer) delay(n int, rate int64, now time.Time) time.Duration {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.next.Before(now.Add(-pacerBurst)) {
		p.next = now.Add(-pacerBurst)
	}
	p.next = p.next.Add(time.Duration(int64(n) * int64(time.Second) / rate))
	return p.next.Sub(now)
}

type keyLimit struct {
	rate atomic.Int64 // байт/с, 0 — без ограничения
	up   pacer
	down pacer
}

var keyLimits sync.Map // пароль -> *keyLimit; общий на все потоки ключа

// setKeySpeed задаёт скорость в Мбит/с; действует и на открытые соединения.
func setKeySpeed(password string, mbit int) *keyLimit {
	v, _ := keyLimits.LoadOrStore(password, &keyLimit{})
	l := v.(*keyLimit)
	l.rate.Store(int64(mbit) * 125000)
	return l
}

// limitedConn придерживает пакеты клиента под скорость ключа.
type limitedConn struct {
	net.Conn
	l *keyLimit
}

// Служебные пакеты (keepalive) не задерживаются.
const unpacedBytes = 64

func (c *limitedConn) pace(p *pacer, n int) {
	if rate := c.l.rate.Load(); rate > 0 && n > unpacedBytes {
		if d := p.delay(n, rate, time.Now()); d > 0 {
			time.Sleep(d)
		}
	}
}

func (c *limitedConn) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	c.pace(&c.l.up, n)
	return n, err
}

func (c *limitedConn) Write(b []byte) (int, error) {
	c.pace(&c.l.down, len(b))
	return c.Conn.Write(b)
}

// limitConn оборачивает соединение ключа; главный пароль не ограничивается.
// Обёртка ставится и без лимита: скорость можно задать, не разрывая соединение.
func limitConn(conn net.Conn, password string) net.Conn {
	dbMutex.Lock()
	defer dbMutex.Unlock()
	e := db.Passwords[password]
	if e == nil {
		return conn
	}
	return &limitedConn{Conn: conn, l: setKeySpeed(password, e.SpeedMbit)}
}
