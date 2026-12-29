//go:build !android

package main

// Вне Android привязки к сети нет: сокеты идут по сети по умолчанию.
func bindFDToNetwork(handle uint64, fd uintptr) error { return nil }
