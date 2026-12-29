package main

import (
	"context"
	"log"
	"net"
	"sync/atomic"
	"time"
)

// 2.2.65: сети нет («network is unreachable») — потоки не перебирают попытки TURN раз в 5 с,
// а ждут, пока у телефона снова появится маршрут в сеть. Журналы «Нидерланды» 29.12: S942B
// сделал 50 попыток подряд без сети, все потоки разом, и журнал забивался ошибками.
//
// Проверка маршрута ничего не отправляет: «подключение» UDP-сокета только спрашивает у ядра
// маршрут до адреса. Сокет создаётся так же, как сокеты потоков (netbind.go): с привязкой
// к мобильной сети, если туннель идёт через неё.

const netWaitPoll = time.Second

var (
	// netWaiting — сколько потоков сейчас ждут сеть; первый пишет в журнал.
	netWaiting  atomic.Int32
	netWaitFrom atomic.Int64 // unix ms начала ожидания
)

// routeProbeAddrs — адреса только для вопроса ядру о маршруте; пакеты туда не уходят.
var routeProbeAddrs = [][2]string{{"udp4", "8.8.8.8:53"}, {"udp6", "[2001:4860:4860::8888]:53"}}

// routeAvailable — есть ли у телефона маршрут в интернет.
var routeAvailable = func() bool {
	for _, a := range routeProbeAddrs {
		d := boundDialer(net.Dialer{Timeout: time.Second})
		c, err := d.Dial(a[0], a[1])
		if err == nil {
			c.Close()
			return true
		}
	}
	return false
}

// waitRoute ждёт маршрут в сеть. false — процесс останавливают.
func waitRoute(ctx context.Context) bool {
	if routeAvailable() {
		return true
	}
	if netWaiting.Add(1) == 1 {
		netWaitFrom.Store(time.Now().UnixMilli())
		log.Printf("[СЕТЬ] Сети нет — потоки ждут её возврата без попыток подключения")
	}
	defer func() {
		if netWaiting.Add(-1) == 0 {
			if from := netWaitFrom.Swap(0); from != 0 && ctx.Err() == nil {
				log.Printf("[СЕТЬ] Сеть вернулась через %d с — подключаю потоки", int(time.Since(time.UnixMilli(from)).Seconds()))
			}
		}
	}()
	t := time.NewTicker(netWaitPoll)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return false
		case <-t.C:
			if routeAvailable() {
				return true
			}
		}
	}
}
