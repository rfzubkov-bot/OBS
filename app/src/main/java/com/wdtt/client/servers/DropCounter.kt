package com.wdtt.client.servers

import android.content.Context

/**
 * 3.0.7: «сбросить» счётчик обрывов на телефоне админа. Сервер хранит обрывы за последние сутки,
 * поэтому сброс — это запомненное число, которое вычитается; через сутки после сброса старые
 * обрывы выпадают из окна сами, и вычитать нечего.
 */
object DropCounter {
    private const val PREFS = "obs_drop_counter"
    private const val DAY_MS = 24 * 3600_000L

    /** Сколько показывать и какая база остаётся: старые обрывы выпадают из суток — база тает. */
    internal fun since(current: Int, base: Int, ageMs: Long): Pair<Int, Int> {
        if (ageMs >= DAY_MS) return current to 0
        val kept = minOf(base, current)
        return (current - kept) to kept
    }

    fun reset(context: Context, serverId: String, drops: Map<String, Int>, now: Long = System.currentTimeMillis()) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = p.edit()
        p.all.keys.filter { it.startsWith("$serverId/") }.forEach { e.remove(it) }
        e.putLong("$serverId/at", now)
        drops.forEach { (device, n) -> e.putInt("$serverId/d/$device", n) }
        e.apply()
    }

    fun resetAt(context: Context, serverId: String): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("$serverId/at", 0L)

    /** Обрывы по устройствам с учётом сброса. */
    fun apply(context: Context, serverId: String, drops: Map<String, Int>, now: Long = System.currentTimeMillis()): Map<String, Int> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = p.getLong("$serverId/at", 0L)
        if (at == 0L) return drops
        val e = p.edit()
        val result = drops.mapValues { (device, n) ->
            val base = p.getInt("$serverId/d/$device", 0)
            val (shown, kept) = since(n, base, now - at)
            if (kept != base) e.putInt("$serverId/d/$device", kept)
            shown
        }
        e.apply()
        return result
    }
}
