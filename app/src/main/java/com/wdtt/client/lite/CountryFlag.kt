package com.wdtt.client.lite

/**
 * Флаг страны сервера по названию профиля (2.1.8): «OBS · Finland» → 🇫🇮.
 * Страну узнаём только из названия — без запросов к сторонним сервисам. Не
 * узнали — флага нет. Если в названии уже есть флаг, второй не добавляем.
 */
object CountryFlag {

    // Основа слова (рус./англ., нижний регистр) или город → код ISO 3166.
    private val STEMS: List<Pair<String, String>> = listOf(
        "нидерланд" to "NL", "голланд" to "NL", "netherland" to "NL", "holland" to "NL", "амстердам" to "NL", "amsterdam" to "NL",
        "финлянд" to "FI", "finland" to "FI", "хельсинк" to "FI", "helsinki" to "FI",
        "герман" to "DE", "germany" to "DE", "deutschland" to "DE", "франкфурт" to "DE", "frankfurt" to "DE", "берлин" to "DE", "berlin" to "DE",
        "франци" to "FR", "france" to "FR", "париж" to "FR", "paris" to "FR",
        "швеци" to "SE", "sweden" to "SE", "стокгольм" to "SE", "stockholm" to "SE",
        "норвеги" to "NO", "norway" to "NO",
        "дани" to "DK", "denmark" to "DK",
        "польш" to "PL", "poland" to "PL", "варшав" to "PL", "warsaw" to "PL",
        "латви" to "LV", "latvia" to "LV", "рига" to "LV", "riga" to "LV",
        "литв" to "LT", "lithuania" to "LT", "вильнюс" to "LT", "vilnius" to "LT",
        "эстони" to "EE", "estonia" to "EE", "таллин" to "EE", "tallinn" to "EE",
        "чехи" to "CZ", "czech" to "CZ", "прага" to "CZ", "prague" to "CZ",
        "австри" to "AT", "austria" to "AT", "вена" to "AT", "vienna" to "AT",
        "швейцари" to "CH", "switzerland" to "CH", "цюрих" to "CH", "zurich" to "CH",
        "итали" to "IT", "italy" to "IT", "милан" to "IT", "milan" to "IT",
        "испани" to "ES", "spain" to "ES", "мадрид" to "ES", "madrid" to "ES",
        "португали" to "PT", "portugal" to "PT",
        "румыни" to "RO", "romania" to "RO", "болгари" to "BG", "bulgaria" to "BG",
        "венгри" to "HU", "hungary" to "HU", "серби" to "RS", "serbia" to "RS",
        "молдов" to "MD", "moldova" to "MD", "грузи" to "GE", "georgia" to "GE", "тбилиси" to "GE",
        "армени" to "AM", "armenia" to "AM", "ереван" to "AM",
        "казахстан" to "KZ", "kazakhstan" to "KZ", "алматы" to "KZ", "астана" to "KZ",
        "турци" to "TR", "turkey" to "TR", "turkiye" to "TR", "стамбул" to "TR", "istanbul" to "TR",
        "израил" to "IL", "israel" to "IL",
        "оаэ" to "AE", "emirates" to "AE", "дубай" to "AE", "dubai" to "AE",
        "великобритан" to "GB", "британи" to "GB", "англи" to "GB", "britain" to "GB", "england" to "GB", "лондон" to "GB", "london" to "GB",
        "ирланди" to "IE", "ireland" to "IE",
        "сша" to "US", "америк" to "US", "america" to "US",
        "канад" to "CA", "canada" to "CA",
        "япони" to "JP", "japan" to "JP", "токио" to "JP", "tokyo" to "JP",
        "сингапур" to "SG", "singapore" to "SG", "гонконг" to "HK", "hong" to "HK",
        "росси" to "RU", "russia" to "RU", "москв" to "RU", "moscow" to "RU", "петербург" to "RU", "саранск" to "RU",
        "беларус" to "BY", "belarus" to "BY", "минск" to "BY",
    )

    // Коды как отдельное слово, только заглавными: «OBS NL», «DE-1».
    private val CODES = setOf(
        "NL", "FI", "DE", "FR", "SE", "NO", "DK", "PL", "LV", "LT", "EE", "CZ", "AT", "CH", "IT", "ES",
        "PT", "RO", "BG", "HU", "RS", "MD", "GE", "AM", "KZ", "TR", "IL", "AE", "GB", "UK", "IE", "US",
        "USA", "CA", "JP", "SG", "HK", "RU", "BY",
    )

    fun code(name: String): String? {
        val tokens = name.split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        for (t in tokens) {
            if (t in CODES) return when (t) { "UK" -> "GB"; "USA" -> "US"; else -> t }
        }
        for (t in tokens) {
            val low = t.lowercase()
            STEMS.firstOrNull { (stem, _) -> low.startsWith(stem) }?.let { return it.second }
        }
        return null
    }

    fun emoji(code: String): String {
        val c = code.uppercase()
        if (c.length != 2 || !c.all { it in 'A'..'Z' }) return ""
        return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
    }

    /** В названии уже есть флаг (пара региональных символов). */
    fun hasFlag(name: String): Boolean = name.codePoints().anyMatch { it in 0x1F1E6..0x1F1FF }

    /** «🇫🇮 OBS · Finland»; страну не узнали или флаг уже есть — название как было. */
    fun withFlag(name: String): String {
        if (name.isBlank() || hasFlag(name)) return name
        val code = code(name) ?: return name
        return "${emoji(code)} $name"
    }
}
