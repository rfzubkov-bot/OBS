package com.wdtt.client

import androidx.compose.runtime.collectAsState
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wdtt.client.ui.AppRoot
import com.wdtt.client.ui.theme.ArdttTheme
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val batteryLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        checkAndRequestBattery()
    }

    /** VPN consent lives on the Activity so it survives tab switches. */
    @Volatile
    private var pendingAfterVpnGranted: (() -> Unit)? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val cont = pendingAfterVpnGranted
        pendingAfterVpnGranted = null
        if (cont == null) return@registerForActivityResult
        if (android.net.VpnService.prepare(this) == null) {
            cont()
        } else {
            TunnelManager.cancelConnectingIfNeeded()
            Toast.makeText(this, "Разрешение на VPN не выдано.", Toast.LENGTH_SHORT).show()
        }
    }

    fun prepareVpnThen(onGranted: () -> Unit) {
        val vpnIntent = android.net.VpnService.prepare(this)
        if (vpnIntent != null) {
            pendingAfterVpnGranted = onGranted
            vpnPermissionLauncher.launch(vpnIntent)
        } else {
            onGranted()
        }
    }

    companion object {
        private const val PROMPTS_PREFS = "obs_prompts"
        private const val KEY_BATTERY_ASKED = "battery_asked"
        var activeActivities = 0
        var isForeground: Boolean
            get() = activeActivities > 0
            @Suppress("UNUSED_PARAMETER") set(value) {}

        var currentActivity: MainActivity? = null

        /** Link or file opened from outside (qwdtt://, .qwdtt, .conf), waiting for import. */
        val pendingFileUri = mutableStateOf<Uri?>(null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        when (intent?.action) {
            AppShortcuts.ACTION_START_TUNNEL -> {
                if (!TunnelManager.running.value && !TunnelManager.isConnecting.value) {
                    prepareVpnThen { TunnelControl.startFromSavedSettings(applicationContext) }
                }
            }
            AppShortcuts.ACTION_STOP_TUNNEL -> TunnelControl.stop(applicationContext, "ярлык «Отключить»")
            Intent.ACTION_VIEW -> intent.data?.let { pendingFileUri.value = it }
            com.wdtt.client.lite.FailureReport.ACTION_SHARE_LOGS -> com.wdtt.client.servers.DeployLogExport.launchShare(this)
        }
    }

    override fun onStart() {
        super.onStart()
        activeActivities++
        currentActivity = this
        ManlCaptchaWebViewManager.checkAndShowPendingCaptcha(this)
        VkAuthWebViewManager.checkAndShowPendingAuth(this)
    }

    override fun onStop() {
        super.onStop()
        activeActivities--
        if (currentActivity == this) currentActivity = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Разрешения спрашиваем при запуске приложения, не при повороте экрана.
        if (savedInstanceState == null) checkAndRequestNotifications()
        handleIncomingIntent(intent)
        // 2.2.71: профиль WARP по умолчанию (один раз, в фоне).
        if (savedInstanceState == null) lifecycleScope.launch { runCatching { com.wdtt.client.lite.WarpDefault.ensure(applicationContext) } }
        if (savedInstanceState == null) lifecycleScope.launch { runCatching { ProfilesStore(applicationContext).refreshDueSubscriptions() } }

        setContent {
            val settingsStore = remember { SettingsStore(this) }
            // Тема из «Настройки → Оформление»; по умолчанию — как в телефоне.
            val theme by androidx.compose.runtime.remember { settingsStore.themeMode }.collectAsState("system")
            ArdttTheme(themeMode = theme) {
                AppRoot(settingsStore = settingsStore)
            }
        }
    }

    private fun checkAndRequestNotifications() {
        NotificationHelper.ensureTunnelChannel(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            checkAndRequestBattery()
        }
    }

    /**
     * Работа в фоне (без оптимизации батареи) — спрашиваем один раз после установки:
     * отказ пользователя запоминаем и больше не переспрашиваем при каждом запуске.
     */
    private fun checkAndRequestBattery() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        val prompts = getSharedPreferences(PROMPTS_PREFS, MODE_PRIVATE)
        if (prompts.getBoolean(KEY_BATTERY_ASKED, false)) return
        prompts.edit().putBoolean(KEY_BATTERY_ASKED, true).apply()
        run {
            try {
                batteryLauncher.launch(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (_: Exception) {
                // The system dialog is not available on this device.
            }
        }
    }
}
