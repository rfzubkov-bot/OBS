package main

// Отдельная установка рядом с другим WDTT на том же сервере (-instance obs):
// свои интерфейсы, подсети, таблицы nft, комментарии iptables и таблица WARP,
// чтобы два сервера не мешали друг другу.

var (
	subnetWG      = "10.66"
	subnetRaw     = "10.70"
	nftPrefix     = "wdtt"
	iptComment    = "WDTT_MANAGED"
	iptRawComment = "WDTT_RAW_MANAGED"
	instanceName  = ""
)

func applyInstance(name string) {
	instanceName = name
	if name == "" || name == "wdtt" {
		return
	}
	subnetWG = "10.67"
	subnetRaw = "10.71"
	nftPrefix = "obs"
	iptComment = "OBS_MANAGED"
	iptRawComment = "OBS_RAW_MANAGED"
	wgIfaceName = "obs0"
	wgServerAddr = "10.67.66.1"
	wgServerCIDR = wgServerAddr + "/16"
	rawIfaceName = "obsraw0"
	rawServerAddr = "10.71.66.1"
	rawServerCIDR = rawServerAddr + "/16"
	awgIfaceName = "obsawg"
	awgServerIP = "10.78.0.1"
	warpIfaceName = "obswarp"
	warpTable = "2409"
	warpRulePref = "2409"
	warpSelfPref = "2406"
}
