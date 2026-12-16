package trafficstats

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"math/bits"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"time"
)

// RIPEURL — реестр RIPE NCC: распределённые адреса по странам.
const RIPEURL = "https://ftp.ripe.net/pub/stats/ripencc/delegated-ripencc-latest"

// RIPEMaxAge — как часто обновлять диапазоны РФ.
const RIPEMaxAge = 7 * 24 * time.Hour

// ParseDelegated — IPv4-диапазоны страны cc из формата delegated-* (RIR statistics exchange).
// Строка: registry|cc|type|start|value|date|status[|...]; value для ipv4 — число адресов.
func ParseDelegated(r io.Reader, cc string) ([]netip.Prefix, error) {
	var out []netip.Prefix
	sc := bufio.NewScanner(r)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		line := sc.Text()
		if line == "" || line[0] == '#' {
			continue
		}
		f := strings.Split(line, "|")
		if len(f) < 7 || !strings.EqualFold(f[1], cc) || f[2] != "ipv4" {
			continue
		}
		if st := f[6]; st != "allocated" && st != "assigned" {
			continue
		}
		start, err := netip.ParseAddr(f[3])
		if err != nil || !start.Is4() {
			continue
		}
		count, err := strconv.ParseUint(f[4], 10, 64)
		if err != nil || count == 0 {
			continue
		}
		out = append(out, rangeToPrefixes(v4(start), count)...)
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("в списке нет диапазонов %s", cc)
	}
	return out, nil
}

// rangeToPrefixes делит [start, start+count) на CIDR-блоки (число адресов в
// реестре не всегда степень двойки).
func rangeToPrefixes(start uint32, count uint64) []netip.Prefix {
	var out []netip.Prefix
	cur := uint64(start)
	end := cur + count
	if end > 1<<32 {
		end = 1 << 32
	}
	for cur < end {
		size := uint64(1) << bits.TrailingZeros32(uint32(cur))
		if cur == 0 {
			size = 1 << 32
		}
		for size > end-cur {
			size >>= 1
		}
		a := uint32(cur)
		addr := netip.AddrFrom4([4]byte{byte(a >> 24), byte(a >> 16), byte(a >> 8), byte(a)})
		out = append(out, netip.PrefixFrom(addr, 32-bits.TrailingZeros64(size)))
		cur += size
	}
	return out
}

// FetchRussianNets скачивает реестр RIPE и возвращает диапазоны RU.
func FetchRussianNets(ctx context.Context) ([]netip.Prefix, error) {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, RIPEURL, nil)
	if err != nil {
		return nil, err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("RIPE ответил %s", resp.Status)
	}
	return ParseDelegated(io.LimitReader(resp.Body, 64<<20), "RU")
}
