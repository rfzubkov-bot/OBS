package com.wdtt.client.lite

import android.content.Context
import android.widget.Toast
import com.wdtt.client.WhitelistProbe
import com.wdtt.client.ConnectionProfile

/**
 * 2.2.65: WARP (Cloudflare) при белых списках не подключается — журналы «Нидерланды» 29.12:
 * пользователь выбирал WARP, регистрация не проходила, и VPN оставался выключен. Пока белые
 * списки подтверждены, выбор WARP не применяется: остаётся прошлый профиль.
 */
object WarpGuard {
    internal fun blocks(isWarp: Boolean, status: WhitelistProbe.Status): Boolean =
        isWarp && status == WhitelistProbe.Status.WHITELIST

    /** true — выбор отменён (сообщение показано). */
    fun refuse(context: Context, profile: ConnectionProfile): Boolean {
        if (!blocks(profile.isWarp, WhitelistProbe.status.value)) return false
        RawLog.add("[ПРОФИЛЬ] WARP не выбран: у оператора белые списки, Cloudflare недоступен")
        Toast.makeText(context, "WARP не работает при белых списках — профиль не изменён.", Toast.LENGTH_LONG).show()
        return true
    }
}
