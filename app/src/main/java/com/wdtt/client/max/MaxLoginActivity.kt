// SPDX-License-Identifier: GPL-3.0-only
// Чтение сессии web.max.ru — по MRTT (github.com/ttrroyy/MRTT, MaxOwnerDialog.kt, GPL-3.0), 2.2.13.
package com.wdtt.client.max

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Вход в MAX: web.max.ru в WebView. Пользователь входит (номер и SMS самого MAX) и открывает
 * групповой чат — из страницы берутся токен сессии, deviceId и номер группы, и
 * [PersonalMax.bind] сохраняет их зашифрованными. Окно закрывается само.
 */
class MaxLoginActivity : ComponentActivity() {

    private var saved = false
    /** Группу создаём один раз за окно — чтобы при сбое не наплодить чатов. */
    private var groupTried = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        active = this
        val status = TextView(this).apply {
            setPadding(32, 48, 32, 24)
            textSize = 15f
            text = "Войдите в свой аккаунт MAX — группу для звонка OBS создаст сам и закроет это окно."
        }
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val host = request.url.host.orEmpty()
                    return !(host == "max.ru" || host.endsWith(".max.ru") || host.endsWith(".oneme.ru"))
                }
            }
            loadUrl(MAX_WEB)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (!saved) {
                    delay(2_000)
                    val response = withTimeoutOrNull(4_000) {
                        suspendCancellableCoroutine<String?> { waiter ->
                            web.evaluateJavascript(READ_SESSION) { if (waiter.isActive) waiter.resume(it) }
                        }
                    }
                    val session = runCatching { JSONObject(response.orEmpty()) }.getOrNull() ?: continue
                    val token = session.optString("token")
                    val device = session.optString("device")
                    if (token.length !in 32..8192 || token.any(Char::isWhitespace)) continue
                    if (device.length !in 4..128 || device.any(Char::isWhitespace)) continue
                    // 2.2.14: открытый чат — берём его; иначе OBS сам создаёт группу «OBS» для звонка.
                    var group = PersonalMax.groupFromUrl(session.optString("url"))
                    if (group == null && groupTried) continue
                    if (group == null) {
                        groupTried = true
                        status.text = "Вход выполнен. Создаю группу «${PersonalMax.GROUP_TITLE}» для звонка…"
                        group = runCatching { PersonalMax(applicationContext).createGroup(token, device) }
                            .onFailure { com.wdtt.client.lite.RawLog.add("[MAX] Группу для звонка создать не удалось: ${it.message}") }
                            .onFailure { status.text = "Не удалось создать группу (${it.message}). Создайте групповой чат в MAX сами или откройте существующий." }
                            .getOrNull()
                        if (group == null) continue
                    }
                    status.text = "Группа найдена — сохраняю…"
                    val account = JSONObject().put("transport", "web").put("group_id", group)
                        .put("token", token).put("device_id", device)
                    val result = runCatching { PersonalMax(applicationContext).bind(account) }
                    saved = true
                    pendingLogin.getAndSet(null)?.complete(result.map { })
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        if (active === this) active = null
        if (!saved) pendingLogin.getAndSet(null)?.complete(Result.failure(IllegalStateException("Вход в MAX отменён")))
        super.onDestroy()
    }

    companion object {
        private const val MAX_WEB = "https://web.max.ru"
        private const val TIMEOUT_MS = 10 * 60_000L
        private val mutex = Mutex()
        private val pendingLogin = AtomicReference<CompletableDeferred<Result<Unit>>?>(null)
        @Volatile private var active: Activity? = null

        /** Открыть вход в MAX и дождаться привязки. */
        suspend fun login(context: Context): Result<Unit> = mutex.withLock {
            val deferred = CompletableDeferred<Result<Unit>>()
            pendingLogin.getAndSet(deferred)?.cancel()
            try {
                // 2.2.17: из экрана настроек — в той же задаче, чтобы после входа вернуться в настройки.
                val intent = Intent(context, MaxLoginActivity::class.java)
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                withTimeout(TIMEOUT_MS) { deferred.await() }
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                pendingLogin.set(null)
                runCatching { active?.finish() }
            }
        }

        private val READ_SESSION = """
            (() => {
                if (location.origin !== '$MAX_WEB') return {};
                const parse = value => { try { return JSON.parse(value); } catch { return value; } };
                const auth = parse(localStorage.getItem('__oneme_auth'));
                if (typeof auth?.token !== 'string') return {};
                const keys = ['__oneme_device_id', '__oneme_deviceId', 'oneme_device_id', 'deviceId', 'device_id', 'deviceID'];
                const fields = value => [value?.deviceId, value?.device_id, value?.deviceID, value?.device?.id];
                const candidates = [...fields(auth)];
                for (const key of keys) {
                    const value = parse(localStorage.getItem(key));
                    candidates.push(value, ...fields(value));
                }
                for (const key of Object.keys(localStorage)) {
                    if (key.startsWith('__oneme_')) candidates.push(...fields(parse(localStorage.getItem(key))));
                }
                const device = candidates.find(value => typeof value === 'string' && /^[^\s]{4,128}${'$'}/.test(value));
                return {url: location.href, token: auth.token, device};
            })()
        """.trimIndent()
    }
}
