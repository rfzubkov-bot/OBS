package main

import "testing"

func TestTurnCredsRejected(t *testing.T) {
	if !turnCredsRejected("turn allocate: allocate error response (error 401: unauthorized)") {
		t.Fatal("401 должен обновлять ключи")
	}
	if turnCredsRejected("поток не отвечает 8 с") {
		t.Fatal("тишина не повод менять ключи")
	}
}
