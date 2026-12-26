package main

import "strconv"

// closeOldAWGPort снимает правила iptables, которые оставила AmneziaWG
// (2.2.28–2.2.54): её порт был открыт снаружи. Интерфейс исчезает сам вместе
// со старым процессом сервера.
func closeOldAWGPort(rawPort int) {
	iface, port := "wdttawg", "56010"
	if rawIfaceName == "obsraw0" {
		iface, port = "obsawg", "57010"
	}
	for _, r := range [][]string{
		{"INPUT", "-i", iface, "-j", "DROP"},
		{"INPUT", "-i", iface, "-p", "udp", "--dport", strconv.Itoa(rawPort), "-j", "ACCEPT"},
		{"FORWARD", "-i", iface, "-j", "DROP"},
		{"INPUT", "-p", "udp", "--dport", port, "-j", "ACCEPT"},
	} {
		runCmdSilent("iptables", append(append([]string{"-D"}, r...), "-m", "comment", "--comment", iptRawComment)...)
	}
}
