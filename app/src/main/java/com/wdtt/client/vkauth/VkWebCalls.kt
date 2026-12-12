package com.wdtt.client.vkauth

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Creates VK calls the way the VK website does it:
 *  1. cookies of the signed-in account → POST login.vk.ru/?act=web_token → web token (~20 min);
 *  2. web token → POST web.api.vk.ru/method/calls.start → join link.
 * The token request needs the cookies VK sets for login.vk.ru, so they are taken for
 * that exact address. When the plain request gets no token, the same request runs
 * inside a hidden WebView on vk.ru, where the browser adds every cookie itself.
 */
object VkWebCalls {
    private const val APP_ID = "6287487"
    private const val API_V = "5.282"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

    data class Token(val value: String, val domain: String, val expiresAtMs: Long)

    /** Answer to a VK «not a robot» check, sent with the repeated calls.start. */
    data class CaptchaAnswer(val sid: String, val successToken: String, val ts: String, val attempt: String)

    sealed interface Start {
        data class Ok(val hash: String) : Start
        /** VK asks for the «not a robot» check before creating the call. */
        data class Captcha(val redirectUri: String, val sid: String, val ts: String, val attempt: String) : Start
        data class Fail(val failure: CallHashFailure, val detail: String) : Start
    }

    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun parseToken(text: String, domain: String): Token? {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val data = json.optJSONObject("data") ?: return null
        val t = data.optString("access_token")
        if (t.isBlank()) return null
        val exp = data.optLong("expires", 0L).takeIf { it > 0 }?.times(1000)
            ?: (System.currentTimeMillis() + 15 * 60_000L)
        return Token(t, domain, exp)
    }

    /** Web token over plain HTTP with the WebView cookies. Returns the token or why not. */
    suspend fun token(context: Context): Pair<Token?, String> = withContext(Dispatchers.IO) {
        val reasons = mutableListOf<String>()
        for (domain in listOf("vk.ru", "vk.com")) {
            val cookies = CookieManager.getInstance().getCookie("https://login.$domain/").orEmpty()
            if (!cookies.contains("remixsid") && !cookies.contains("p=")) {
                reasons += "$domain: no session cookies"
                continue
            }
            try {
                val req = Request.Builder()
                    .url("https://login.$domain/?act=web_token")
                    .post(FormBody.Builder().add("version", "1").add("app_id", APP_ID).build())
                    .header("Cookie", cookies)
                    .header("User-Agent", DESKTOP_UA)
                    .header("Origin", "https://$domain")
                    .header("Referer", "https://$domain/")
                    .header("Accept", "*/*")
                    .build()
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    parseToken(text, domain)?.let { return@withContext it to "http $domain" }
                    reasons += "$domain: http=${resp.code} ${text.take(120).replace('\n', ' ')}"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                reasons += "$domain: ${t.javaClass.simpleName} ${t.message.orEmpty().take(80)}"
            }
        }
        null to reasons.joinToString("; ")
    }

    /** The same token request made by vk.ru itself in a hidden WebView. */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun tokenInWebView(context: Context): Pair<Token?, String> {
        val result = CompletableDeferred<String>()
        var webView: WebView? = null
        val main = Handler(Looper.getMainLooper())
        withContext(Dispatchers.Main) {
            val wv = WebView(context.applicationContext)
            webView = wv
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.userAgentString = DESKTOP_UA
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
            wv.addJavascriptInterface(object {
                @JavascriptInterface
                fun done(text: String) { result.complete(text) }
            }, "ObsBridge")
            var fired = false
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    if (fired || url == null || !url.contains("vk.")) return
                    fired = true
                    val domain = if (url.contains("vk.com")) "vk.com" else "vk.ru"
                    view.evaluateJavascript(
                        """
                        (function(){
                          fetch('https://login.$domain/?act=web_token', {method:'POST', credentials:'include',
                            headers:{'Content-Type':'application/x-www-form-urlencoded'},
                            body:'version=1&app_id=$APP_ID'})
                          .then(function(r){return r.text();})
                          .then(function(t){ObsBridge.done('$domain|'+t);})
                          .catch(function(e){ObsBridge.done('$domain|ERR '+e);});
                        })();
                        """.trimIndent(), null,
                    )
                }
            }
            wv.loadUrl("https://vk.ru/")
        }
        val text = withTimeoutOrNull(25_000) { result.await() }
        main.post { runCatching { webView?.stopLoading(); webView?.destroy() } }
        if (text == null) return null to "webview: timeout"
        val domain = text.substringBefore('|')
        val body = text.substringAfter('|')
        return parseToken(body, domain)?.let { it to "webview $domain" }
            ?: (null to "webview $domain: ${body.take(120).replace('\n', ' ')}")
    }

    /** calls.start with the web token, the way vk.ru calls it. */
    suspend fun start(token: Token, captcha: CaptchaAnswer? = null): Start = withContext(Dispatchers.IO) {
        val hosts = listOf("web.api.${token.domain}", "api.${token.domain}")
        var last: Start? = null
        for (host in hosts) {
            try {
                val body = FormBody.Builder()
                    .add("access_token", token.value)
                    .add("v", API_V)
                    .apply {
                        captcha?.let {
                            add("captcha_sid", it.sid)
                            add("success_token", it.successToken)
                            add("captcha_ts", it.ts)
                            add("captcha_attempt", it.attempt)
                            add("captcha_key", "")
                        }
                    }
                    .build()
                val req = Request.Builder()
                    .url("https://$host/method/calls.start?v=$API_V&client_id=$APP_ID")
                    .post(body)
                    .header("User-Agent", DESKTOP_UA)
                    .header("Origin", "https://${token.domain}")
                    .header("Referer", "https://${token.domain}/")
                    .build()
                val text = http.newCall(req).execute().use { it.body?.string().orEmpty() }
                val r = parseStart(text)
                if (r !is Start.Fail || r.failure.kind != CallHashErrorKind.InvalidResponse) return@withContext r
                last = r
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                last = Start.Fail(classifyCallHashThrowable(t, CallHashPhase.CallsStart), "$host: ${t.javaClass.simpleName}")
            }
        }
        last ?: Start.Fail(CallHashFailure(CallHashErrorKind.InvalidResponse, CallHashPhase.CallsStart, INVALID_RESPONSE_MESSAGE), "no answer")
    }

    internal fun parseStart(text: String): Start {
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return Start.Fail(
                CallHashFailure(CallHashErrorKind.InvalidResponse, CallHashPhase.Parse, INVALID_RESPONSE_MESSAGE),
                text.take(120),
            )
        json.optJSONObject("error")?.let { err ->
            val code = err.optInt("error_code", 0)
            val msg = err.optString("error_msg")
            val redirect = err.optString("redirect_uri")
            if (code == 14 && redirect.isNotBlank()) {
                return Start.Captcha(
                    redirectUri = redirect,
                    sid = err.opt("captcha_sid")?.toString().orEmpty(),
                    ts = err.opt("captcha_ts")?.toString().orEmpty(),
                    attempt = err.opt("captcha_attempt")?.toString().orEmpty().ifBlank { "1" },
                )
            }
            return Start.Fail(
                CallHashFailure(vkApiErrorKind(code, msg), CallHashPhase.CallsStart, msg.ifBlank { "VK API error" }, apiCode = code),
                "api=$code $msg",
            )
        }
        val parsed = parseCallsStartBody(text)
        return when (parsed) {
            is CallHashOutcome.Success -> Start.Ok(parsed.hash)
            is CallHashOutcome.Failure -> Start.Fail(parsed.error, text.take(120))
        }
    }
}
