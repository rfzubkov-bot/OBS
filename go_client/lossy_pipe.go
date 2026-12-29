package main

import (
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// 2.2.64: очередь между DTLS и relay TURN ограничена (идея из MRTT). Раньше очередь была
// без предела: когда relay подвисал, пакеты копились секундами и видео вставало, а потом
// догоняло старыми кадрами. Теперь сверх lossyPipeLimit пакеты отбрасываются: внутри
// WireGuard/DTLS это обычная потеря, TCP приложений сам повторит, а задержка не растёт.
const lossyPipeLimit = 64 * 1024

// 2.2.66 (идея из MRTT): окно защиты от повторов DTLS — 1024 записи вместо 64 по умолчанию.
// Потоки через разные relay VK приходят вперемешку, и запись, опоздавшая больше чем на 64,
// выбрасывалась как «повтор» — потеря на ровном месте. Здесь — для входящих от сервера.
const dtlsReplayWindow = 1024

// lossyPipeDrops — сколько пакетов отброшено за всё время (для журнала).
var lossyPipeDrops atomic.Int64

var errPipeTimeout = timeoutError{}

type timeoutError struct{}

func (timeoutError) Error() string   { return "i/o timeout" }
func (timeoutError) Timeout() bool   { return true }
func (timeoutError) Temporary() bool { return true }
func (timeoutError) Unwrap() error   { return os.ErrDeadlineExceeded }

type lossyQueue struct {
	limit     int
	mu        sync.Mutex
	cond      sync.Cond
	pkts      [][]byte
	size      int
	closed    bool
	rDeadline time.Time
	timer     *time.Timer
}

func newLossyQueue(limit int) *lossyQueue {
	q := &lossyQueue{limit: limit}
	q.cond.L = &q.mu
	return q
}

func (q *lossyQueue) write(b []byte) (int, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.closed {
		return 0, io.ErrClosedPipe
	}
	if q.size+len(b) > q.limit && len(q.pkts) > 0 {
		lossyPipeDrops.Add(1)
		return len(b), nil
	}
	p := make([]byte, len(b))
	copy(p, b)
	q.pkts = append(q.pkts, p)
	q.size += len(p)
	q.cond.Broadcast()
	return len(b), nil
}

func (q *lossyQueue) read(b []byte) (int, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	for len(q.pkts) == 0 {
		if q.closed {
			return 0, io.ErrClosedPipe
		}
		if !q.rDeadline.IsZero() && !time.Now().Before(q.rDeadline) {
			return 0, errPipeTimeout
		}
		q.cond.Wait()
	}
	p := q.pkts[0]
	if len(p) > len(b) {
		return 0, io.ErrShortBuffer
	}
	q.pkts[0] = nil
	q.pkts = q.pkts[1:]
	q.size -= len(p)
	return copy(b, p), nil
}

func (q *lossyQueue) setReadDeadline(t time.Time) {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.rDeadline = t
	if q.timer != nil {
		q.timer.Stop()
		q.timer = nil
	}
	if !t.IsZero() {
		if d := time.Until(t); d > 0 {
			q.timer = time.AfterFunc(d, func() {
				q.mu.Lock()
				q.cond.Broadcast()
				q.mu.Unlock()
			})
		}
	}
	q.cond.Broadcast()
}

func (q *lossyQueue) close() {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.closed = true
	if q.timer != nil {
		q.timer.Stop()
	}
	q.cond.Broadcast()
}

// lossyPipe — один конец пакетной трубы в памяти; запись никогда не блокирует.
type lossyPipe struct {
	in, out *lossyQueue
}

func newLossyPipe(limit int) (*lossyPipe, *lossyPipe) {
	ab, ba := newLossyQueue(limit), newLossyQueue(limit)
	return &lossyPipe{in: ba, out: ab}, &lossyPipe{in: ab, out: ba}
}

func (p *lossyPipe) Read(b []byte) (int, error)  { return p.in.read(b) }
func (p *lossyPipe) Write(b []byte) (int, error) { return p.out.write(b) }
func (p *lossyPipe) ReadFrom(b []byte) (int, net.Addr, error) {
	n, err := p.in.read(b)
	return n, pipeAddr{}, err
}
func (p *lossyPipe) WriteTo(b []byte, _ net.Addr) (int, error) { return p.out.write(b) }
func (p *lossyPipe) Close() error {
	p.in.close()
	p.out.close()
	return nil
}
func (p *lossyPipe) LocalAddr() net.Addr  { return pipeAddr{} }
func (p *lossyPipe) RemoteAddr() net.Addr { return pipeAddr{} }
func (p *lossyPipe) SetReadDeadline(t time.Time) error {
	p.in.setReadDeadline(t)
	return nil
}

// Запись не блокирует, поэтому срок записи не нужен.
func (p *lossyPipe) SetWriteDeadline(time.Time) error { return nil }
func (p *lossyPipe) SetDeadline(t time.Time) error    { return p.SetReadDeadline(t) }

type pipeAddr struct{}

func (pipeAddr) Network() string { return "pipe" }
func (pipeAddr) String() string  { return "pipe" }

