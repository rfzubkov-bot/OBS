package com.wdtt.client.lite

/**
 * Connection power shown to the user. The number of tunnel workers stays internal:
 * the interface never shows it (see CLAUDE.md, «Тексты интерфейса»).
 */
enum class PowerLevel(val title: String, val description: String, internal val workers: Int) {
    Stable(
        "Стабильный",
        "Устойчивое соединение с низкой нагрузкой на батарею и сервер.\n" +
            "Подходит для комфортного просмотра видео в качестве 1080p.",
        9,
    ),
    Balanced(
        "Сбалансированный",
        "Оптимальное соотношение скорости и нагрузки при среднем расходе батареи.\n" +
            "Подходит для комфортного просмотра видео в качестве 1440p.",
        18,
    ),
    Maximum(
        "Максимальный",
        "Наибольшая скорость при повышенной нагрузке на батарею и сервер.\n" +
            "Подходит для комфортного просмотра видео в качестве 4K.",
        // 2.1.6: 36 streams (4 groups, 2 VK Teams calls) instead of 162. 162 gave
        // ~12 %/h battery, up to 72 % CPU, relay quota 486 and a client that did not
        // exit in time on stop (logs 08–10.12), with no visible speed gain over 36.
        36,
    );

    companion object {
        val Default = Balanced
        fun fromIndex(index: Int): PowerLevel = entries.getOrElse(index) { Default }
    }
}
