package trafficstats

// Стартовые списки (кладутся в базу при первом запуске, дальше меняются командой
// `stats-rules`). Зоны .ru/.su/.рф и так считаются российскими — здесь российские
// сервисы в других зонах и зарубежные, которым явный список нужен в
// комбинированном способе (там список главнее российского IP).

var DefaultRussianDomains = []string{
	// VK, Одноклассники, MAX
	"vk.com", "vk.me", "vk.link", "vkuser.net", "vkuseraudio.net", "vkuservideo.net",
	"userapi.com", "vk-cdn.net", "vk-portal.net", "vkontakte.com", "mycdn.me", "okcdn.ru",
	"odnoklassniki.com", "mail.ru", "imgsmail.ru", "mradx.net",
	// Яндекс
	"yandex.net", "yandex.com", "yastatic.net", "yandex.cloud", "yandexcloud.net",
	"turbopages.org", "naydex.net", "yandex.by", "yandex.kz",
	// магазины, банки, сервисы
	"ozonusercontent.com", "wbstatic.net", "wbbasket.ru", "avito.st", "2gis.com",
	"sberbank.com", "sbrf.ru", "tinkoff.com", "okko.tv", "ivi.tv", "more.tv",
	"kinopoisk.tv", "rutube.tv", "dzen.media",
}

var DefaultForeignDomains = []string{
	// Google / YouTube
	"google.com", "googleapis.com", "gstatic.com", "googlevideo.com", "youtube.com",
	"ytimg.com", "ggpht.com", "googleusercontent.com", "google.ru",
	// Apple, Microsoft
	"apple.com", "icloud.com", "mzstatic.com", "microsoft.com", "windowsupdate.com",
	// Meta, Telegram, прочие
	"whatsapp.net", "whatsapp.com", "facebook.com", "fbcdn.net", "instagram.com",
	"cdninstagram.com", "telegram.org", "t.me", "tiktok.com", "tiktokcdn.com",
	"discord.com", "discord.gg", "netflix.com", "nflxvideo.net", "x.com", "twitter.com",
	"twimg.com", "openai.com", "chatgpt.com", "anthropic.com", "claude.ai",
}
