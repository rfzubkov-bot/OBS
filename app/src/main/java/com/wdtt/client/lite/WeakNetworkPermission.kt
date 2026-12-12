package com.wdtt.client.lite

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

/** READ_PHONE_STATE: the network type for «Пауза при слабой сети». */
object WeakNetworkPermission {
    fun granted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
}
