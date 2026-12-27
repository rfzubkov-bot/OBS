package main

import (
	"context"
	"log"
)

// tunSwapCh — приложение поднимает новый TUN и сейчас передаст его fd.
var tunSwapCh = make(chan struct{}, 1)

// tunSwapLoop принимает новые TUN на ходу.
func tunSwapLoop(ctx context.Context, d *Dispatcher, sock string) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-tunSwapCh:
		}
		f, err := recvTunFD(sock)
		if err != nil {
			log.Printf("[RAW] Новый TUN не получен: %v", err)
			continue
		}
		d.SwapTUN(f)
		log.Println("[RAW] TUN заменён без переподключения")
	}
}
