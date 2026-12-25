package com.wdtt.client.lite

import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Скорость, пинг и сигнал за последние 3 часа для графиков; только в памяти. */
object LinkHistory {
    data class Sample(
        val atMs: Long,
        val downMbit: Float,
        val upMbit: Float,
        /** null — пинга не было. */
        val pingMs: Long?,
        /** Сигнал мобильной сети, дБм; null — телефон его не сообщает. */
        val dbm: Int?,
    )

    const val KEEP_MS = 3 * 60 * 60_000L
    const val STEP_MS = 10_000L
    /** Статистики не было дольше — туннель не работал: линия графика прерывается. */
    const val GAP_MS = 150_000L
    /** Go-клиент считает мегабайты по 1024 × 1024 байт. */
    private const val MBIT_PER_MB = 8.388608

    private val _samples = MutableStateFlow<List<Sample>>(emptyList())
    val samples: StateFlow<List<Sample>> = _samples

    private var lastAt = 0L
    private var lastDown = 0.0
    private var lastUp = 0.0

    /** Свежая статистика Go-клиента. Счётчики запуска начинаются с нуля — убыль значит новый запуск. */
    @Synchronized
    fun onStats(nowMs: Long, downMb: Double?, upMb: Double?, pingMs: Long, dbm: () -> Int?) {
        if (downMb == null || upMb == null) return
        val passed = nowMs - lastAt
        if (passed in 0 until STEP_MS) return
        if (lastAt > 0 && passed in STEP_MS..GAP_MS) {
            fun rate(now: Double, before: Double) =
                ((if (now >= before) now - before else now) * MBIT_PER_MB * 1000 / passed).toFloat()
            val s = Sample(nowMs, rate(downMb, lastDown), rate(upMb, lastUp), pingMs.takeIf { it > 0 }, dbm())
            _samples.value = (_samples.value + s).dropWhile { nowMs - it.atMs > KEEP_MS }
        }
        lastAt = nowMs; lastDown = downMb; lastUp = upMb
    }

    @Synchronized
    internal fun clear() {
        _samples.value = emptyList()
        lastAt = 0L
    }

    /** Сигнал SIM-карты с мобильными данными; разрешение не нужно, Android 10+. */
    fun readDbm(context: Context): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val base = context.getSystemService(TelephonyManager::class.java) ?: return null
            val sub = SubscriptionManager.getDefaultDataSubscriptionId()
            val tm = if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(sub) else base
            tm.signalStrength?.cellSignalStrengths?.map { it.dbm }?.firstOrNull { it in -150..-20 }
        }.getOrNull()
    }
}
