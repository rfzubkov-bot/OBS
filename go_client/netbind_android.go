//go:build android

package main

/*
#include <dlfcn.h>
#include <stdint.h>

typedef int (*setsocknetwork_fn)(uint64_t, int);

// android_setsocknetwork (libandroid, API 23+) ищется при запуске: библиотека собирается
// под API 21, где объявления нет.
static int obs_setsocknetwork(uint64_t handle, int fd) {
	static setsocknetwork_fn fn = 0;
	static int tried = 0;
	if (!tried) {
		tried = 1;
		void *lib = dlopen("libandroid.so", RTLD_NOW);
		if (lib) fn = (setsocknetwork_fn)dlsym(lib, "android_setsocknetwork");
	}
	if (!fn) return -2;
	return fn(handle, fd);
}
*/
import "C"

import (
	"errors"
	"fmt"
)

func bindFDToNetwork(handle uint64, fd uintptr) error {
	r, err := C.obs_setsocknetwork(C.uint64_t(handle), C.int(fd))
	switch {
	case r == 0:
		return nil
	case r == -2:
		return errors.New("привязка к сети: android_setsocknetwork недоступна")
	default:
		return fmt.Errorf("привязка к сети: %v", err)
	}
}
